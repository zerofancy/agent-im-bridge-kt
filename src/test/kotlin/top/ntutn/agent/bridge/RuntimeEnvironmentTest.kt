package top.ntutn.agent.bridge

import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.storage.BridgeConfig

class RuntimeEnvironmentTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `Doubao environments may share agent account while Bridge storage stays separate`() {
        val prod = RuntimeEnvironment(temp, "prod", "version")
        val dev = RuntimeEnvironment(temp, "dev", "version")
        val prodWork = Files.createDirectory(temp.resolve("prod-work"))
        val devWork = Files.createDirectory(temp.resolve("dev-work"))
        val prodConfig =
            BridgeConfig(
                "cli_prod",
                "secret",
                "ou_owner",
                "feishu",
                SandboxMode.FULL_ACCESS.cliValue,
                "doubao",
            )
        val devConfig =
            BridgeConfig(
                "cli_dev",
                "secret",
                "ou_owner",
                "feishu",
                SandboxMode.FULL_ACCESS.cliValue,
                "doubao",
            )
        JsonFiles.write(
            prod.directory.resolve("runtime.json"),
            json("workspace" to prodWork.toString()),
        )
        JsonFiles.write(
            dev.directory.resolve("runtime.json"),
            json("workspace" to devWork.toString()),
        )
        JsonFiles.write(
            prod.directory.resolve("config.json"),
            json("appId" to "cli_prod", "backend" to "doubao"),
        )
        JsonFiles.write(
            dev.directory.resolve("config.json"),
            json("appId" to "cli_dev", "backend" to "doubao"),
        )
        prod.validate(prodConfig)
        dev.validate(devConfig)
        assertNotEquals(
            prod.backend(BackendId.DOUBAO, prod.options()).runtimeRoot,
            dev.backend(BackendId.DOUBAO, dev.options()).runtimeRoot,
        )
        assertNotEquals(
            prod.backend(BackendId.DOUBAO, prod.options()).sessionRegistryRoot,
            dev.backend(BackendId.DOUBAO, dev.options()).sessionRegistryRoot,
        )
    }

    @Test
    fun `uncreated child of symlink resolves to actual directory`() {
        val real = Files.createDirectory(temp.resolve("real"))
        val link =
            try {
                Files.createSymbolicLink(temp.resolve("link"), real)
            } catch (_: FileSystemException) {
                assumeTrue(false, "当前 Windows 账户没有创建符号链接的权限")
                return
            }
        assertEquals(
            real.toRealPath().resolve("future/child"),
            realRuntimePath(link.resolve("future/child")),
        )
    }

    @Test
    fun `environment never inherits ambient backend roots and rejects overlap`() {
        val env = RuntimeEnvironment(temp, "dev", "version")
        val work = Files.createDirectory(temp.resolve("dev-work"))
        JsonFiles.write(env.directory.resolve("runtime.json"), json("workspace" to work.toString()))
        val config = BridgeConfig("dev-app", "secret", "ou_owner", "feishu")
        env.validate(config)
        val backend = env.backend(BackendId.CODEX, env.options())
        assertEquals(env.directory.resolve("backend/codex"), backend.runtimeRoot)
        assertEquals(env.temporary.toString(), backend.environment["TMPDIR"])
        val opencode = env.backend(BackendId.OPENCODE, env.options())
        assertEquals(env.directory.resolve("backend/opencode"), opencode.runtimeRoot)
        assertEquals(env.temporary.toString(), opencode.environment["TMPDIR"])
        val doubao = env.backend(BackendId.DOUBAO, env.options())
        assertEquals(env.directory.resolve("backend/doubao"), doubao.runtimeRoot)
        assertEquals("1", doubao.environment["DOUBAO_CLI_NO_UPDATE_CHECK"])
        assertEquals(env.temporary.toString(), doubao.environment["TMPDIR"])
        val peer = temp.resolve("environments/prod")
        JsonFiles.write(peer.resolve("runtime.json"), json("workspace" to work.toString()))
        JsonFiles.write(peer.resolve("config.json"), json("appId" to "prod-app"))
        assertFailsWith<IllegalArgumentException> { env.validate(config) }
    }

    @Test
    fun `OpenCode custom state cannot overlap the other environment`() {
        val env = RuntimeEnvironment(temp, "dev", "version")
        val work = Files.createDirectory(temp.resolve("work"))
        val peerWork = Files.createDirectory(temp.resolve("peer-work"))
        val shared = temp.resolve("shared-opencode")
        JsonFiles.write(
            env.directory.resolve("runtime.json"),
            json("workspace" to work.toString(), "opencodeHome" to shared.toString()),
        )
        JsonFiles.write(
            temp.resolve("environments/prod/runtime.json"),
            json("workspace" to peerWork.toString(), "opencodeHome" to shared.toString()),
        )
        assertFailsWith<IllegalArgumentException> {
            env.validate(BridgeConfig("cli_dev", "secret", "ou_owner", "feishu"))
        }
    }

    @Test
    fun `Doubao custom state cannot overlap the other environment`() {
        val env = RuntimeEnvironment(temp, "dev", "version")
        val work = Files.createDirectory(temp.resolve("work"))
        val peerWork = Files.createDirectory(temp.resolve("peer-work"))
        val shared = temp.resolve("shared-doubao")
        JsonFiles.write(
            env.directory.resolve("runtime.json"),
            json("workspace" to work.toString(), "doubaoHome" to shared.toString()),
        )
        JsonFiles.write(
            temp.resolve("environments/prod/runtime.json"),
            json("workspace" to peerWork.toString(), "doubaoHome" to shared.toString()),
        )
        assertFailsWith<IllegalArgumentException> {
            env.validate(BridgeConfig("cli_dev", "secret", "ou_owner", "feishu"))
        }
    }

    @Test
    fun `same bot rejected and mutable classpath cannot start as a release`() {
        val env = RuntimeEnvironment(temp, "dev", "version")
        JsonFiles.write(env.directory.resolve("runtime.json"), json("workspace" to temp.toString()))
        JsonFiles.write(temp.resolve("environments/prod/config.json"), json("appId" to "same"))
        assertFailsWith<IllegalArgumentException> {
            env.validate(BridgeConfig("same", "secret", "ou_owner", "feishu"))
        }
        Files.createDirectories(env.releaseDirectory.resolve("lib"))
        assertFailsWith<IllegalArgumentException> { env.verifyClasspath() }
    }
}
