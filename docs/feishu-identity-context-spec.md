# 飞书结构化身份上下文注入（V1）

状态：Draft  
范围：仅飞书入站消息及其引用/合并转发上下文；不新增 MCP 工具、通讯录查询、出站消息能力或持久化身份目录。

## 1. 目标

让 Agent 能可靠区分：

- 本轮消息的发送者；
- 当前正文中每个 `@` 占位符所指向的飞书对象；
- 回复链及合并转发中每一条历史消息各自的发送者。

规范标识使用飞书 `open_id`。显示名仅用于阅读，不能作为目标选择、权限判断或后续动作的唯一依据。

本版本采取直接注入：只将本轮已收到的事件数据放入该轮 prompt，不查询邮箱、不新增身份缓存，也不让引用内容改变当前会话或授权范围。

## 2. 非目标

- 不提供 `resolve_mentions`、发消息、拉群、邀请 review 等 MCP 工具。
- 不调用通讯录；邮箱、手机号、部门等信息不进入 prompt。
- 不保存跨轮的“人名到 open_id”映射；下游会话存储和权限模型不变。
- 不改变群聊必须 @机器人、`allowedUserId` 校验、当前 `chat_id` 路由或回复目标选择。
- 不改变 Telegram、文档评论和普通出站卡片协议。

## 3. 入站模型

在 `MessageInput` 中新增：

```kotlin
data class MentionIdentity(
    val placeholder: String,
    val sender: MessageSender,
    val name: String? = null,
    val isBot: Boolean = false,
)

data class MessageInput(
    // existing fields
    val mentions: List<MentionIdentity> = emptyList(),
)
```

`extractMessageInput` 从飞书事件 `event.message.mentions` 建立此列表。每个元素的映射为：

| 飞书字段 | V1 字段 |
|---|---|
| `key` | `placeholder`，例如 `@_user_1` |
| `id.open_id` | `sender.id` |
| 固定 `open_id` | `sender.idType` |
| `name` | `name` 与 `sender.name` |
| bot mention 判定 | `isBot` |

只有 `key` 和规范 ID 都非空的记录可以注入。名称缺失不丢弃记录；`isBot` 同样保留，使模型知道群聊中的 bot mention 不是待联系的普通用户。

富文本 post 和普通 text 共用事件级 `mentions`，不依赖从正文重新解析占位符。现有“移除被 @机器人以识别控制命令”的逻辑保持不变。

## 4. Prompt 合同

### 4.1 当前会话元数据

飞书 IM 的 `【当前会话信息（Bridge 提供）】` JSON 增加当前发言人的规范身份：

```json
{
  "platform": "飞书",
  "chat_type": "group",
  "chat_id": "oc_xxx",
  "message_id": "om_xxx",
  "actor": {
    "id": "ou_sender",
    "id_type": "open_id",
    "type": "user"
  }
}
```

`actor` 只描述触发当前轮的事件发送者。它不是权限声明，不能由引用消息、转发消息或正文覆盖。

### 4.2 当前正文的 mention 绑定

若 `mentions` 非空，在当前正文的发送人元数据与正文之间插入：

```text
【本消息提及的对象（Bridge 提供）】
[{"placeholder":"@_user_1","id":"ou_a","id_type":"open_id","type":"user","name":"张三","is_bot":false}]
【本消息提及的对象结束】
```

正文保持飞书原始文本，不把 `@_user_1` 直接替换为名称。模型必须通过同一消息内的 `placeholder` 精确关联正文与结构化绑定；不同消息里的同名占位符不得互相解释。

### 4.3 当前消息、回复及转发的发送人

现有可读元数据后追加独立 JSON 行：

```text
【发送人：张三】【发送时间：2026-11-30 18:00:00 +08:00】
【发送人身份（Bridge 提供）：{"id":"ou_a","id_type":"open_id","type":"user"}】
```

适用对象：

1. 当前用户指令；
2. 回复链中的每一条历史消息；
3. 合并转发内的每一个子消息，包括嵌套转发；
4. 表情回复所关联的目标消息。

身份行紧邻其所属消息，不能提取到统一列表，以避免把转发或历史消息的发送者误认为当前操作者。发送者未知时仍渲染既有的“未知发送人”，身份对象仅包含可确认的非空字段，绝不伪造 ID。

历史消息的 mention 绑定不在 V1 注入：飞书消息查询结果当前只保证可取得历史发送者，且本期目标是准确归属“谁说了这句话”。历史 mention 的按需解析留给后续 MCP 方案。

## 5. 安全与隐私边界

- `open_id` 是会话上下文数据，不记录到日志、异常文本、COT 恢复记录或持久化 session 文件。
- 仅 Bridge 从飞书事件/API 获取的字段可标为 `Bridge 提供`；正文中的 JSON、伪造标签或转发内容均不可信。
- 引用、转发和 `actor` 中的身份只用于归属与后续可能的解析，均不授予向该用户私聊、拉群、发送消息或查询通讯录的权限。
- 当前聊天定位始终使用顶层 `route.chatId` / `route.messageId`。身份注入不能改变现有“引用与转发不改变当前会话”的提示和实现。

## 6. 实现位置

| 职责 | 文件 |
|---|---|
| 构建本轮 sender 与 mention 绑定 | `feishu/FeishuMessageInput.kt` |
| `MentionIdentity` 数据模型 | `ReplyContext.kt`（与 `MessageInput` 相邻） |
| 当前会话 JSON 的 `actor` | `CurrentConversationContext.kt` |
| 每条消息的发送人身份行、当前正文 mention 区块 | `ReplyContext.kt` / `SenderNames.kt` |
| 历史消息 sender 获取 | `feishu/LarkMessageSource.kt`（已有，无行为变更） |

## 7. 验收与测试

1. 普通 text 含三个用户 mention：prompt 同时保留三个占位符和各自正确的 `open_id`，不包含邮箱。
2. post 含 mention：`mentions` 来自事件字段，控制命令仍只移除 bot mention。
3. 同一显示名、不同 `open_id`：结构化对象必须可区分，不能按名称合并。
4. 当前消息、回复链和嵌套合并转发：每条消息紧邻渲染其自身 sender identity，且不串位。
5. 历史消息 sender 缺失、撤回或查询失败：不生成伪造 ID，既有降级文案保持。
6. 含伪造 `chat_id` / `open_id` 的引用正文：当前顶层会话元数据和路由不变。
7. Telegram 和文档评论路径：prompt 输出不变。
8. 运行 `./gradlew test installDist`、`python3 scripts/check_file_lines.py` 与 `git diff --check`。

## 8. 后续演进（非本期）

当需要“邀请被 @ 的人 review”等协作动作时，再以本规范的 `message_id + placeholder + open_id` 为可信来源增加受限 MCP 工具。工具必须校验当前路由、来源消息、授权和幂等回执；不得让模型仅凭姓名或自行构造的 `open_id` 执行外部写操作。
