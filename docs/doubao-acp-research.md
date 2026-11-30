# Doubao CLI ACP 接入调研

调研日期：2026-11-27。核对版本：本机官方 `@bytedance-dev/doubao-cli` 2.38.4。
方案更新：同日根据后续讨论，V1 采用共享 ACP 进程管理多会话，并接入飞书 COT，包含思考内容。

## 结论

建议将 Doubao 后端切换到 `doubao acp serve` 的 ACP v1 stdio JSON-RPC，保留 Bridge 现有聊天调度和回复链路。
ACP 已能提供结构化助手增量、工具状态、模型配置、会话恢复和原生取消，能够替代当前 PTY 文本解析。

V1 每个 Bridge 实例、每个环境使用自己拥有的一个常驻 ACP 子进程，通过同一连接管理多个聊天会话。
同聊天由 Bridge 保证 FIFO，不同聊天按并发上限同时提交；已打开会话继续 prompt，首次恢复才 load。
Doubao 2.38.4 没有 session/close，因此已加载会话保留到共享进程轮换，需要有界保留与空闲轮换机制。
共享进程可以减少重复启动和恢复开销；本次未测量耗时，具体性能收益待验证。

飞书展示采用现有 `feishuProgressMode=cot`：思考、助手公开说明和工具过程进入默认折叠的 COT，最终答案独立结果卡交付。
思考内容使用 ACP 明确报告的 agent_thought_chunk，与最终答案分开累积；日志及本地 COT 恢复记录不保存思考正文。

不能直接把 DeepSeek ACP Runner 改个启动命令复用。至少存在恢复方法、空会话持久性、ID、历史回放、模型元数据和取消异常六类差异。
已实现共享 ACP、多会话、思考 COT 和原生取消；隔离仅约束 Bridge 层存储，Agent 账号及原生会话可以共用。

## 依据与实测范围

- [用户提供的更新日志](https://bytedance.larkoffice.com/docx/DFRmdRoDSodO0jxqxBEc2eQJnOf)：2.38.4 对外说明 ACP；能力自 2.38.2 内置。
- 本机 `doubao --version`、`doubao --help`、`doubao acp --help`。
- 安装包 `resources/js_app/entry-cli-router/main.js` 的实际请求注册、会话存储、事件 reducer 和取消清理代码。
- 当前仓库的 Doubao Runner、SessionControlService、DeepSeek ACP 实现。
- 独立研究子进程与临时工作目录；使用本机已登录账号，未修改正式机器人配置，未向其他聊天发消息。

安装包 router SHA-256：`c4dc27ba24eacb5bc56b4498835e7cef65f6634e1a307aba7ac153daef241c15`。
下面的实测结论针对这个版本；“源码依据”和“待验证”不等同于已完成实机验证。

| 检查 | 结果 | 对接入的影响 |
| --- | --- | --- |
| initialize | 返回 v1，agentInfo.name=`doubao`，version=`2.38.4` | 握手校验以能力和后端适配器为准 |
| initialize 参数 | 必须有非空 `clientInfo.name` | 现有 DeepSeek 握手参数不能原样发送 |
| new | 返回 UUID、modes、configOptions、models、`_meta.cwd` | 使用 ACP ID，不以数字云端会话 ID 代替 |
| 空 new 后 list | 列表为空 | new 成功不代表已有持久云端会话 |
| 空 new 后退出、重启 load | `-32002` | 空会话无法跨进程恢复 |
| 正常 prompt | `stopReason=end_turn`；收到两条助手增量 | 可替换 PTY 文本解析 |
| 有历史后退出、重启 load | 成功；重放 user/assistant 历史 | 需要把恢复回放与本轮输出分开 |
| 恢复后再 prompt | 正确返回断开前记住的校验词 | 历史真实保留 |
| 同连接两个同时在途的 prompt | 两个均 end_turn，分别返回自身标记，没有对方标记 | 多会话路由可用；本次没有测量底层执行时间重叠 |
| 审批等待中 cancel | 返回 cancelled，并收到 `$/cancel_request` | 同时处理 Agent 取消和待审批请求取消 |
| cancel 后同会话 prompt | 返回 end_turn | 已确认取消后可继续使用 |
| session/resume | `-32601` | 使用 session/load |
| session/close | `-32601` | 不照搬 DeepSeek 的关闭流程 |
| 已打开 ID 再 load | `-32901` | 同连接维护已打开会话集合 |
| set_mode plan/default | 均成功并发 current_mode_update | 模式可变；不能把 plan 当文件系统只读沙箱 |
| 新建旧 CLI 历史后 ACP list/load | 列表返回 conversation-ID，正确目录 load 成功 | 旧 CLI 历史存在可验证的迁移路径 |
| 直接 load 旧数字 ID | `-32002`；映射后的 conversation-ID 成功 | 必须转换已核实的 ID，不能原样复用 |
| 旧历史 load 指定错误 cwd | `-32602` | 恢复必须使用规范化后的登记目录 |

审批取消验证请求的是无文件写入、无网络的 `printf` 工具调用；没有批准执行，收到审批请求即发送原生取消。
生成中取消、已执行命令的取消、子 Agent 清理和异常取消未在本轮完整实测，应纳入实现验收。

## 迁移前接入形态（历史记录）

迁移前入口为 `AgentRunner.kt` 的 `BackendId.DOUBAO -> DoubaoCliRunner`；现已切换为 `DoubaoAcpRunner`，旧 PTY 实现及其假进程已删除。以下描述仅用于说明迁移前行为。
每轮通过 `DoubaoProcessSupport` 启动：

```text
/usr/bin/script -q /dev/null doubao -C <cwd>
    [--resume <数字ID>] --dangerously-bypass-approvals-and-sandbox -p <prompt>
```

这不是持续运行的 TUI 会话，而是每轮一次 `-p`，借 PTY 得到终端输出。
Runner 从文本中的 session JSON 识别 ID；`DoubaoStreamAssembler` 以 `· ` 前缀识别工具过程，其余文本追加到答案。
停止会终止本轮进程树；没有工具、正文、思考等完整语义边界。
仅有工具过程而没有正文时还会把过程作为最终答案。

现有 `/new` 通过真实初始化轮次创建可持久会话，`sessionBootstrapExecutesTurn=true`、控制超时为 null。
数字 ID 与目录登记由 `DoubaoSessionRegistry` 维护；聊天归属仍由 SessionStore 和 SessionControlService 校验。
`feishu/FeishuOutbound.kt` 的 effectiveFeishuProgressMode 当前把 Doubao 强制为 cardkit-single。
项目已有 CotReplies、CotProgressReporter 和 CotEvents；迁移需解除该限制并补 ACP 事件映射，沿用既有 COT HTTP 与结果交付。

## ACP 交互契约

启动命令建议 V1 使用：

```text
doubao acp serve -C <环境专用的 ACP 启动目录>
    --permission-mode bypass_permissions
```

仅在本机配置已经是 `danger-full-access` 时使用该权限模式。
`ProcessBuilder.directory(...)` 同样显式设置为环境专用启动目录，不能依赖 Bridge/JVM cwd。
共享进程启动目录建议为 backend/doubao-launch；每个聊天的规范化工作目录通过 session/new/load 的 cwd 独立传入。
进程 cwd 与聊天 cwd 分别管理；不得为某个聊天修改共享进程工作目录或使用全局目录状态覆盖其他会话。
stdin/stdout 使用逐行 JSON-RPC，不套 PTY；stderr 单独读取并脱敏分类。

```json
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientInfo":{"name":"agent-im-bridge-kt","version":"<bridge-version>"},"clientCapabilities":{}}}
{"jsonrpc":"2.0","id":2,"method":"session/new","params":{"cwd":"<absolute-cwd>","mcpServers":[]}}
{"jsonrpc":"2.0","id":3,"method":"session/prompt","params":{"sessionId":"<acp-id>","prompt":[{"type":"text","text":"<prompt>"}]}}
{"jsonrpc":"2.0","method":"session/cancel","params":{"sessionId":"<acp-id>"}}
```

恢复使用 `session/load`，参数包含 sessionId、cwd、mcpServers。
load 的返回值没有 sessionId，沿用请求中的 ID；返回前可能重放大量 `session/update`。
initialize 实测能力包含 `loadSession=true`、`sessionCapabilities.list={}`，没有 resume/close。
`_ext/session/executing_session` 仅报告一个执行中的会话，不能作为多聊天全局空闲证明。

服务端还会反向请求 `session/request_permission`。
客户端必须匹配其 RPC ID，并响应 offered optionId；不得硬编码选项值、让审批悬挂，或把收到请求当作模型结束。
`$/cancel_request` 用于撤销待处理请求；传输层要识别它，避免等待已失效的审批。

## 进程、会话和停止设计

共享连接在 Runner 生命周期内创建并握手，stdio 读取和反向请求处理归属于 Runner 的 CoroutineScope。
RPC ID 匹配响应，sessionId 路由更新；连接代次隔离旧响应，禁止把旧进程事件送入新进程的任务。
维护已打开会话表、会话操作占用表与本轮请求表，保证同一会话不会同时 prompt、load 或修改配置。
共享状态通过 Mutex 或 Channel 管理，调度锁内不执行外部 I/O；发送帧串行，读响应不能等待 COT 网络请求。

推荐的每轮流程：

1. ChatService 按现有 FIFO 和并发槽位派发，取得共享连接；轮换期间等待连接就绪，等待可被 stop 取消。
2. 新建或首次恢复：新 ID 先落盘；load 前建立专用回放窗口。已打开会话直接复用并校验目录与归属。
3. 确认本机权限模式，创建独立本轮 reducer，完成 onSubmitting，然后发送 prompt。
4. 根据本轮有效助手、思考或工具事件确认提交，调用 onSubmitted；不能把 new、load、历史回放或配置事件当提交证据。
5. 原 prompt 返回可信终态，排空此前收到的本轮事件，再形成 AgentResult 并完成本轮必要清理。
6. 释放本轮后端会话占用，已打开会话保留供后续 prompt；结果交付与原请求清理由现有链路完成后按请求身份释放模型槽位。

同聊天必须仍由 Bridge 队列保证严格 FIFO，不能依赖 RPC 发送顺序或协程调度顺序。
不同聊天在同一连接中并发，在 `--max-concurrent-runs` 范围内运行；每轮输出和最终答案状态独立。
正常 `/stop` 只发 session/cancel，等待原 prompt 终态；不取消公共读取协程，不以杀进程代替原生取消。
30 秒未确认时保留占槽和停止提示；重复 stop 复用同一个停止过程。
Bridge 整体关闭先停接收和调度，原生取消，最多等待 5 秒后清理自身进程树。

**特别注意取消异常。** 安装包代码有约 5 秒的取消确认保护。
未确认时可能返回 `-32603`，`error.data.reason=stop_unconfirmed`，并将会话标为 history-only。
这是源码依据，本轮未主动注入该故障；它不等于执行已经停止，不能因为 RPC 返回错误就释放槽位或重跑。
连接断开但进程仍活着同样保留不明任务的槽位，直到能确认静止或整体退出。

### 已加载会话保留与共享进程轮换

已加载会话使用 64 个的软阈值，同时持有覆盖创建、恢复和 prompt 的连接租约。并发操作可短暂超过阈值，额外数量受在途操作量约束；达到阈值后阻止新增租约，等待全部租约释放再轮换。
达到阈值时进入 draining：停止向旧连接提交新的会话操作和 prompt，新请求保留 FIFO 顺序等待下一代连接。
已经提交的任务继续执行，直到所有 prompt、初始化、配置操作与待审批请求均已结束，且不存在结果不明的运行。
此时关闭旧连接 stdin，等待自身进程退出，创建下一代连接；持久化历史按需 load，聊天绑定和队列不清空。
轮换期间尚未发送的任务保持未提交状态，stop 可取消它们；轮换不创建新的模型尝试或重复 COT。
初始化中的空会话由其操作持有，完成持久化或取消清理前不进入可轮换的空闲状态。
未绑定且已放弃的空会话不激活聊天绑定，可随空闲轮换释放。

空闲必须由内部占用表和待请求状态共同证明；不能仅依据 `_ext/session/executing_session`。
不设置模型任务超时来促成轮换；持续运行的任务或停止未确认的任务继续占槽。
共享进程故障会影响连接上的所有在途任务，需要分别保留其提交与未知状态；不得自动重放已提交 prompt。
只有确认旧进程已退出、旧任务已结算后，才可为后续请求建立新连接。
没有 close RPC 时，不能通过关闭共享进程回收某个聊天，也不能每轮重复 load 同一个已打开 ID。

## /new 与旧 ID 迁移

ACP 的空 new 只在进程内保存 unbound 记录。首次 prompt 产生 conversationId 后才持久化 ACP ID 与云端会话的映射。
因此 V1 保留 `/new` 的现有初始化轮次行为：在同一 ACP 进程中 new + InitialSessionPrompt，确认可恢复后激活绑定。
`sessionBootstrapExecutesTurn` 保持 true，初始化轮次无自动超时，并且不再排队第二轮初始化。
只创建空 UUID 然后退出，或直接把该属性改成 false，会产生重启后无法恢复的绑定。

ID 至少分三种：

| 形态 | 含义 | 迁移处理 |
| --- | --- | --- |
| 8 位以上数字 | 旧 CLI/云端 conversation ID | 保留旧登记，先通过受支持列表核实映射 |
| UUID | ACP new 创建的会话 ID | 原样持久化、恢复 |
| `conversation-<数字ID>` | ACP 为已有 CLI/TUI 历史生成的 ID | 只接受受校验的精确格式及已登记归属 |

安装包 `session/list` 调用 fromConversation，为已有会话登记 ACP 映射。
没有已有 ACP 映射时，返回 `conversation-<数字ID>`；已有映射时可以返回 UUID。
旧 ID 迁移应先用已登记目录调用 session/list，验证精确目录、目标 ID 和当前聊天历史归属，再 load。
仅拼接 `conversation-` 而不先确认实际列表及登记，可能失败。
若列表返回 UUID 且公开响应不足以反查旧数字 ID，应保持旧绑定并明确提示无法自动迁移，不猜测映射或自动新建。
实现保留旧数字 ID 作为对外逻辑 ID，在适配器内核实并缓存 ACP 别名；不改写旧 SessionStore 绑定，避免两份文件转换中的不一致。新 ACP ID 的登记通过原子落盘提交，再交给聊天存储。

需修改 `BackendSessionIds.kt` 及所有数字 ID 校验调用；禁止把合法 ACP ID 误判为旧会话丢失并自动重试。
即使 ACP 提供目录列表和 TUI 互续，也不能据此放开外部会话导入：它没有证明外部活动状态和当前聊天操作授权。

## 飞书 COT、输出和元数据

`session/update` 映射到已有 AgentRunEvent / AgentProgress 和统一回复卡片：

| sessionUpdate | 处理 |
| --- | --- |
| agent_message_chunk | 按 messageId 累积本轮公开正文并映射为 COT 文本，终态选择最终答案；处理 revision，隔离历史 |
| agent_thought_chunk | 按独立思考消息累积并增量上报 COT，标为“思考”；不进入最终答案 |
| tool_call / tool_call_update | 按 toolCallId 映射工具开始、状态、完成/失败事件，不把 rawOutput 当最终答案 |
| plan | 映射为 COT 中的计划过程；不是权限审批或完成证明 |
| available_commands_update | 更新能力信息，不算本轮提交 |
| current_mode_update | 检查本机模式是否仍生效 |
| config_option_update | 更新真实模型和强度，不算本轮提交 |
| user_message_chunk | 恢复回放或命令信息，不进入助手答案 |

普通文字实测有 messageId；安装包部分 `/compact`、计划审批提示等合成消息没有 messageId。
需要后端专用 reducer 为合法合成消息建立内部标识，不能照搬 DeepSeek 对缺失 messageId 一律报协议错误的策略。
助手中间消息也可能是公开过程说明，V1 取本轮最后一条合格正文，不把工具状态兜底为成功答案。
思考和公开正文的内部 itemId 包含请求身份、原始 messageId、文本通道与 revision，避免同名 ID 串线。
缺失 messageId 的合法合成消息在当前请求和通道内分配稳定 ID；思考与正文转换时分别收束各自文本边界。
思考单独缓冲，不复用最终答案 StringBuilder；即使只收到思考也不能当作有最终答案的成功轮次。
历史回放中的思考、工具和正文均只用于恢复，不补报到当前请求的 COT。

### COT 接入与收口

复用 `AgentRunEvent → CotEvents → CotProgressReporter → FeishuCotClient`。
内部文本事件需携带可区分思考与公开正文的通道信息，默认值兼容现有后端；思考映射到既有 TEXT/TEXT_END 生命周期。
COT 首个文本块加“思考”标签，后续只追加增量；沿用现有文本事件协议，不假设飞书支持新的 reasoning 事件类型。
Runner 的 START、DONE、ERROR、INTERRUPTED 与文本、工具边界成对发送，取消必须等待原 prompt 的可信终态。
每个请求的 COT 独立，并发聊天之间不共享文本缓冲、runId 或 cotId；轮换不重建已经创建的 COT。
恢复操作完成后才开始本轮事件窗口，结果与过程使用同一请求身份。

解除 FeishuOutbound 对 Doubao 强制 cardkit-single 的分支，让配置 cot 时走 CotReplies。
保留显式 cardkit 兼容展示；COT 失败使用既有安全降级，不触发第二次模型运行。
思考、公开说明和工具进展使用默认折叠的过程展示，最终答案与原生图片走现有独立结果交付链路。
COT 中可能已展示最终正文的流式增量，独立结果卡仍以本轮终态确定的正文为准。
结果交付不等待 COT 网络收尾成功，COT 失败不能改变模型结果、聊天 FIFO 或槽位归属。
ACP 上报思考只能证明本轮已执行，不能证明运行完成或存在最终答案；运行终态仍以原 prompt 的结果为准。

沿用当前约 500ms 的合并与节流机制，按协议限制分片，并保留运行终态、工具边界和文本结束事件。
折叠展示不改变 HTTP 频控与事件预算；长思考达到预算后停止追加细节，预留配对终态并提示过程截断，最终结果正常交付。
文本截断不截断模型执行，也不丢弃正在执行的工具边界；同一 cotId 串行更新。
思考正文仅进入当前请求的内存和用户指定的飞书 COT；Bridge 日志、异常诊断、CotRunStore 恢复记录不保存正文。
思考上报适用于本次 Doubao ACP 接入；其他后端保留现有发送策略。

实测 configOptions 的 model.currentValue 为字符串 `9`，effort.id 为 `effort`、值为 `medium`。
DeepSeek 的模型选择是 JSON 编码的 `[provider, model]`，强度字段为 `reasoning_effort`，解析器不能共用。
Doubao 应从选项表或 availableModels 找到对应名字，并以 new/load/update 的实际配置形成 RunMeta。
不要用启动默认值覆盖恢复会话的真实模型。

## 权限与环境隔离

ACP 的 default、plan、bypass_permissions 与 Bridge 的 read-only、workspace-write、danger-full-access 不一一对应。
plan 是规划行为和审批模式，不能证明文件系统只读；default 的“拒绝有副作用工具”也不是目录沙箱。
V1 保持 Doubao 仅支持 danger-full-access；低权限配置继续明确拒绝启动。
每次 new/load 后以及复用已打开会话提交 prompt 前确认本机模式，不信任历史保存的权限或模型交互切换。

用户已明确隔离范围：Bridge 的机器人配置、会话绑定、工作目录选择、附件、日志、临时文件、COT 恢复记录分别存储。Native 的账号、登录和 Agent 侧会话可以共用，不要求额外账号或独立 OS 用户。
`doubaoHome` / `BRIDGE_DOUBAO_HOME` 选择 Bridge runtimeRoot，不改变 Native 状态根；这符合本次隔离要求。每个 Bridge 实例仍拥有独立 ACP 进程、连接和内存队列。
继续保留现有 Bridge 目录重叠检查、聊天归属校验和规范化 cwd 校验。Native 可列出其他会话，不代表自动修改其他聊天绑定或自动导入活动不明的外部会话。
无需新增 doubaoNativeStateOwner 配置或人工确认；不得用全局 doubao exit 清理 Bridge 的子进程。

## 实施拆分和验收（已落地）

1. 增加共享 DoubaoAcpClient / DoubaoAcpRunner、已加载会话管理及空闲轮换；复用 stdio JSON-RPC 的请求匹配、串行写入和生命周期机制。
   DeepSeek 的身份校验、错误分类、权限回复和 close/resume 契约留在其专用适配器，避免扩大迁移范围。
2. 已增加 Doubao ACP 会话控制、ID 迁移、输出 reducer 和 RunMeta；工厂现使用 DoubaoAcpRunner。
   已移除旧 PTY 生产代码；ACP 不可用时明确报错，不静默降级到旧文本路径。
3. 接入飞书 COT，补思考/正文通道及工具生命周期，解除 Doubao 强制单卡限制，沿用独立结果卡和现有降级。
4. 补假 ACP 协议回归和真实 CLI 验证，确认 Bridge 存储隔离，再按不可变快照流程发布。

预期涉及：AgentRunner.kt、BackendSessionIds.kt、BackendSpec.kt、DoubaoSessionRegistry.kt、AgentRunEvent.kt、FeishuOutbound.kt、CotEvents.kt、相关测试、后端配置和测试指南。
新文件按传输、会话、事件、元数据拆分，遵守每文件 500 行限制。

必须覆盖：

- new/load/prompts 的持久顺序；空 new 后重启；初始化失败/取消不覆盖旧绑定。
- UUID、conversation-ID、旧数字 ID 转换；错误 cwd；其他聊天绑定和外部活动不明时拒绝导入。
- 同聊天 FIFO、跨聊天并发、并发上限、失败出队；历史回放不污染新回复。
- 同一共享连接的不同 cwd、新建/恢复会话及思考/正文/工具事件互不串线，已打开会话不重复 load。
- 加载阈值、draining 与空闲轮换；排队等待时 stop；空会话初始化和未确认运行阻止轮换；旧代次事件不进入新任务。
- 生成中、命令运行中、等待审批中 stop；重复 stop；取消后新队列不被旧停止过程清掉。
- stop_unconfirmed、已发送但响应丢失、进程活着而连接断开：不释放不明槽位、不重放 prompt。
- 普通/合成助手消息、思考与正文同 ID 和 revision、工具终态、仅有思考/工具无正文、模型更新和未知事件兼容。
- cot 配置对 Doubao 生效；默认折叠中可见思考、公开说明和工具状态，最终卡只含最终答案。
- 思考增量合并、重复事件、长思考截断、文本配对终态与预算保留；历史不重复上报，日志和恢复记录不含思考正文。
- COT 初始化失败、更新失败及收口未知：沿用既有降级，不重复创建、不重复模型执行、不阻塞结果交付。
- 关闭后排队任务不再运行、自身进程树清理、其他聊天与桌面实例不受影响。
- dev/prod 的 Bridge 配置、绑定、附件、日志和 COT 恢复记录隔离；Native 账号共用不影响该校验。

行为实现后运行 `./gradlew test installDist`、`python3 scripts/check_file_lines.py` 和 `git diff --check`。
实现回归覆盖假 ACP、COT 和 Bridge 存储隔离；实机检查通过显式 DOUBAO_ACP_LIVE_TEST 开启。完整项目验证与发布状态应以实际运行结果为准。

## 实现验证记录（2026-11-27）

- 根项目 JVM：695 项，失败与错误均为 0，其中 11 项按条件跳过；桌面项目 19 项通过。
- 部署 Python：131 项，13 项按平台/条件跳过；Node 策略测试 15 项通过。
- 真实 Doubao ACP：独立开启的 1 项测试通过，验证跨进程上下文恢复和 Bash 工具开始/结束事件；未向飞书发送测试消息。
- 文件规模与 tracked/untracked diff 检查通过。
- 完整验证显式指定 canonical java.io.tmpdir，避免 macOS /var 与 /private/var 临时路径别名导致存量断言失败。
- Native 账号不再作为部署门槛；正式上线状态以最新部署读回记录为准。

新增取消回归验证：Native 延迟接收 prompt 时重复 cancel；取消 load 后等待迟到结果、缓存 metadata 并保持会话占用；已登记但原生缺失的会话恢复转换为可恢复错误。

第一次上线快照 `r-1a939c8fb49f65a51bfd` 未在原 120 秒就绪窗口内启动，部署事务 `3afae152-fbc2-4801-9699-1fbf5ff83f9f` 自动回滚，旧版恢复连接。未发现该快照的 JVM 生命周期记录；启动器在 JVM 前需校验约 7 万文件，已将技术就绪窗口调整为 600 秒，模型执行仍无自动超时。重新发布后以部署终态及运行状态读回为准。


正式部署读回（2026-11-27 19:13 +08:00）：

- 目标快照：`r-af5dc19ddc1be74a79a1`；部署任务：`23c35687-6a01-48b9-8bed-e2a5e5e06340`，终态 `succeeded`。
- 实际运行 release 与目标一致，`connected=true`、`draining=false`、`closed=false`、`deployment=null`。
- prod JVM PID `98610`，bootId `3ed9a161-38c4-4355-a008-a592a712fc5c`；presentation 为 `cot`，最近 COT 失败记录为 `none`。
- JVM 使用真实不可变快照 classpath，未包含 current 链接；其自身进程树包含 Doubao ACP 启动链 PID `98612` / `98613`。
- 未向飞书发送额外模型测试消息；真实 CLI 上下文和工具事件已由独立 ACP live test 验证。


旧会话兼容问题（2026-11-27 19:48 +08:00）：

- 转发中的机器人请求在 legacy ID 解析阶段返回 PROTOCOL，未提交 session/prompt；不是 COT 发送失败或 ACP 初始化失败。
- Bridge 已登记旧 ID `38452710607246850` 及正确 cwd，但真实 session/list 的 cwd 范围为空、device 范围未列出该 ID；跨目录/设备的 CLI 未归档完整列表同样未列出。
- 只读 `--export` 仍可导出 19 轮历史，因此不能断言历史被删除；公开 ACP 列表不足以恢复其映射。不能猜测 UUID、重写 Native 数据库或自动替换旧聊天绑定。
- 初次上线仅验证了新建 ACP 会话跨进程恢复，未覆盖上述真实旧历史；“已上线”不代表每个旧绑定均可恢复。重新开启 live test，新建 ACP、上下文恢复和工具事件通过。
- 旧 ID 不可映射的失败使用固定诊断分类 legacy_session_unmapped，提示保留旧历史并通过 /new 显式切新上下文；/resume 同样给出明确提示。
- 修复提示代码已补回归测试，发布结果另行读回。上下文切换须由出错聊天的显式命令决定，转发消息不授权修改其绑定。


Review 清理（2026-11-30）：旧 PTY Runner、会话控制、进程支持、文本组装器及旧假进程已删除；ChatService 的 /new 回复顺序、卡片失败降级、初始化排空和唯一初始化轮次迁入 DoubaoAcpSessionControlTest。live test 默认从 PATH 查找 doubao，可用 DOUBAO_BINARY 指定可执行文件。全量验证以本轮 test installDist 及测试报告为准，Python 部署测试数量不等同于 JVM 测试数量。


本轮最终验证（2026-11-30）：`./gradlew --no-daemon test installDist` 成功；根项目 JVM 684 项，失败/错误为 0、条件跳过 11 项；桌面 JVM 19 项通过；Python 部署 131 项、跳过 13 项；Node 策略 15 项通过。DoubaoAcpSessionControlTest 的 4 项迁移用例全部通过，报告时间晚于最终测试源码修改。分发 JAR 已不包含旧 PTY 类，包含 DoubaoAcpRunner。文件规模及 diff 检查通过。本轮 live test 按默认条件跳过，未执行正式部署。
