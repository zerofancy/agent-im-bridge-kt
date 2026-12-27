package top.ntutn.agent.bridge.storage

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import top.ntutn.agent.bridge.*

class BridgeConfig(
    val appId: String,
    val appSecret: String,
    val allowedUserId: String,
    val tenant: String,
    val sandboxMode: String = "read-only",
    val backend: String = "codex",
    val feishuProgressMode: String = "cot",
    /** 是否展示模型容量排队状态。默认开启，只在 Traex 后端生效。 */
    val traexQueueStatus: Boolean = true,
    /** 是否启用模型档位自动升/降。默认开启，只在 Traex 后端生效；关闭即整条功能退出。 */
    val traexModelTiering: Boolean = true,
    val deepseekProvider: String = "deepseek-official",
    val deepseekModel: String = "deepseek-v4-flash",
    val deepseekCodexEnabled: Boolean = false,
    val deepseekCodexModel: String = "gpt-6-astra",
    val agyModel: String = "",
    val agyThoughtLevel: String = "",
    /** Explicit local opt-in: AGY native authentication is shared with desktop/CLI. */
    val agyAllowSharedAuth: Boolean = false,
    /** Traex 固定模型 ID；非空时每一轮都覆盖该模型，自动档位（traexModelTiering）不生效。空串使用后端默认模型。 */
    val traexModel: String = "",
    /** 中间阶段性回复外发模式：throttled（默认节流合并直发）、all（全量直发）、off（关闭，仅保留过程视图）。 */
    val commentaryMode: String = CommentaryMode.THROTTLED.configValue,
) {
    val platform: String
        get() =
            when (tenant) {
                "feishu",
                "lark" -> {
                    "feishu"
                }
                "telegram" -> {
                    "telegram"
                }
                else -> {
                    "unknown"
                }
            }

    fun validate() {
        SandboxMode.parse(sandboxMode)
        val backendId = BackendId.parse(backend)
        require(deepseekProvider.isNotBlank() && deepseekModel.isNotBlank()) {
            "DeepSeek provider 和 model 不能为空。"
        }
        require(
            listOf(deepseekProvider, deepseekModel, deepseekCodexModel).all {
                it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl)
            }
        ) {
            "DeepSeek provider、model 或 Codex 子智能体 model 格式无效。"
        }
        if (backendId == BackendId.AGY) {
            require(agyAllowSharedAuth) { "AGY 使用系统原生共享登录；请在本机显式设置 agyAllowSharedAuth=true。" }
        }
        require(agyModel.length <= 256 && agyModel.none(Char::isISOControl)) { "AGY model 格式无效。" }
        require(
            traexModel.length <= 256 && traexModel.none(Char::isISOControl)
        ) { "Traex 固定模型格式无效。" }
        require(agyThoughtLevel in setOf("", "low", "medium", "high", "xhigh", "max")) {
            "AGY thought level 格式无效。"
        }
        if (backendId in setOf(BackendId.OPENCODE, BackendId.DOUBAO, BackendId.AGY)) {
            require(sandboxMode == SandboxMode.FULL_ACCESS.cliValue) {
                "${backendId.displayName} 仅支持 danger-full-access。"
            }
        }
        require(feishuProgressMode in setOf("cardkit", "cot")) {
            "feishuProgressMode 必须为 cardkit 或 cot。"
        }
        CommentaryMode.parse(commentaryMode)
        when (tenant) {
            "feishu",
            "lark" -> {
                require(appId.startsWith("cli_") && appSecret.isNotBlank()) { "飞书应用配置不完整，请重新绑定。" }
                require(allowedUserId.startsWith("ou_") && allowedUserId.length > 3) {
                    "需要有效的用户 open_id（ou_ 开头）。"
                }
            }
            "telegram" -> {
                require(appId.isNotBlank()) { "需要 Telegram Bot Token。" }
                require(allowedUserId.isNotBlank()) { "需要 Telegram 用户 ID（数字）。" }
            }
            else -> {
                error("tenant 必须为 feishu/lark/telegram。")
            }
        }
    }
    // Deliberately not a data class: generated toString must never expose credentials.
}

class ConfigStore(val path: Path) {
    private val gson = GsonBuilder().setPrettyPrinting().create()

    fun load(): BridgeConfig? {
        if (!Files.exists(path, NOFOLLOW_LINKS)) {
            return null
        }
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "配置必须是普通文件，不能是符号链接。" }
        PlatformFiles.setPrivatePermissions(path, directory = false)
        return try {
            val json = JsonParser.parseString(Files.readString(path)).asJsonObject
            BridgeConfig(
                    json["appId"].asString,
                    json["appSecret"].asString,
                    json["allowedUserId"].asString,
                    json["tenant"].asString,
                    if (json.has("sandboxMode")) {
                        val mode = json["sandboxMode"]
                        require(mode.isJsonPrimitive && mode.asJsonPrimitive.isString)
                        mode.asString
                    } else {
                        "read-only"
                    },
                    if (json.has("backend")) {
                        val backend = json["backend"]
                        require(backend.isJsonPrimitive && backend.asJsonPrimitive.isString)
                        backend.asString
                    } else {
                        "codex"
                    },
                    json["feishuProgressMode"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                        it.asString
                    } ?: "cot",
                    json["traexQueueStatus"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean)
                        it.asBoolean
                    } ?: true,
                    json["traexModelTiering"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean)
                        it.asBoolean
                    } ?: true,
                    json["deepseekProvider"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                        it.asString
                    } ?: "deepseek-official",
                    json["deepseekModel"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                        it.asString
                    } ?: "deepseek-v4-flash",
                    json["deepseekCodexEnabled"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean)
                        it.asBoolean
                    } ?: false,
                    json["deepseekCodexModel"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                        it.asString
                    } ?: "gpt-6-astra",
                    json["agyModel"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                        it.asString
                    } ?: "",
                    json["agyThoughtLevel"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                        it.asString
                    } ?: "",
                    json["agyAllowSharedAuth"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean)
                        it.asBoolean
                    } ?: false,
                    json["traexModel"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                        it.asString
                    } ?: "",
                    json["commentaryMode"]?.let {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                        it.asString
                    } ?: CommentaryMode.THROTTLED.configValue,
                )
                .also { it.validate() }
        } catch (_: Exception) {
            throw IllegalArgumentException("配置文件无效，请检查 $path；不会自动覆盖已有配置。")
        }
    }

    fun save(config: BridgeConfig) {
        config.validate()
        val directory = path.toAbsolutePath().parent
        PlatformFiles.createDirectories(directory)
        require(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "配置目录不能是符号链接。" }
        PlatformFiles.setPrivatePermissions(directory, directory = true)
        val temp = PlatformFiles.createTempFile(directory, ".config-", ".tmp")
        try {
            Files.writeString(temp, gson.toJson(config) + "\n")
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
