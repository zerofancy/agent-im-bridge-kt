# Antigravity CLI（agy）后端接入调研与方案

调研日期：2026-12-03。项目基线：`da6d33b`，调研开始时工作区干净。
原始调研握手版本：本机 `/Users/bytedance/.local/bin/agy` 返回 `Antigravity ACP Server 1.5.21`。
`agy changelog` 返回的最新章节是 1.5.23；不能把更新日志最新版本当作本机版本。
本文保留原始调研和接入设计；后续已实现 AGY ACP 适配，配置说明见 [后端配置](backend-configuration.md)。未改变运行中的 dev/prod 配置。

## 结论与范围

推荐通过原生 `agy acp --stdio --process-per-session` 接入。
每个 Bridge 实例拥有一个 ACP 前端进程，agy 为各会话创建独立 worker；聊天 FIFO、跨聊天并发上限继续由 Bridge 保证。
文本、工具状态、思考事件、原生停止、持久会话和模型元数据均有可用协议基础。
首次版本支持文本输入、现有附件路径、COT、`/new`、`/resume`、`/stop`、模型与思考强度配置。
原生图片输入可后续增加；当前握手支持 image 和 embeddedContext，不支持 audio。
V1 不实现 fork、远程 Agent、Remote Control、自动模型升降档，也不导入桌面端会话。

权限建议 V1 只支持显式 `danger-full-access`，受限配置拒绝启动。
`plan` 是工作模式，不能当作操作系统只读沙箱；`--sandbox` 也不等于项目的 workspace-write。
正式启用还有认证隔离前提，见下文；不能仅配置独立目录就宣布满足 prod 隔离要求。

## 依据与实测

使用本机 CLI help、ACP JSON-RPC 和官方在线文档交叉核对。
协议探针使用新建临时工作目录、独立 Gemini/app 数据目录、独立日志；未复制或读取已有凭据，未修改正式环境。
真实模型验证只发送校验词和无文件读写的 `printf` 审批请求；该工具请求未获批准，收到审批后即取消。
本轮未更新 CLI，也未调用登录、退出登录或远程控制命令。

| 检查 | 实测结果 | 接入含义 |
| --- | --- | --- |
| initialize | ACP v1；声明 new 配套的 load/resume/close/list 能力 | 启动时校验能力，不能复用 Doubao 的名称校验 |
| 两次 session/new | 返回不同 UUID、models、modes、configOptions | 新会话独立；无需用模型轮次生成 ID |
| 空会话 list | sessions 为空 | 原生列表不能作为空会话存在与否的唯一证据 |
| 空会话退出后重启 resume | 两个 ID 均成功 | `/new` 可先创建空持久会话，再沿用项目初始化调度 |
| 同连接并行提交两个 prompt | 均 end_turn，各自只返回自身校验词 | 路由可用；此次未测量模型服务内部执行重叠 |
| 两个 prompt 收到终态的时间 | 自提交起约 3.75 秒、4.76 秒 | 仅为本轮耗时，不作为吞吐性能结论 |
| close、退出、重启后 resume + prompt | 正确返回原会话记住的校验词 | 有历史的跨进程续接可用 |
| 审批等待中 session/cancel | 原 prompt 返回 stopReason=cancelled | 取消通知本身没有停止回执，要等 prompt 终态 |
| set_model/set_mode/set_config_option | 均接受；thought_level 是有效配置 ID | 配置形态不同于现有 DeepSeek/Doubao |
| 空会话修改配置、close 后 resume | 返回最初的模型和 default 模式 | 不能假设设置回执已保证跨 close 持久化；需进一步验收 |
| close 后用不同 cwd resume | 接受；返回无可信 cwd 字段 | Bridge 必须自己核验归属和登记目录，不能靠原生拒绝 |
| 未知 ID 的 prompt | -32602 | 不能将所有 -32602 归类为会话丢失 |
| 未知 ID 的 resume | -32603，带建议 load 的正文 | 不自动 load 重试或新建；错误正文不进入日志 |
| 全部会话 close 后关闭 stdin | 自有前端 exitCode=0，约 0.028 秒，无强制终止 | 正常关闭路径可用；不代表运行中全部子进程清理已验收 |

实测事件包括 `agent_message_chunk`、`agent_thought_chunk`、`tool_call`、`tool_call_update`、
`usage_update`、`session_info_update`、`available_commands_update`。
消息 chunk 本次没有 messageId 或 turnId；工具更新有 toolCallId。
会话元数据中的模型选择 ID 是 `model`，思考强度 ID 是 `thought_level`；不能沿用 `effort` 或 `reasoning_effort`。
示例模型为 `gemini-4-neon-high`，同时有分离的 model=`gemini-4-neon`、thought_level=`high`。
实际可用模型以服务端返回列表为准，不硬编码全部列表或承诺这些模型必然可调用。

原始探针、回执和官方文档快照暂存在被忽略的 `build/research/agy/`。
该目录可被 clean 删除，仅供此次复核；本文保留稳定结论，不提交原始会话和账号元数据。

## 为什么选 ACP

| 路径 | 能力与代价 | 判断 |
| --- | --- | --- |
| ACP stdio + process-per-session | sessionId 路由、原生取消、会话 close、结构化工具与思考 | 推荐 |
| print + stream-json | 能得到 NDJSON 和 conversation_id，也能连续输入多轮 | 适合作为独立调试入口；尚未核实同等停止、会话控制和隔离契约 |
| TUI/PTY 解析 | 需解析终端文本，正文与过程边界脆弱 | 没有引入必要 |
| SDK 接入 | 增加运行依赖和另一套生命周期，不能直接复用现有 CLI 登录契约 | 本轮不优先 |

不直接复制 DeepSeek 或 Doubao Runner。
DeepSeek 模型选项编码、策略插件和错误分类专属；Doubao 不支持 close，空会话持久性、ID 映射也不同。
可提取小范围通用 ACP 传输能力，但后端能力判断、权限、会话管理和事件 reducer 独立实现。

## 运行与会话设计

拟新增 `BackendId.AGY`、`AgyAcpRunner`、`AgyAcpClient`、`AgySessions`、`AgyEvents`、`AgyRpcErrors`。
Runner 实现 `ManagedAgentRunner` 与 `AgentSessionController`，沿用现有 ChatService 和回复链路。
首次接入优先保留现有后端行为，通用传输提取仅覆盖确有重复的帧读写与响应匹配。

建议启动参数如下；正式模式参数需在权限验收后接入：

```text
agy acp --stdio --process-per-session
  --gemini-dir <环境专用的 agyHome/gemini>
  --app-data-dir agent-im-bridge
  --disable-telemetry
  --include-default-customizations=false
  --log-file <环境专用的 agy 日志路径>
```

进程 cwd 显式设置为 `<环境>/backend/agy-launch`；聊天 cwd 经规范化后由 new/resume 显式传入。
`--app-data-dir` 本轮测试采用 Gemini 根目录下的子目录名，不猜测其绝对路径语义。
独立 `agyHome`、临时目录、会话登记和启动目录纳入 dev/prod 重叠校验。
argv 中只放非敏感路径和设置，不放 Key、Token；启动环境使用白名单，不继承调用者的供应商凭据或配置注入。
本轮即使关闭 default customizations，仍生成内置资源；不能把该开关等同于禁用所有插件、MCP 或规则。

公共读取协程归属于 Runner 的 SupervisorJob，按 RPC ID 匹配响应、sessionId 路由事件。
共享状态使用 Mutex/Channel，写帧串行；读取协程不等待飞书发送或外部存储 I/O。
每个 session 只允许一个 Bridge 操作持有；使用连接代次和请求身份隔离晚到响应与新任务。
ACP 支持对正在执行的会话追加 prompt；Bridge V1 禁止使用该 steering 行为，以免破坏同聊天 FIFO。

每轮处理顺序：

1. 现有队列获取模型槽位；new 或恢复当前聊天登记的会话。
2. 验证 backend、应用、chat/topic、状态目录与规范化 cwd；不可仅凭 CLI list 或 UUID 允许恢复。
3. 确认本机策略；必要的配置操作完成后再开启本轮 reducer。
4. 先等待 onSession 落盘，再记 onSubmitting 并提交唯一 prompt。
5. 由本轮执行证据完成 onSubmitted；new/resume 的配置和历史事件不算本轮提交证据。
6. 收到原 prompt 可信终态，排空此前已经读取的本轮事件，生成结果。
7. 调用 session/close 并确认结果后释放后端占用；下一轮恢复相同持久 ID。

每轮 close 以回收会话 worker 为目标；实际 worker/工具/后台子 Agent 静止须纳入验收。
若 close 响应不足以证明清理，保留占用并补原生状态证明，不能猜测已经停止。
`/new` 保持 `sessionBootstrapExecutesTurn=false`；空创建不执行模型，项目现有初始化轮次仍按原规则调度。
会话 ID 使用 UUID 规则；增加环境专用登记记录，特别覆盖原生 list 不展示的空会话。
`/resume` 仅接受当前聊天已登记的 AGY 会话，错误目录或来源不明时保留当前绑定并拒绝恢复。

## 停止、错误与输出

`/stop` 使用 `session/cancel` 通知，等待对应原 prompt 的终态，再处理 close 和占用清理。
重复停止复用同一停止过程；30 秒未确认则提示并保持占槽，不停止公共读协程、不强杀共享前端。
停止后新增请求继续排队，等待原任务清理完成才运行。
连接失效且自有进程仍存活时，已提交任务保持结果不明，不重放 prompt。
整体 Bridge 关闭才按项目 5 秒预算清理自有前端、workers、工具与后台子进程。

错误分类由 RPC 方法、稳定结构化字段和兼容性实测决定。
1.5.23 更新日志说明未知会话的部分方法改为 -32002；1.5.21 实测还出现 -32602/-32603。
因此不能按一个全局错误码决定自动重试、清空会话或重建会话。
明确外部认证/限流/模型失败映射为请求失败；不明编程/协议错误遵循 FatalErrorHandler 规则。
日志仅记录方法、请求号、会话脱敏标识、错误码与固定分类，禁止记录完整 RPC、消息或授权正文。

公开助手文本进入结果流；思考和工具过程进入 COT，工具 rawOutput 不混入最终答案。
AGY chunk 本轮没有消息 ID；reducer 按当前唯一 prompt 累积文本，工具切换建立新的公开文本段。
最终取本轮结束时最后一段有效公开助手正文；多段说明、文本与工具穿插、空答案必须补实测。
没有可信正文时按 EMPTY/失败处理，不把思考或工具返回充当答案。
resume 优先使用无历史回放的方法；load 的历史回放必须有独立窗口，不能进入新一轮 reducer。
模型和思考强度只显示后端实际报告值，不能从名称猜测；缺失字段省略。
V1 新会话按配置设置模型/强度，旧会话优先保留已存选择；持久性不满足时需显式报不兼容，不能静默恢复默认值。

## 权限与认证的两个前提

**权限。** 官方文档说明 terminal sandbox 可写工作区、临时目录和常用构建缓存。
这不是只读，也不自动满足项目禁止工作区外写入的约束；不支持的平台上 `--sandbox` 可能不生效。
V1 仅在本机已经选择 full-access 时使用非交互授权配置；反向 permission RPC 仍按 offered optionId 正确结算。
交互问答默认拒绝或取消，Agent 通过普通消息提问；不能悬挂请求或扩大权限。
支持 read-only/workspace-write 是独立工作：覆盖 shell、直接文件工具、MCP、子 Agent、恢复的历史模式及平台失效，并证明策略不能绕过。

**认证。** [官方安装与认证文档](https://antigravity.google/docs/install)明确说明 App、CLI、IDE、SDK 共用认证，CLI 会静默读取系统安全钥匙串。
本轮全新目录没有复制凭据，仍成功取得账号模型列表并完成模型调用，与该说明一致。
`--gemini-dir` 和 `--app-data-dir` 可隔离文件状态，无法据此承诺 OAuth 账号与桌面/dev/prod 独立。
不能调用 logout 来“修复”隔离，因为它可能清除其他 Antigravity 产品使用的登录。

在现有项目规则下，正式接入必须先选择并验证真正的独立认证路径：

- 保留 Google OAuth：使用独立 OS 身份/钥匙串，由相应守护管理自有 AGY，需设计本机进程所有权和跨身份启动。
- 独立 API Key 或 ADC：按官方 provider 配置显式绑定独立凭据，并验证不会回退共享钥匙串；此路径不保证保留个人订阅的模型范围。
- 如果明确决定像现有 Doubao 一样允许原生账号共用，可增加仅对 AGY 的明确规则例外；Bridge 状态、机器人和会话归属仍严格隔离。

后两种路径的 provider 选择与完全禁止共享登录回退，本轮没有完成实测。
默认不能把共享认证当成已有授权。实现采用本机显式 `agyAllowSharedAuth=true` 的原生共享登录选择，向导明确询问；未启用则拒绝 AGY。独立 API Key、ADC 或跨 OS 身份的管理仍未实现。

## 实施拆分与验收

1. **协议接入与离线契约。** 新增 AGY 枚举、Runner、Client、会话登记与事件转换；固定假进程覆盖本轮真实帧形态。
2. **配置和生命周期。** 扩展 ConfigStore、RunOptions、RuntimeEnvironment、BackendSessionIds、启动向导和 deployment/model_setup。
   拟新增 `agyBinary`、`agyHome`、`agyModel`、`agyThoughtLevel`；binary 用设备安装的 CLI，不能修改已有 release。
3. **权限与认证路径。** full-access 门禁、非交互请求处理、独立状态和日志；按选定方案验证凭据归属，不自动登录或复制凭据。
4. **真实兼容性验收。** 使用专用临时目录和明确开关的 live test，完成全部门槛后再讨论 prod 切换。

必测：同聊天 FIFO、跨聊天并发、并发上限、失败后出队、停止后新请求保留、等待发送时取消。
必测：空 new 后重启、真实历史续接、错误 cwd 拒绝、跨聊天/后端导入拒绝、load 历史不混入答案、配置持久化。
必测：文本/工具/思考穿插、多 chunk 正文、图片工具结果、未知事件、无正文、超大帧、反向问答与权限请求。
必测：生成中取消、已执行命令取消、子 Agent/后台任务清理、cancel 未确认、close 未确认、传输断开、worker 异常退出。
必测：关闭后不运行排队任务，整个自有进程树在项目退出期限内清理；不影响桌面端或其他环境。
必测：认证撤销、限流、版本升级、能力缺失、守护无交互重启；受限模式明确失败，登录共享回退符合选定规则。

行为实现后运行 `./gradlew test installDist`、`python3 scripts/check_file_lines.py`、`git diff --check`。
原始调研仅交付文档；后续已实现 AGY 后端并通过完整 `test installDist`、行数和 diff 检查。
使用本机已安装的 AGY 完成两项实测：并行会话及重启续接、运行中工具取消及子进程清理。
产物核对仅包含 `agy_setup.py` 辅助代码，不包含 AGY 二进制；未启用 AGY 时不进行可执行文件检查。

## 官方参考

- [CLI 命令、参数与配置](https://antigravity.google/docs/cli/reference)
- [Headless / stream-json](https://antigravity.google/docs/cli/headless)
- [Sandbox（CLI 标签）](https://antigravity.google/docs/sandbox?tab=cli)
- [安装与认证](https://antigravity.google/docs/install)
- 本机 `agy --help`、`agy help acp`、`agy changelog` 与本次 ACP 回执。

相关项目接口：`AgentRunner.kt`、`AgentSessionController.kt`、`BackendSpec.kt`、`RuntimeEnvironment.kt`。
可参照现有 `DeepSeekHarnessRunner` 的每轮关闭与恢复流程，以及 `DoubaoAcpClient` 的传输和反向请求处理；各自专属策略不能照搬。


## 独立 review 后的修复

2026-12-03：prod 的 AGY 轮次 COT 序列为 0，创建成功且没有 HTTP 失败。原因是 AGY 没有发出 START，CotEvents 在尚未开始的状态丢弃了全部正文/工具事件。已在本轮首个有效 AGY 事件前发送唯一 START，并以真实 AGY 事件验证 COT 编码输出、以 FakeCotApi 验证正文和工具事件交付。

- 新会话仅指定 model 时不继承切换前模型的思考强度；无思考选项的模型也可创建。恢复仍应用已登记的选择。
- Python/JVM 同时接受 PATH 命令名和绝对 agyBinary，拒绝非字符串字段；agyHome 必须为绝对路径字符串。
- 明确的认证、限流、网络、5xx、上下文长度失败按请求处理；恢复失败确认 close 后释放占用。未知内部错误仍遵循项目 FatalErrorHandler 规则，不将所有异常转为可恢复错误。
- 单独记录工具 ID 去重，展示仅保留最近 128 个；部分工具更新保留已有标题和输入，重复更新不切分正文。
- 注册写入 IOException 使用 STORAGE 分类；结束后的模型元数据写入失败保留本轮答案，并在当前进程下次恢复前重试保存。
- 未知 stopReason 返回协议失败，仍等待 session/close 清理证明；不再直接等待整个 ACP 进程退出。
- DeepSeek 与原生 Codex 的 Python/JVM 隔离检查均加入 AGY 状态和启动目录。
- AGY 每会话有界缓冲合并连续文本，忽略工具返回正文；真正超限仅取消该会话，不熔断共享读连接。COT 队列溢出保留已接收前缀，保持可见过程和终态。
- AGY 字段格式提前校验，配置卡后端拆为两行，跨工具思考添加有界分隔，补齐 Windows 身份/命令环境字段。
