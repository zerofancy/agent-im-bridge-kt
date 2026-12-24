# 后端配置

[返回项目首页](../README.md)

Codex、Traex、OpenCode、Doubao、DeepSeek Harness、AGY 的选择、认证与启动参数。

## 后端配置与启动参数

编辑 `~/.agent-im-bridge-kt/environments/<环境>/config.json` 的 `backend` 字段，重启生效。支持小写 `codex`、`traex`、`opencode`、`doubao`、`deepseek`、`agy`；缺少字段的旧配置沿用 Codex，首次绑定显式保存 `"backend": "codex"`。例如在原有飞书凭证字段之外设置：

```json
"backend": "traex",
"sandboxMode": "read-only",
"traexQueueStatus": true,
"traexModelTiering": true,
"traexModel": ""
```

`traexQueueStatus` 控制是否展示模型容量排队状态，默认 `true`。`traexModelTiering` 控制是否启用模型档位自动升/降，默认 `true`；关闭后整条档位功能退出（不探测负载、不自动升降，`/better`、`/worse` 也被拒绝）。两者都只对 Traex 生效，其他后端忽略这些字段，修改后重启生效。`traexModel` 为 Traex 固定模型 ID，缺省空串交给后端默认模型；非空时每一轮都用该模型覆盖提交，通常与 `traexModelTiering=false` 搭配把 Traex 锁到指定模型。

`traexQueueStatus` 控制是否展示模型容量排队状态，默认 `true`；它是唯一只对 Traex 生效的展示开关，其他后端忽略该字段，修改后重启生效。

启动设置保存在同一环境的 `runtime.json`，通过 `bridgectl init` 或迁移生成。修改后重启生效，不由聊天命令修改：

```json
{
  "workspace": "/absolute/path/to/project",
  "java": "/absolute/path/to/jdk/bin/java",
  "python": "/absolute/path/to/python3",
  "codexBinary": "/opt/homebrew/bin/codex",
  "traexBinary": "/opt/homebrew/bin/traex",
  "opencodeBinary": "/absolute/path/to/opencode",
  "doubaoBinary": "/absolute/path/to/doubao",
  "maxConcurrentRuns": 10
}
```

模型目录默认是该环境的 `backend/codex`、`backend/trae`、`backend/trae/cli`、`backend/opencode` 与 `backend/doubao`，可以通过 `codexHome`、`traeHome`、`traeCliHome`、`opencodeHome`、`doubaoHome` 显式配置。守护启动时清除调用者的模型目录环境变量，由 Bridge 为后端设置本环境路径。首次旧环境迁移会显式登记旧路径以保留模型登录与历史。

后端只由机器人配置的 `backend` 字段决定；指定可执行文件不会切换后端。每个实例启动独立后端服务，失败不回退、不连接桌面端服务。任务没有自动超时，使用聊天 `/stop` 主动停止。访问模式只由该环境的 `sandboxMode` 决定，重启生效。

### AGY（Antigravity CLI）

AGY 使用设备已安装的 `agy acp --stdio --process-per-session`。Bridge 不下载、内置、固定或更新 AGY 二进制；只有当前配置 `backend=agy` 时才查找和启动 AGY，其他后端可在未安装 AGY 的设备上正常运行。

AGY 原生登录与本机 Antigravity App、CLI、IDE 共享系统钥匙串。首次启用前须在本机明确允许共享原生账号；向导会询问，已有配置可设置：

```json
"backend": "agy",
"sandboxMode": "danger-full-access",
"agyAllowSharedAuth": true,
"agyModel": "gemini-4-neon",
"agyThoughtLevel": "high"
```

`agyAllowSharedAuth` 默认 false，未明确启用时拒绝使用 AGY；它只允许 AGY 原生账号共用，不允许共用机器人、Bridge 状态或会话绑定。Bridge 不复制凭据、不自动登录，也不调用可能清除其他产品授权的 logout。需要登录时先在设备前台终端运行 `agy` 完成原生登录；守护启动不触发交互授权。

V1 仅支持 full-access；`plan` 和 AGY terminal sandbox 不能替代项目的只读/工作区写隔离，受限配置拒绝启动。交互式权限请求仅对当前运行会话返回 offered 的一次性许可；其他反向交互请求被拒绝，Agent 可用普通正文向用户提问。

`runtime.json` 可设置 `agyBinary` 为已安装 CLI 的绝对路径；否则从已配置 PATH 查找 `agy`。`agyHome` 默认本环境的 `backend/agy`，文件状态通过 `--gemini-dir` 和 `--app-data-dir` 放在此目录，进程 cwd 单独设置为 `backend/agy-launch`。聊天 cwd 由 ACP new/resume 明确传入；所有 Bridge 文件状态和会话登记按 dev/prod 隔离，拒绝与桌面 `~/.gemini` 或工作目录重叠。

每个实例拥有一个 ACP 前端，AGY 为会话管理 worker。文本分片拼接，思考与工具状态使用现有 COT，工具返回不进入最终答案。`/stop` 使用原生 cancel 并等待原 prompt 终态；停止或连接结果不明时持续占槽，不重放请求。每轮结束确认 close 后释放占用，下一轮恢复同一持久会话；整个 Bridge 退出才按统一预算清理自有进程树。

`/new` 可创建空持久会话，随后沿用项目现有初始化轮次调度；`/resume` 仅允许当前聊天登记的会话。AGY 原生可能接受不同 cwd 的恢复，Bridge 通过独立登记拒绝这种切换。模型和思考强度从 ACP 实际选项读取并持久登记，恢复旧会话时重新应用原选择，修改默认配置只影响新会话。`agyModel` 使用 `configOptions` 的 model 选择值，如 `gemini-4-neon`；两项留空时采用创建会话时的原生默认值，支持的选项以本机 CLI 为准。

离线测试覆盖协议路由、分片、停止、会话和配置恢复、目录校验与可选依赖检查。使用 `AGY_LIVE_TEST=1 ./gradlew :test --tests '*backend.AgyLiveTest'` 运行临时会话实测；使用本机原生登录，可能消耗模型额度。设计与原始调研见 [AGY 后端调研](agy-backend-research.md)。

### DeepSeek Harness

使用设备系统已安装的 Harness ACP 后端（dsh），需先自行安装 Node ≥24.9.0 与 dsh；配置示例：

```json
"backend": "deepseek",
"sandboxMode": "read-only",
"deepseekProvider": "deepseek-official",
"deepseekModel": "deepseek-v4-flash"
```

首次在前台运行 `./bridgectl dev` 或 `./bridgectl init --env prod`，选择 DeepSeek。向导检测 Node 24.9+，将解释器绝对路径保存到本环境 `runtime.json` 的 `deepseekNode`。登录态直接复用系统 `~/.dsh/.credentials.yaml`（支持 `deepseek-official`、`openai-codex` 以及 `xiaomi` 等 pi-ai 目录中的 provider），不强制按实例隔离登录态；未配置时再通过前台向导完成对应 provider 的 API Key 或 OAuth 授权。不能把凭据发到聊天中，守护重启不会触发交互登录。默认模型仅影响新会话；修改模型后重启，再 `/new` 使用新选择，旧会话保留已存模型。

通过 pi-ai 目录路由其他模型（例如 Xiaomi MiMo `mimo-v2.6-flash` 或 ChatGPT-6.1 Sol）的配置示例：

```json
"backend": "deepseek",
"sandboxMode": "danger-full-access",
"deepseekProvider": "xiaomi",
"deepseekModel": "mimo-v2.6-flash"
```

```json
"backend": "deepseek",
"sandboxMode": "danger-full-access",
"deepseekProvider": "openai-codex",
"deepseekModel": "gpt-6.1-sol"
```

受控 profile 按配置的 `deepseekProvider` 启用对应的官方适配器，并将凭据源指向系统 `~/.dsh/.credentials.yaml`（可通过 `BRIDGE_DEEPSEEK_CREDENTIALS_PATH` 显式覆盖），不复制桌面 profile 或允许用户插件层。向导只读取公开的 credential 描述（是否已配置、来源或记录类型），不读取或返回凭据正文。

`runtime.json` 的 `deepseekPiAiProviders` 可声明 pi-ai 目录之外的自定义 provider（如桌面 `~/.dsh/cordis.patch.yml` 中的本地代理配置），不读取桌面 patch 文件本身；provider 的 `apiKeyEnv` 指向凭据引用名，复用 `~/.dsh/.credentials.yaml` 中的登录态。配置示例：

```json
"deepseekPiAiProviders": {
  "arkcli-agent-plan": {
    "api": "openai-completions",
    "apiKeyEnv": "ARKCLI_CUSTOM_API_KEY",
    "baseURL": "http://127.0.0.1:18322/v1",
    "displayName": "Ark Agent Plan",
    "models": [
      {
        "id": "coze-2.2-turbo",
        "contextWindow": 1048576,
        "maxTokens": 262144,
        "input": ["text", "image"],
        "reasoningEfforts": {"high": "high", "low": "low", "max": "max"},
        "compat": {"supportsReasoningEffort": true, "thinkingFormat": "openai"}
      }
    ]
  }
}
```

配合 `config.json` 的 `"deepseekProvider": "arkcli-agent-plan"`、`"deepseekModel": "coze-2.2-turbo"` 使用。启动时按 profile 的 `apiKeyEnv` 查询凭据是否已配置；`--bridge-auth-status` 与向导据此显示登录状态，不读取或输出凭据正文。provider 定义仅接受对象形式，最多 32 个 provider、整体不超过 64 KiB。

认证记录存在不代表服务端仍接受它。明确的 OAuth 拒绝、限流、额度和网络失败会结束当前模型请求并返回失败，Bridge 保持运行；日志记录 RPC 方法、编号、错误码、分类与原始错误详情以便排查。未知内部异常仍交由 FatalErrorHandler 退出恢复，不能通过吞掉所有 `-32603` 错误掩盖策略或编程故障。已明确结束的失败轮次会完成初始化提交记录，关闭会话确认后才释放运行槽位。

实例的运行目录默认位于 `environments/<环境>/backend/deepseek`（可通过 `runtime.json` 的 `deepseekHome` 指定绝对路径），用于存放本实例的会话、附件与临时状态；登录凭据复用系统 `~/.dsh/.credentials.yaml`。进程 cwd 是环境专用的 `backend/deepseek-launch`，聊天工作目录通过 ACP new/resume 显式传入；该启动目录不能包含 `.env`。外部环境变量中的 Key 和 Node 注入不会被继承，遥测关闭。

API Key 向导会在交互终端显示完整的本地临时登录网址及 SSH 端口转发提示。远程使用时先将显示的端口转发到本机，再用完整网址打开；其中的临时 token 是启动认证所需，不要将网址写入服务日志或发到聊天中。配置入口始终只绑定回环地址，完成或取消后关闭自有进程。

发行包只包含受控 wrapper、profile 补丁和 Bridge helper 插件；dsh 及其 npm 依赖、Codex 由部署设备自行安装（Node ≥24.9.0），Bridge 运行时从 PATH 或 `BRIDGE_DEEPSEEK_CLI` 显式绝对路径解析系统 dsh，不内置固定版本、锁文件或完整性清单。默认从当前不可变 release 的 `libexec/deepseek/dsh` wrapper 启动，wrapper 完成环境裁剪、profile 校验后转发到系统 dsh；仅 DEV/隔离兼容性测试允许设置绝对 `deepseekBinary` 指向可执行 CLI，PROD 禁止此覆盖。升级回滚只切换 Bridge wrapper 与策略插件，系统 dsh 版本由设备侧自行管理。

支持 `read-only`、`workspace-write`、`danger-full-access`，策略插件在创建、恢复和执行前强制本机选择，审批为 `never`。受限模式需要可用并满足要求的本地沙箱，插件缺失或沙箱失败会拒绝执行，不自动放宽。平台实际可用性需按测试记录判断；网络访问不受文件写入模式限制。

`/new` 创建空持久会话后再排队唯一初始化轮次；`/resume` 只允许 Bridge 已登记的会话，无法从 ACP 确认来源的桌面会话不能导入。每轮执行结束都关闭其运行作用域，下一轮恢复同一 ID，保留历史并清理后台子 Agent。`/stop` 使用 ACP 原生取消，等待原 prompt 终态和会话清理；30 秒未确认会提示并保持占槽，不杀其他聊天共用的服务进程。

恢复请求发出后取消时，晚到成功仍须确认会话关闭；晚到的明确参数/目录/占用拒绝只释放该请求的本地占用，不关闭其他持有者的会话。连接失效或结果不明时保留占用，直到自有后端进程退出才释放。

ACP 输出已提交的助手消息和工具状态，不是 Web 界面的逐 token 增量。最终回复只取本轮最后一条合格的公开助手正文；推理和工具结果不混入答案。V1 主要支持文本、已有附件路径/链接及工具过程，原生图片、计划审批和交互问答 UI 尚未接入。设计依据见 [DeepSeek Harness 接入 spec](deepseek-harness-integration-spec.html)。

飞书和 Telegram 的回复卡片显示 ACP 会话实际报告的模型 ID；恢复旧会话时保留该会话的模型，不以新会话默认配置替代。模型配置更新会同步到最终卡片，只有后端明确报告的推理强度才会展示；元数据缺失时省略对应字段。

DSH 内可启用原生 Codex 子智能体；父会话与主模型仍由 DSH 执行，`subagent_codex` 把独立任务交给固定版本的原生 Codex app-server，再将答案交回父会话。配置：

```json
"deepseekCodexEnabled": true,
"deepseekCodexModel": "gpt-5.6-sol"
```

默认关闭，修改后重启生效。原生模型的源码缺省值为 `gpt-6-astra`；上述示例选择 `gpt-5.6-sol`。当前仅 `danger-full-access` 提供该工具；只读、工作区写模式不注册原生提供方，运行前的策略守卫也会拒绝调用。原生模型单独配置，不随 DSH 主模型切换；固定原生版本当前不支持 DSH 主模型的 `gpt-6.1-sol` ID。可以向 DSH 发送“用 Codex 审查当前项目，并汇总发现的问题”。每次委派使用全新临时 Codex 线程，不续接子任务上下文；父会话保留任务结果。

Codex 子智能体可通过 `runtime.json` 的 `codexHome` 直接指向系统 `~/.codex` 复用登录态（未设置时默认 `backend/codex`）；Codex CLI 同样使用设备系统已安装版本。配置时仅需避免与工作目录或其他后端运行目录重叠。

子智能体插件与 Codex 来自设备系统安装，Bridge 不固定其版本、不打包平台 native 可执行文件，也不回退或锁定系统 PATH 之外的制品。Bridge 生命周期适配会先发原生中断，等待对应轮次终态后才关闭输入并回收空闲子进程；连接失效且仍存活时保持占用。整体 Bridge 退出仍按 5 秒期限清理自有进程树。原生 Codex 的推理与工具过程不透传为父会话正文。

### Doubao

Doubao 使用 `doubao acp serve` 的 ACP v1 stdio 接入。每个 Bridge 实例拥有一个常驻子进程，多聊天按现有 FIFO 和并发上限调度。需安装支持 ACP Native 接口的官方 CLI（已验证 2.38.4）并预先登录。

```json
"backend": "doubao",
"sandboxMode": "danger-full-access",
"feishuProgressMode": "cot"
```

Doubao 仅支持 `danger-full-access`；低权限配置会拒绝启动。`runtime.json` 可设置 `doubaoBinary`；默认使用 PATH 中的 `doubao`，关闭自更新检查。进程启动目录为环境内的 `backend/doubao-launch`，每个聊天目录通过 ACP new/load 的 cwd 独立传入。Bridge 会话登记、临时目录与 COT 恢复记录按环境隔离。

Native 登录、账号和 Agent 侧会话沿用 Doubao CLI 的现有状态，可以由 dev/prod 共用。隔离要求仅适用于 Bridge 层的机器人配置、会话绑定、工作目录选择、附件、临时文件、COT 恢复记录等存储；`doubaoHome` 是 Bridge 自身状态目录，不作为 Native 账号隔离配置。不需要登记 Native 状态归属或配置独立 OS 用户。

`cot` 模式展示默认折叠的思考、公开说明与工具过程，最终答案独立结果卡交付。思考来自 ACP 的明确思考事件，独立累积、分片节流，不进入最终答案，日志与本地 COT 恢复记录不保存正文。显式 `cardkit` 配置保留单卡展示。模型和推理强度取会话实际报告的配置，恢复旧会话不覆盖为新会话默认值。

Doubao 支持 `/new`、`/resume`。空 ACP 会话在首次 prompt 前不可跨进程恢复，因此 `/new` 仍在同一会话中执行一次 `InitialSessionPrompt` 初始化，不额外排队第二轮，无模型自动超时。新会话使用 UUID；旧数字 ID 经目录列表核实后映射到 `conversation-<ID>`，对外保留旧 ID，普通消息遇到本地登记缺失、完整列表查无旧映射或原生会话已不存在时，会提示上下文已失效，再新建会话处理本条消息一次。显式选择的会话和初始化提交结果不明的会话保留原绑定。仅允许当前聊天已登记的会话；CLI/TUI 可互续不代表允许导入外部活动不明的会话。

共享进程保留已打开会话，后续直接 prompt；已加载会话达到 64 个后停止向旧进程提交新任务，等待在途操作结束，再轮换并按需 load 历史。并发创建可短暂超过该软阈值，额外数量受在途操作量约束。轮换期间的等待可由 stop 取消。没有单会话 close RPC，不会为了某个聊天停止共享进程。

`/stop` 使用原生 session/cancel，等待原 prompt 可信终态；停止未确认或连接失效但进程仍存活时保持占槽，不自动重放。整体退出才按统一 5 秒清理预算回收自身进程树。认证或 CLI 版本变化需重启 Bridge；日志记录错误码与原始错误详情以便排查。设计及实测限制见 [ACP 接入调研](doubao-acp-research.md)。

### OpenCode

Bridge 不绑定 OpenCode 的精确版本；启动时通过健康检查和实际 Server API 交互验证兼容性。配置片段：

```json
"backend": "opencode",
"sandboxMode": "danger-full-access"
```

OpenCode 的工具审批不能替代操作系统沙箱。当前仅支持本机显式选择 `danger-full-access`；`read-only` 与 `workspace-write` 会拒绝启动，不会自动放宽权限。旧环境仍默认使用 Codex 和只读模式。

`runtime.json` 可设置 `opencodeBinary`（可执行文件绝对路径）和 `opencodeHome`（默认本环境的 `backend/opencode`）。其 `config`、`data`、`cache`、`state` 分别作为 XDG 根目录；配置文件实际位于 `config/opencode/opencode.json`，认证位于 `data/opencode/auth.json`。环境间禁止目录重叠。子进程不继承调用者的 OpenCode 配置变量或供应商 API Key；应在本环境完成认证及模型配置。

在前台终端运行 `./bridgectl dev` 时，如缺少认证，会调用独立环境的 `opencode auth login`；守护启动不会触发交互登录。模型可在上述 OpenCode 配置文件设置，例如 `"model": "供应商/模型ID"`。认证文件存在仅表示已配置，实际可用性取决于对应供应商。

Bridge 启动 `opencode serve --hostname 127.0.0.1 --port 0 --pure`，使用随机本机端口与临时 Basic Auth 密码；禁用外部插件和会话自动分享，不干预 OpenCode 自身的自动升级设置。使用独立会话和目录路由，先保存会话再发送请求；每轮从当前目录的 OpenCode 配置读取模型并显式提交，因此修改默认模型后可继续使用已有会话。执行过程展示工具状态及调用参数：bash 命令保留换行，read 等工具参数以格式化 JSON 展示；保留最近的完整记录，超长参数截断，不展示工具返回正文。SSE 驱动流式展示，同时查询消息快照补齐遗漏；SSE 断开后继续通过快照更新。最终答案只取本轮已完成的助手正文，不包含推理、工具结果或压缩摘要。

`/stop` 使用原生 abort 并等待本轮结束；连接结果不明时持续占槽、查询状态，不重发提示词。交互式权限请求和 question 工具请求会被拒绝，模型仍可通过普通文本向用户提问。关闭 Bridge 时先请求停止，等待最多 5 秒后清理自身 OpenCode 进程树。

协议参考：[Server API](https://opencode.ai/docs/server/)、[权限](https://opencode.ai/docs/permissions/)。离线测试覆盖执行和停止流程；可运行 `OPENCODE_LIVE_TEST=1 ./gradlew test --tests '*backend.OpenCodeLiveTest'`，使用本机 OpenCode 与临时本地模拟供应商验证真实协议，不使用账号凭证或付费模型。
