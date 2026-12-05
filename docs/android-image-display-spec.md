# Android 图片显示与受鉴权传输 Spec

状态：Draft  
日期：2026-12-05  
范围：Agent 原生输出图片附件（`request.images`）在服务端受鉴权传输与 Android 端 Coil 3 缩略图展示及按需查看原图；不涉及 Markdown 内嵌图渲染与 Android 上行发图。

## 1. 目标

让 Android 客户端能够安全、省流量地查看桌面/远程会话中 Agent 输出的原生图片附件：

- **默认只加载缩略图**：聊天消息流只请求服务端压缩后的预览图（`variant=preview`），避免无损 PNG 原图在蜂窝网络下造成高流量、慢加载与内存压力；
- **按需查看原图**：点击缩略图进入全屏预览，默认复用已缓存预览图秒开并支持缩放；用户主动点击「查看原图」后才拉取原图（`variant=original`）；
- **安全与权限一致**：图片二进制通过 Bridge 现有 HTTPS 反向代理与 Bearer 鉴权链路传输，不经过外部对象存储，不将凭据放入 URL，退出登录时清理客户端缓存；
- **平滑兼容**：兼容历史已落盘的旧 `DesktopHistory` 记录、桌面端既有本地读取逻辑，以及旧服务端滚动升级。

## 2. 非目标

- 不实现 Android 端 Markdown 富文本渲染，也不解析正文中的外链 `https://` 图片或工作区本地相对路径图片。
- 不实现 Android 端选择/上传图片给 Agent（上行附件）。
- 不支持 GIF / APNG / 动态 WebP 动图或非图片文件下载（沿用 [native-image-reply-spec.md](native-image-reply-spec.md) 的静态图片边界）。
- 不引入 R2 或其他外部对象存储中转。
- 相册保存与系统分享不纳入首期验收门槛（留作后续独立扩展）。

## 3. 协议与数据模型

### 3.1 `DesktopHistory` 持久化与 Snapshot 格式

`DesktopHistory` 维持 `version = 1`，在 `requests[].images[]` 中向后兼容地扩展字段：

```json
{
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "path": "/abs/path/to/images/550e8400-e29b-41d4-a716-446655440000.png",
  "mime": "image/png",
  "width": 1600,
  "height": 900,
  "size": 1482910
}
```

规则：

1. **新交付图片**：`OutgoingImages` 在校验解码阶段已经获取宽高，`PreparedImage` 可直接携带 `width`、`height`（或由 `sendImage` 记录）；`DesktopHistory.sendImage` 生成小写标准 UUID 作为 `id` 与文件名 `<id>.png`，原子提交 `id`、`path`、`mime`、`width`、`height`、`size`。
2. **存量历史兼容**：历史文件中仅有 `path` 与 `mime` 的记录无需迁移。构建快照与可访问索引时，若 `path` 位于当前环境 `imageDirectory` 直属子项且文件名为 `<uuid>.png`，自动推导其 `id`；`width`、`height`、`size` 为可选字段，缺失时省略。
3. **远程路径脱敏**：
   - 本机 `RuntimeControl` 路由保持返回 `path`，桌面端 [NativeReplyImage.kt](../desktop-app/src/main/kotlin/top/ntutn/agent/bridge/desktop/NativeReplyImage.kt) 无需同步改写即可继续工作；
   - 远程 `RemoteClientServer` 路由向 `DesktopApi` 传递远程视图标记，在 `/desktop/snapshot` 与 `/desktop/events` 的 `request.images[]` 中剥离宿主机 `path`，仅返回 `id`、`mime` 及可选的 `width`、`height`、`size`。
4. **旧服务端兼容**：Android 解析 `request.images[]` 时，若条目缺少有效 UUID `id`（连接未升级的旧服务端），不报协议错误，将其计入 `legacyAttachmentCount` 并降级显示占位提示「图片附件 N 张，请升级服务端或在桌面端查看」。

### 3.2 图片获取接口

新增受鉴权路由（同时挂载于 `RemoteClientServer` 与 `RuntimeControl`）：

`GET /desktop/images/{imageId}?variant=preview|original`

- **路径校验**：`imageId` 必须严格匹配小写标准 UUID（`[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}`），否则在路由层返回 `404`。
- **查询参数**：
  - `variant` 可选，缺省为 `original`；
  - 仅接受 `preview` 或 `original` 且不接受任何多余参数，非法参数返回 `400`；
  - 绝不通过 query 传递认证令牌。
- **鉴权与状态码**：
  - 必须携带有效 `Authorization: Bearer <token>`，未认证或过期返回 `401`（带 `WWW-Authenticate: Bearer`）；
  - 实例待激活时返回 `503`；
  - `imageId` 未登记在当前环境 `DesktopHistory` 中、或对应文件已缺失/非法时返回 `404`；
  - 图片并发下载/转码槽位饱和时返回 `429` 并带 `Retry-After`（如 `2`）。
- **响应头**：
  - `Content-Type`：`image/jpeg`（缩略图）或 `image/png`（原图或小图直出）；
  - `Content-Length`：精确字节数；
  - `Cache-Control: no-store`（禁止反向代理或共享中间层缓存私密图片；客户端缓存由 App 私有目录自行管理）；
  - `X-Content-Type-Options: nosniff`；
  - `Content-Disposition: inline`。

## 4. 服务端图片读取与预览图生成

### 4.1 索引与文件安全

- `DesktopHistory` 维护内存中的合法 `imageId -> Path` 只读索引（随 `data` 在 `mutex` 内同步更新），查找为 O(1)，不深拷贝整个历史 JSON。
- 请求处理流程：
  1. 在 `DesktopHistory.mutex` 内只做内存索引查询，拿到目标 `Path` 后立即释放锁；
  2. 在 `Dispatchers.IO` 锁外校验文件仍在 `imageDirectory` 内、无符号链接（`LinkOption.NOFOLLOW_LINKS` + 规范路径比对）、为常规文件且大小在 `1..10_000_000` 字节范围内；
  3. 使用固定缓冲区（如 64 KiB）在 `runInterruptible(Dispatchers.IO)` 中流式写出响应体，禁止 `readAllBytes()` 全量加载进堆内存。

### 4.2 预览图生成规则（`variant=preview`）

- **小图直出快速路径**：若原图尺寸满足 `max(width, height) <= 1080` 且原文件大小 `<= 100 KiB`，直接流式返回原 PNG（`Content-Type: image/png`），不生成重复预览文件，同时保留清晰的小尺寸图表/文字截图。
- **缩放与转码**：
  - 目标长边上限 `1080 px`，等比缩小，不放大；使用双线性/双三次插值；
  - 将含透明通道的 PNG 合成到白色不透明背景（`BufferedImage.TYPE_INT_RGB`），避免 JDK JPEG 编码器输出色偏或失败；
  - 使用 JDK 21 内置 `ImageIO` JPEG 编码器输出（质量 `0.82`），不新增服务端第三方图片编解码依赖；
  - 解码前复核图片头尺寸边界（沿用 `OutgoingImages` 的像素与宽高上限），防止被外部篡改的磁盘文件触发内存膨胀。
- **惰性缓存与并发控制**：
  - 预览图缓存路径：`<imageDirectory>/previews/<imageId>.jpg`，目录和文件沿用 `PlatformFiles.setPrivatePermissions`；
  - 写入流程：在 `previews/` 写临时文件后 `ATOMIC_MOVE` 替换目标文件，失败时清理临时文件；启动时清理 `previews/` 中遗留的临时文件；
  - 同一 `imageId` 的并发预览请求使用 single-flight 合并，避免重复转码；
  - 全局设置转码并发上限 `Semaphore(2)` 与图片流式传输并发上限 `Semaphore(8)`，避免多图并发拖慢 `HttpServer` 或占满宿主机 CPU。

### 4.3 连接超时

- `RemoteClientServer` 对普通 JSON 路由与 `variant=preview` 保持现有 35 秒连接上限；
- 对 `variant=original` 放宽连接上限至 **90 秒**，降低弱网下载数 MB 原图被中途截断的概率。
- 日志仅记录 `imageId`、`variant`、HTTP 状态码、字节数与脱敏错误类别，不记录宿主机路径、Token 或图片字节。

## 5. Android 客户端设计（Coil 3）

### 5.1 依赖与自定义 `Fetcher` 架构

- 在 [libs.versions.toml](../gradle/libs.versions.toml) 复用既有 `coil = "3.5.0"`，新增 `coil-compose` 并在 [android-app/build.gradle.kts](../android-app/build.gradle.kts) 引入。
- **不引入 `coil-network-okhttp`**，改为在客户端实现强类型模型 + 自定义 Coil 3 `Fetcher` 与 `Keyer`：
  - 避免 `coil-network-okhttp` 传递 OkHttp 4 与 Android 现有 OkHttp 5（`android-okhttp = 5.5.1`）产生依赖冲突；
  - 避免受 HTTP `Cache-Control: no-store` 影响导致客户端无法本地缓存；
  - 强制只允许拉取 `ChatImageRequest` 模型，绝不请求任意外部 URL。

```kotlin
internal enum class ChatImageVariant(val wireValue: String) {
    PREVIEW("preview"),
    ORIGINAL("original"),
}

internal data class ChatImageRequest(
    val origin: HttpUrl,
    val environment: String,
    val deviceId: String,
    val imageId: String,
    val variant: ChatImageVariant,
)
```

- **传输层复用**：
  - 在 `ChatTransport` / `ChatClient` / `SessionChatTransport` 中新增受鉴权二进制读取方法 `fetchImage(origin, token, imageId, variant, destination)`；
  - 复用 `DeviceSessionManager.access()` 与单次 `401` 刷新重试逻辑；刷新失败触发登录失效（`onUnauthorized`）；
  - 复用 `bridgeClientBuilder()`：禁用重定向、禁用底层自动重试、强制 HTTPS；
  - 超时：预览图 `callTimeout = 30s`，原图 `callTimeout = 90s`；
  - 响应校验：仅接受 `200`，校验 `Content-Type` 为 `image/jpeg`、`image/png` 或 `image/webp`，并在流式读取时执行硬字节上限（`preview <= 2 MiB`，`original <= 10 MiB`），超限立即中止并报错。

### 5.2 缓存与生命周期管理

- 由应用级/会话持有的 `BridgeImageLoader` 统一创建并管理一个 Coil 3 `ImageLoader`，通过 `CompositionLocalProvider` 注入 Compose 树：
  - **内存缓存**：Coil 默认/最大约 20% 可用应用内存；
  - **磁盘缓存**：App 私有目录 `File(application.cacheDir, "chat-images")`，容量上限 **64 MiB**（LRU 自动淘汰）；
  - **缓存 Key**：`Keyer<ChatImageRequest>` 生成 `"${origin}|${environment}|${imageId}|${variant.wireValue}"`，不包含任何 Bearer Token，按服务器和环境严格隔离；
  - **登出与切会话清理**：在 `AuthViewModel` 退出登录、登录失效或切换服务器/环境时，同步清空内存缓存并在 `Dispatchers.IO` 清理磁盘缓存目录，防止私密图片残留；
  - **取消传播**：列表滚动离屏、切换会话、App 退后台或登出时，由 Coil 协程取消机制自动取消对应的 OkHttp `Call`。

### 5.3 UI 展示与交互

1. **消息流缩略图（默认只加载 `PREVIEW`）**：
   - 在 [ChatMessage.kt](../android-app/src/main/kotlin/top/ntutn/agent/bridge/android/ChatMessage.kt) 中替换原占位文案，渲染 `request.images`；
   - **单张图片**：宽撑满消息区，高限制在 `120.dp..320.dp`；若元数据含 `width`/`height`，按夹紧后的宽高比（`0.5f..2.5f`）预占位，避免加载完成时引起 `LazyColumn` 跳动、破坏 `followBottom`；
   - **多张图片（2–10 张）**：采用 2 列紧凑网格（固定圆角卡片与统一高宽比，如 `1f` 或 `4f / 3f`，`ContentScale.Crop`），避免多图消息占满数屏；
   - **状态反馈**：加载中显示占位底色与进度指示；失败显示明确提示（「图片加载失败」或「图片已不可用」）并提供**单张点击重试**按钮（通过局部重试序号重建 Coil 请求，不重载整个会话）。
2. **点击全屏预览与按需查看原图**：
   - 点击任意缩略图打开全屏预览弹窗（深色背景，支持系统返回键关闭）；
   - 打开瞬间优先展示已缓存的 `PREVIEW` 图（零白屏闪烁），支持双指缩放、拖动平移和双击缩放/复位；
   - 底部操作栏提供「查看原图」按钮（已知 `size` 时展示大小提示，例如 `查看原图（2.4 MB）`）；用户点击后才以 `ChatImageVariant.ORIGINAL` 触发加载，展示加载进度，加载成功后无缝切换为原图并标记「已是原图」；加载失败可原地重试，不丢失已显示的预览图；
   - 多图消息在全屏预览中支持左右切换（或上一张/下一张按钮）与序号显示（`1 / N`）。

## 6. 实现位置

| 端 | 职责 | 文件 |
|---|---|---|
| 服务端 | `PreparedImage` 补充宽高元数据 | `OutgoingImages.kt` |
| 服务端 | 图片 ID/尺寸记录、历史推导、只读索引与远程路径脱敏 | `desktop/DesktopHistory.kt` |
| 服务端 | 预览图惰性生成、single-flight、私有缓存与安全流式读取 | `desktop/DesktopImageStore.kt`（新增） |
| 服务端 | `GET /desktop/images/{id}` 路由分发与并发限流 | `desktop/DesktopApi.kt` |
| 服务端 | 远程 UUID 图片路由鉴权与差异化连接超时 | `remote/RemoteClientServer.kt` |
| Android | Coil 3 依赖声明 | `gradle/libs.versions.toml`、`android-app/build.gradle.kts` |
| Android | `ChatImage` 模型与旧服务端降级解析 | `android/ChatModels.kt` |
| Android | 受鉴权二进制图片下载与 401 自动续期 | `android/ChatClient.kt`、`android/SessionChatTransport.kt` |
| Android | Coil 3 `ImageLoader`、自定义 `Fetcher`、`Keyer` 与登出清缓存 | `android/ChatImageLoader.kt`（新增）、`android/AuthViewModel.kt`、`android/MainActivity.kt` |
| Android | 消息内缩略图网格与单张重试 | `android/ChatImages.kt`（新增）、`android/ChatMessage.kt` |
| Android | 全屏缩放查看器与按需加载原图 | `android/ChatImageViewer.kt`（新增） |

所有新增与修改文件须满足仓库单文件 ≤ 500 行约束。

## 7. 验收与测试

### 7.1 服务端离线测试
1. 新交付图片写入 `id` / `width` / `height` / `size`；旧历史仅含 `path`/`mime` 时仍可推导 `id` 并正常服务。
2. `RemoteClientServer` 返回的 `/desktop/snapshot` 与 `/desktop/events` 不含宿主机 `path`；`RuntimeControl` 仍保留 `path`，桌面端测试不受影响。
3. `GET /desktop/images/{id}` 覆盖：未认证 `401`、非法 UUID / 未登记 ID `404`、非法 `variant` 或多余 query `400`、符号链接或越界文件拒绝、待激活 `503`。
4. `variant=preview` 验证：大图等比缩放至长边 ≤ 1080px 且透明 PNG 转 JPEG 无异常、小图直出 PNG、二次请求命中 `previews/` 缓存、并发同图请求合并转码。
5. 验证文件读取与流式响应不在 `DesktopHistory.mutex` 内执行，且断连时正常取消清理。

### 7.2 Android 单元测试与构建验收
1. `ChatModels` 解析覆盖：含完整元数据、缺少可选尺寸、连接旧服务端无 `id` 时降级占位、非法 `id`/`mime` 拒绝。
2. `ChatClient` / `SessionChatTransport` / `ChatImageLoader` 使用 MockWebServer 覆盖：
   - 携带 Bearer 请求 `variant=preview`（不把 token 放入 URL）；
   - `401` 后自动刷新访问令牌并重试一次，刷新失效触发登出；
   - 拒绝重定向、非图片 `Content-Type` 与超限响应体；
   - 命中私有磁盘缓存后二次加载不再发网络请求；
   - 退出登录清空内存与磁盘缓存；
   - 聊天列表默认不发出 `variant=original` 请求，点击「查看原图」后才发出。
3. 构建与合规检查：
   - `./gradlew test installDist`
   - `./gradlew -p android-app --no-configuration-cache --console=plain testDebugUnitTest lintRelease assembleRelease`（验证 Coil 3 在 AGP 9.3 R8 下无缺失类/混淆崩溃）
   - `python3 scripts/check_file_lines.py`
4. 真机联调（`dev` 环境）：在蜂窝/弱网下验证单图、多图（≥ 4 张）消息缩略图加载、列表滚动 `followBottom` 不跳动、失败单张重试、全屏缩放、按需加载原图与退出登录清缓存。
