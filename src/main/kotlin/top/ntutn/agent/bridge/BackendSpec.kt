package top.ntutn.agent.bridge

import java.nio.file.Path
import top.ntutn.agent.bridge.backend.RpcFailure

enum class BackendId(val configValue: String, val displayName: String) {
    CODEX("codex", "Codex"),
    TRAEX("traex", "Traex"),
    OPENCODE("opencode", "OpenCode"),
    DOUBAO("doubao", "Doubao"),
    DEEPSEEK("deepseek", "DeepSeek Harness"),
    AGY("agy", "Antigravity CLI");

    companion object {
        fun parse(value: String): BackendId =
            entries.firstOrNull { it.configValue == value }
                ?: throw IllegalArgumentException(
                    "backend 必须为 codex、traex、opencode、doubao、deepseek 或 agy。"
                )
    }
}

data class BackendSpec(
    val id: BackendId,
    val binary: String,
    val runtimeRoot: Path,
    val sharedRoot: Path = runtimeRoot,
    val temporaryRoot: Path? = null,
    // Dedicated environment-global directory for Bridge-derived session registries, separate
    // from both chat workspaces and the CLI's own model state directory.
    val sessionRegistryRoot: Path? = null,
    internal val binaryArguments: List<String> = emptyList(),
    val deepseekNode: String? = null,
    val deepseekLaunchDirectory: Path? = null,
    val deepseekCodexHome: Path? = null,
    val deepseekPiAiProviders: String? = null,
    val agyLaunchDirectory: Path? = null,
) {
    val displayName: String
        get() = id.displayName

    val environment: Map<String, String>
        get() =
            (when (id) {
                BackendId.OPENCODE -> {
                    mapOf(
                        "XDG_DATA_HOME" to runtimeRoot.resolve("data").toString(),
                        "XDG_CONFIG_HOME" to runtimeRoot.resolve("config").toString(),
                        "XDG_CACHE_HOME" to runtimeRoot.resolve("cache").toString(),
                        "XDG_STATE_HOME" to runtimeRoot.resolve("state").toString(),
                    )
                }
                BackendId.CODEX -> {
                    mapOf("CODEX_HOME" to runtimeRoot.toString())
                }
                BackendId.TRAEX -> {
                    mapOf(
                        "TRAE_HOME" to sharedRoot.toString(),
                        "TRAECLI_HOME" to runtimeRoot.toString(),
                    )
                }
                BackendId.DOUBAO -> {
                    mapOf("DOUBAO_CLI_NO_UPDATE_CHECK" to "1")
                }
                BackendId.AGY -> {
                    emptyMap()
                }
                BackendId.DEEPSEEK -> {
                    mapOf(
                        "DSH_HOME" to runtimeRoot.toString(),
                        "DSH_AGENTS_HOME" to runtimeRoot.resolve("agents").toString(),
                        "DSH_TELEMETRY_DISABLED" to "1",
                    ) +
                        (deepseekNode?.let { mapOf("BRIDGE_DEEPSEEK_NODE" to it) } ?: emptyMap()) +
                        (deepseekPiAiProviders?.let {
                            mapOf("BRIDGE_DEEPSEEK_PI_AI_PROVIDERS_CONFIG" to it)
                        } ?: emptyMap()) +
                        (deepseekCodexHome?.let {
                            mapOf("BRIDGE_DEEPSEEK_CODEX_HOME" to it.toString())
                        } ?: emptyMap())
                }
            }) +
                (temporaryRoot?.let {
                    mapOf(
                        "TMPDIR" to it.toString(),
                        "TMP" to it.toString(),
                        "TEMP" to it.toString(),
                    )
                } ?: emptyMap())

    val excludeTurns: Boolean
        get() = id == BackendId.CODEX

    internal fun isMissingSession(error: RpcFailure, sessionId: String): Boolean =
        error.code == -32600 && error.diagnostic == "no rollout found for thread id $sessionId"

    // Verified against traex 0.204.1: other -32600 errors must never trigger a retry.
    internal fun isInactiveTurn(error: RpcFailure): Boolean =
        id == BackendId.TRAEX &&
            error.code == -32600 &&
            error.diagnostic == "no active turn to interrupt"

    companion object {
        fun resolve(
            id: BackendId,
            options: RunOptions,
            environment: Map<String, String> = System.getenv(),
            userHome: Path = Path.of(System.getProperty("user.home")),
        ): BackendSpec {
            fun root(name: String, fallback: Path) =
                canonicalDirectory(
                    environment[name]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: fallback
                )
            return when (id) {
                BackendId.OPENCODE -> {
                    BackendSpec(
                        id,
                        options.opencodeBinary,
                        root(
                            "BRIDGE_OPENCODE_HOME",
                            userHome.resolve(".agent-im-bridge-kt/backend/opencode"),
                        ),
                    )
                }
                BackendId.CODEX -> {
                    BackendSpec(id, options.binary, root("CODEX_HOME", userHome.resolve(".codex")))
                }
                BackendId.TRAEX -> {
                    val shared = root("TRAE_HOME", userHome.resolve(".trae"))
                    BackendSpec(
                        id,
                        options.traexBinary,
                        root("TRAECLI_HOME", shared.resolve("cli")),
                        shared,
                    )
                }
                BackendId.DOUBAO -> {
                    BackendSpec(
                        id,
                        options.doubaoBinary,
                        root(
                            "BRIDGE_DOUBAO_HOME",
                            userHome.resolve(".agent-im-bridge-kt/backend/doubao"),
                        ),
                    )
                }
                BackendId.DEEPSEEK -> {
                    BackendSpec(
                        id,
                        options.deepseekBinary,
                        root(
                            "BRIDGE_DEEPSEEK_HOME",
                            userHome.resolve(".agent-im-bridge-kt/backend/deepseek"),
                        ),
                    )
                }
                BackendId.AGY -> {
                    BackendSpec(
                        id,
                        options.agyBinary,
                        root("BRIDGE_AGY_HOME", userHome.resolve(".agent-im-bridge-kt/backend/agy")),
                    )
                }
            }
        }
    }
}
