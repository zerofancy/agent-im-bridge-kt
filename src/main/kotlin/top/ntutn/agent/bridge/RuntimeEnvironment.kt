package top.ntutn.agent.bridge

import com.google.gson.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import top.ntutn.agent.bridge.storage.BridgeConfig

/**
 * All mutable runtime paths are selected explicitly, never inherited from a model's environment.
 */
data class RuntimeEnvironment(val root: Path, val name: String, val release: String) {
    init {
        require(name in setOf("prod", "dev"))
        require(release.matches(Regex("[A-Za-z0-9._-]+")))
    }

    val directory: Path = root.resolve("environments/$name")
    val settings: JsonObject
        get() =
            JsonFiles.read(directory.resolve("runtime.json"))
                ?: error("缺少环境 runtime.json，请使用 bridgectl 初始化")

    val attachments: Path
        get() = directory.resolve("attachments")

    val temporary: Path
        get() = directory.resolve("tmp")

    val releaseDirectory: Path
        get() = root.resolve("releases/$release")

    fun options(): RunOptions {
        val s = settings
        return RunOptions(
            Path.of(s["workspace"].asString).toRealPath(),
            s.string("codexBinary") ?: "codex",
            true,
            s["maxConcurrentRuns"]?.asInt ?: 10,
            s.string("traexBinary") ?: "traex",
            s.string("opencodeBinary") ?: "opencode",
            s.string("doubaoBinary") ?: "doubao",
            if (name == "dev") {
                s.string("deepseekBinary")
                    ?: releaseDirectory.resolve("libexec/deepseek/dsh").toString()
            } else {
                releaseDirectory.resolve("libexec/deepseek/dsh").toString()
            },
            s.string("agyBinary") ?: "agy",
        )
    }

    fun backend(id: BackendId, options: RunOptions): BackendSpec {
        val s = settings
        fun path(key: String, fallback: String) =
            canonicalDirectory(Path.of(s.string(key) ?: directory.resolve(fallback).toString()))
        return when (id) {
            BackendId.OPENCODE -> {
                BackendSpec(id, options.opencodeBinary, path("opencodeHome", "backend/opencode"))
            }
            BackendId.CODEX -> {
                BackendSpec(id, options.binary, path("codexHome", "backend/codex"))
            }
            BackendId.TRAEX -> {
                BackendSpec(
                    id,
                    options.traexBinary,
                    path("traeCliHome", "backend/trae/cli"),
                    path("traeHome", "backend/trae"),
                )
            }
            BackendId.DOUBAO -> {
                BackendSpec(
                    id,
                    options.doubaoBinary,
                    path("doubaoHome", "backend/doubao"),
                    sessionRegistryRoot = directory.resolve("session-registry"),
                )
            }
            BackendId.AGY -> {
                BackendSpec(
                    id,
                    options.agyBinary,
                    path("agyHome", "backend/agy"),
                    sessionRegistryRoot = directory.resolve("session-registry"),
                    agyLaunchDirectory = directory.resolve("backend/agy-launch"),
                )
            }
            BackendId.DEEPSEEK -> {
                BackendSpec(
                    id,
                    options.deepseekBinary,
                    path("deepseekHome", "backend/deepseek"),
                    deepseekNode = s.string("deepseekNode"),
                    deepseekLaunchDirectory = directory.resolve("backend/deepseek-launch"),
                    deepseekCodexHome = path("codexHome", "backend/codex"),
                    deepseekPiAiProviders =
                        s.get("deepseekPiAiProviders")?.takeIf { it.isJsonObject }?.toString(),
                )
            }
        }.copy(temporaryRoot = temporary)
    }

    fun validate(config: BridgeConfig) {
        val other = root.resolve("environments/${if (name == "prod") { "dev" } else { "prod" }}")
        fun real(p: Path): Path = realRuntimePath(p)
        fun overlap(a: Path, b: Path) = a.startsWith(b) || b.startsWith(a)
        require(!overlap(real(directory), real(other))) { "环境状态目录重叠" }
        val own = settings
        for (key in listOf("deepseekHome", "deepseekNode", "deepseekBinary")) {
            if (own.has(key)) {
                val value = own[key]
                require(
                    value.isJsonPrimitive &&
                        value.asJsonPrimitive.isString &&
                        Path.of(value.asString).isAbsolute
                ) {
                    "$key 必须使用绝对路径"
                }
            }
        }
        if (own.has("deepseekPiAiProviders")) {
            val value = own["deepseekPiAiProviders"]
            require(value.isJsonObject) { "deepseekPiAiProviders 必须是以 provider 为键的对象" }
            val profiles = value.asJsonObject
            require(profiles.entrySet().size <= 32) { "deepseekPiAiProviders 配置过多" }
            require(value.toString().toByteArray(Charsets.UTF_8).size <= 64 * 1024) {
                "deepseekPiAiProviders 配置过大"
            }
            for ((provider, profile) in profiles.entrySet()) {
                require(provider.matches(Regex("[a-z0-9][a-z0-9-]{0,127}"))) {
                    "deepseekPiAiProviders provider 名称无效"
                }
                require(profile.isJsonObject) { "deepseekPiAiProviders provider 定义无效" }
            }
        }
        require(name != "prod" || own.string("deepseekBinary") == null) {
            "正式环境 DeepSeek 必须使用当前发布快照的 CLI，不能覆盖 deepseekBinary"
        }
        val theirs = JsonFiles.read(other.resolve("runtime.json"))
        val otherConfig = JsonFiles.read(other.resolve("config.json"))
        require(otherConfig?.string("appId") != config.appId) { "调试和正式环境不能使用相同机器人" }
        fun roots(s: JsonObject, base: Path): List<Path> =
            listOf(
                    Path.of(s["workspace"].asString),
                    Path.of(s.string("codexHome") ?: base.resolve("backend/codex").toString()),
                    Path.of(s.string("doubaoHome") ?: base.resolve("backend/doubao").toString()),
                    Path.of(
                        s.string("deepseekHome") ?: base.resolve("backend/deepseek").toString()
                    ),
                    base.resolve("backend/deepseek-launch"),
                    Path.of(s.string("agyHome") ?: base.resolve("backend/agy").toString()),
                    base.resolve("backend/agy-launch"),
                    Path.of(s.string("traeHome") ?: base.resolve("backend/trae").toString()),
                    Path.of(
                        s.string("opencodeHome") ?: base.resolve("backend/opencode").toString()
                    ),
                    Path.of(s.string("traeCliHome") ?: base.resolve("backend/trae/cli").toString()),
                )
                .map(::real)
        if (theirs != null) {
            require(
                roots(own, directory).none { a -> roots(theirs, other).any { b -> overlap(a, b) } }
            ) {
                "调试和正式的模型目录或工作目录重叠"
            }
        }
        val ownRoots = roots(own, directory)
        if (config.backend == BackendId.AGY.configValue) {
            for (key in listOf("agyHome", "agyBinary")) {
                if (own.has(key)) {
                    val field = own[key]
                    require(field.isJsonPrimitive && field.asJsonPrimitive.isString) {
                        "$key 必须是字符串"
                    }
                    val value = field.asString
                    require(value.isNotBlank()) { "$key 不能为空" }
                    val containsPath = value.contains('/') || value.contains('\\')
                    require(key == "agyBinary" && !containsPath || Path.of(value).isAbsolute) {
                        "$key 必须使用绝对路径，agyBinary 也允许 PATH 中的命令名"
                    }
                }
            }
            val state =
                real(Path.of(own.string("agyHome") ?: directory.resolve("backend/agy").toString()))
            val launch = real(directory.resolve("backend/agy-launch"))
            require(!overlap(state, launch)) { "AGY 状态和启动目录必须独立" }
            val peers =
                listOf(
                    real(Path.of(own["workspace"].asString)),
                    real(directory.resolve("backend/deepseek-launch")),
                    real(Path.of(System.getProperty("user.home"), ".gemini")),
                ) +
                    listOf(
                            "codexHome" to "backend/codex",
                            "doubaoHome" to "backend/doubao",
                            "deepseekHome" to "backend/deepseek",
                            "traeHome" to "backend/trae",
                            "opencodeHome" to "backend/opencode",
                            "traeCliHome" to "backend/trae/cli",
                        )
                        .map { (key, fallback) ->
                            real(Path.of(own.string(key) ?: directory.resolve(fallback).toString()))
                        }
            require(peers.none { overlap(state, it) || overlap(launch, it) }) {
                "AGY 状态和启动目录必须独立于工作目录、其他后端与桌面 ~/.gemini"
            }
        }
        if (config.backend == BackendId.DEEPSEEK.configValue) {
            val deepseek =
                real(
                    Path.of(
                        own.string("deepseekHome")
                            ?: directory.resolve("backend/deepseek").toString()
                    )
                )
            val launch = real(directory.resolve("backend/deepseek-launch"))
            val otherRoots =
                listOf(
                    real(Path.of(own["workspace"].asString)),
                    real(
                        Path.of(
                            own.string("codexHome") ?: directory.resolve("backend/codex").toString()
                        )
                    ),
                    real(
                        Path.of(
                            own.string("doubaoHome")
                                ?: directory.resolve("backend/doubao").toString()
                        )
                    ),
                    real(
                        Path.of(
                            own.string("traeHome") ?: directory.resolve("backend/trae").toString()
                        )
                    ),
                    real(
                        Path.of(
                            own.string("traeCliHome")
                                ?: directory.resolve("backend/trae/cli").toString()
                        )
                    ),
                    real(
                        Path.of(
                            own.string("opencodeHome")
                                ?: directory.resolve("backend/opencode").toString()
                        )
                    ),
                    real(Path.of(System.getProperty("user.home"), ".dsh")),
                    real(
                        Path.of(
                            own.string("agyHome") ?: directory.resolve("backend/agy").toString()
                        )
                    ),
                    real(directory.resolve("backend/agy-launch")),
                )
            require(
                !overlap(deepseek, launch) &&
                    otherRoots.none { overlap(deepseek, it) || overlap(launch, it) }
            ) {
                "DeepSeek 状态和启动目录必须独立于工作目录、其他后端及桌面 ~/.dsh"
            }
            if (config.deepseekCodexEnabled) {
                val rawHome =
                    own.string("codexHome")?.let(Path::of) ?: directory.resolve("backend/codex")
                require(rawHome.isAbsolute) { "DeepSeek Codex 子智能体 codexHome 必须使用绝对路径" }
                val codex = real(rawHome)
                val nativePeers =
                    listOf(
                        deepseek,
                        launch,
                        real(Path.of(own["workspace"].asString)),
                        real(Path.of(System.getProperty("user.home"), ".dsh")),
                        real(directory.resolve("backend/agy-launch")),
                    ) +
                        listOf(
                                "doubaoHome" to "backend/doubao",
                                "traeHome" to "backend/trae",
                                "traeCliHome" to "backend/trae/cli",
                                "opencodeHome" to "backend/opencode",
                                "agyHome" to "backend/agy",
                            )
                            .map { (key, fallback) ->
                                real(
                                    Path.of(
                                        own.string(key) ?: directory.resolve(fallback).toString()
                                    )
                                )
                            }
                require(nativePeers.none { overlap(codex, it) }) {
                    "DeepSeek Codex 子智能体状态必须独立于工作目录与其他后端目录"
                }
            }
        }
        require(
            ownRoots.none {
                overlap(it, real(other)) || overlap(it, real(root.resolve("releases")))
            }
        ) {
            "工作目录或模型目录不能覆盖其他环境及发布目录"
        }
        JsonFiles.directory(temporary)
        JsonFiles.directory(attachments)
    }

    fun validateDefaultWorkspace(target: Path) {
        val own = settings
        val other = root.resolve("environments/${if (name == "prod") { "dev" } else { "prod" }}")
        val theirs = JsonFiles.read(other.resolve("runtime.json"))
        val protected =
            stateRoots(own, directory) +
                listOf(realRuntimePath(other), realRuntimePath(root.resolve("releases"))) +
                listOfNotNull(theirs?.let { realRuntimePath(Path.of(it["workspace"].asString)) }) +
                theirs?.let { stateRoots(it, other) }.orEmpty()
        val real = realRuntimePath(target)
        require(protected.none { real.startsWith(it) || it.startsWith(real) }) {
            "默认工作目录不能覆盖当前环境状态目录、其他环境及发布目录"
        }
    }

    private fun stateRoots(s: JsonObject, base: Path): List<Path> =
        listOf(
                base.resolve("backend"),
                base.resolve("attachments"),
                base.resolve("tmp"),
                base.resolve("session-registry"),
                Path.of(s.string("codexHome") ?: base.resolve("backend/codex").toString()),
                Path.of(s.string("doubaoHome") ?: base.resolve("backend/doubao").toString()),
                Path.of(s.string("deepseekHome") ?: base.resolve("backend/deepseek").toString()),
                base.resolve("backend/deepseek-launch"),
                Path.of(s.string("agyHome") ?: base.resolve("backend/agy").toString()),
                base.resolve("backend/agy-launch"),
                Path.of(s.string("traeHome") ?: base.resolve("backend/trae").toString()),
                Path.of(s.string("opencodeHome") ?: base.resolve("backend/opencode").toString()),
                Path.of(s.string("traeCliHome") ?: base.resolve("backend/trae/cli").toString()),
            )
            .map(::realRuntimePath)

    fun verifyClasspath() {
        val actual =
            Path.of(RuntimeEnvironment::class.java.protectionDomain.codeSource.location.toURI())
                .toRealPath()
        require(actual.startsWith(releaseDirectory.toRealPath().resolve("lib"))) {
            "禁止直接从构建目录运行，请使用 bridgectl dev/start"
        }
    }

    companion object {
        fun current(): RuntimeEnvironment {
            val root =
                System.getenv("BRIDGE_ROOT")
                    ?: throw IllegalArgumentException(
                        "请使用 bridgectl dev 或 bridgectl start --env prod；不再直接运行构建产物"
                    )
            return RuntimeEnvironment(
                Path.of(root).toRealPath(),
                System.getenv("BRIDGE_ENV") ?: "dev",
                System.getenv("BRIDGE_RELEASE") ?: throw IllegalArgumentException("缺少不可变发布版本"),
            )
        }
    }
}

/**
 * Resolve existing ancestors as well: a not-yet-created child of a symlink must not bypass
 * isolation.
 */
internal fun realRuntimePath(path: Path): Path {
    val absolute = path.toAbsolutePath().normalize()
    if (Files.exists(absolute)) {
        return absolute.toRealPath()
    }
    val parent = absolute.parent ?: return absolute
    return realRuntimePath(parent).resolve(absolute.fileName)
}
