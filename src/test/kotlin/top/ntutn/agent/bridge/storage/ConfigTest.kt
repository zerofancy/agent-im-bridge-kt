package top.ntutn.agent.bridge.storage

import com.lark.oapi.scene.registration.RegisterAppException
import com.lark.oapi.scene.registration.RegisterAppResult
import com.lark.oapi.scene.registration.UserInfo
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.*
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*

class ConfigTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `config round trip is private and does not expose credentials`() {
        val store = ConfigStore(directory.resolve("state/config.json"))
        assertNull(store.load())
        val config = BridgeConfig("cli_test", "very-secret", "ou_owner", "feishu")
        store.save(config)
        val loaded = assertNotNull(store.load())
        assertEquals("very-secret", loaded.appSecret)
        assertEquals("ou_owner", loaded.allowedUserId)
        assertFalse(config.toString().contains("very-secret"))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // Windows 无 posix 权限视图；私有性由 ACL / 用户主目录保证
    fun `private permissions are set on POSIX platforms`() {
        val store = ConfigStore(directory.resolve("state/config.json"))
        store.save(BridgeConfig("cli_test", "secret", "ou_owner", "feishu"))
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(store.path),
        )
        assertEquals(
            PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(store.path.parent),
        )
    }

    @Test
    fun `invalid config fails closed`() {
        val path = directory.resolve("config.json")
        Files.writeString(path, "{broken secret-content")
        val error = assertFailsWith<IllegalArgumentException> { ConfigStore(path).load() }
        assertFalse(error.message.orEmpty().contains("secret-content"))
        assertEquals("{broken secret-content", Files.readString(path))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // Windows 创建符号链接需要开发者模式 / 管理员权限
    fun `symlink config fails closed`() {
        val path = directory.resolve("config.json")
        Files.writeString(path, "{broken secret-content")
        val link = directory.resolve("link.json")
        Files.createSymbolicLink(link, path)
        assertFailsWith<IllegalArgumentException> { ConfigStore(link).load() }
    }

    @Test
    fun `traex queue status defaults to enabled and round-trips`() {
        val store = ConfigStore(directory.resolve("config.json"))
        store.save(BridgeConfig("cli_test", "secret", "ou_owner", "feishu"))
        assertTrue(assertNotNull(store.load()).traexQueueStatus, "缺少字段时默认开启")

        store.save(
            BridgeConfig(
                "cli_test",
                "secret",
                "ou_owner",
                "feishu",
                backend = "traex",
                traexQueueStatus = false,
            )
        )
        assertFalse(assertNotNull(store.load()).traexQueueStatus, "关闭状态应持久化")
    }

    @Test
    fun `traex model tiering defaults to enabled and round-trips`() {
        val store = ConfigStore(directory.resolve("config.json"))
        store.save(BridgeConfig("cli_test", "secret", "ou_owner", "feishu"))
        assertTrue(assertNotNull(store.load()).traexModelTiering, "缺少字段时默认开启")

        store.save(
            BridgeConfig(
                "cli_test",
                "secret",
                "ou_owner",
                "feishu",
                backend = "traex",
                traexModelTiering = false,
            )
        )
        assertFalse(assertNotNull(store.load()).traexModelTiering, "关闭状态应持久化")
    }

    @Test
    fun `traex fixed model defaults to empty and round-trips`() {
        val store = ConfigStore(directory.resolve("config.json"))
        store.save(BridgeConfig("cli_test", "secret", "ou_owner", "feishu"))
        assertEquals("", assertNotNull(store.load()).traexModel, "缺少字段时默认为空")

        store.save(
            BridgeConfig(
                "cli_test",
                "secret",
                "ou_owner",
                "feishu",
                backend = "traex",
                traexModel = "deepseek-v4.1-flash-1214",
            )
        )
        assertEquals(
            "deepseek-v4.1-flash-1214",
            assertNotNull(store.load()).traexModel,
            "固定模型应持久化",
        )
    }

    @Test
    fun `invalid config cannot replace existing credentials`() {
        val store = ConfigStore(directory.resolve("config.json"))
        store.save(BridgeConfig("cli_old", "secret", "ou_owner", "feishu"))
        assertFailsWith<IllegalArgumentException> {
            store.save(BridgeConfig("cli_new", "secret", "", "feishu"))
        }
        assertEquals("cli_old", store.load()?.appId)
    }

    @Test
    fun `Doubao and OpenCode require full access`() {
        assertFailsWith<IllegalArgumentException> {
            BridgeConfig(
                    "cli_test",
                    "secret",
                    "ou_owner",
                    "feishu",
                    sandboxMode = "read-only",
                    backend = "doubao",
                )
                .validate()
        }
        assertFailsWith<IllegalArgumentException> {
            BridgeConfig(
                    "cli_test",
                    "secret",
                    "ou_owner",
                    "feishu",
                    sandboxMode = "workspace-write",
                    backend = "opencode",
                )
                .validate()
        }
    }

    @Test
    fun `registration uses authenticated identity and requires fallback when missing`() {
        val result = RegisterAppResult("cli_test", "secret", UserInfo("ou_owner", "lark"))
        val config = registrationConfig(result) { error("Must not override authorized identity") }
        assertEquals("ou_owner", config.allowedUserId)
        assertEquals("lark", config.tenant)
        val missing = RegisterAppResult("cli_test", "secret", null)
        assertFailsWith<IllegalArgumentException> { registrationConfig(missing) { null } }
        assertEquals("ou_manual", registrationConfig(missing) { "ou_manual" }.allowedUserId)
    }

    @Test
    fun `registration errors are actionable without leaking server descriptions`() {
        for (code in listOf("expired_token", "access_denied", "network_error", "abort")) {
            val text = safeError(RegisterAppException(code, "secret-client-token"))
            assertFalse(text.contains("secret-client-token"))
            assertTrue(text.isNotBlank())
        }
        assertFalse(
            safeError(RuntimeException("secret-client-token")).contains("secret-client-token")
        )
    }
}
