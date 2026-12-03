package top.ntutn.agent.bridge

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.storage.BridgeConfig
import top.ntutn.agent.bridge.storage.ConfigStore

class AgyConfigurationTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `configuration opt in and model choice round trip without binary probing`() {
        val config =
            BridgeConfig(
                "cli_test",
                "test",
                "ou_test",
                "feishu",
                "danger-full-access",
                "agy",
                agyModel = "gemini-4-carbon",
                agyThoughtLevel = "low",
                agyAllowSharedAuth = true,
            )
        val store = ConfigStore(temp.resolve("config.json"))
        store.save(config)
        val loaded = assertNotNull(store.load())
        assertEquals("gemini-4-carbon", loaded.agyModel)
        assertEquals("low", loaded.agyThoughtLevel)
        assertTrue(loaded.agyAllowSharedAuth)
        assertEquals(
            "agy",
            loaded.withBackend(BackendSelection(BackendId.AGY, SandboxMode.FULL_ACCESS)).backend,
        )
        assertFailsWith<IllegalArgumentException> {
            BridgeConfig("cli_test", "test", "ou_test", "feishu", "danger-full-access", "agy")
                .validate()
        }
        // Neither configuration nor factory creation starts an optional backend.
        val other =
            createAgentRunner(
                BackendSpec(BackendId.CODEX, "missing-codex", temp),
                SandboxMode.READ_ONLY,
            )
        other.close()
    }

    @Test
    fun `runtime selection preserves installed binary and separate state directory`() {
        val directory = temp.resolve("environments/dev")
        Files.createDirectories(directory)
        Files.writeString(
            directory.resolve("runtime.json"),
            json("workspace" to temp.toRealPath().toString(), "agyBinary" to "/installed/agy")
                .toString(),
        )
        val runtime = RuntimeEnvironment(temp, "dev", "snapshot")
        val backend = runtime.backend(BackendId.AGY, runtime.options())
        assertEquals("/installed/agy", backend.binary)
        assertTrue(backend.runtimeRoot.endsWith("backend/agy"))
        assertEquals(directory.resolve("session-registry"), backend.sessionRegistryRoot)
        assertEquals(directory.resolve("backend/agy-launch"), backend.agyLaunchDirectory)
        assertTrue(validBackendSessionId(BackendId.AGY, "11111111-1111-4111-8111-111111111111"))
        assertFalse(validBackendSessionId(BackendId.AGY, "conversation-other"))
    }

    @Test
    fun `card switching requires local auth opt in and preserves AGY settings`(): Unit =
        runBlocking {
            val runtime = RuntimeEnvironment(temp, "dev", "snapshot")
            val store = ConfigStore(InstanceConfigCardController.configPath(runtime))
            val controller =
                InstanceConfigCardController(
                    runtime,
                    RunOptions(temp),
                    BackendId.CODEX,
                    SandboxMode.READ_ONLY,
                    store,
                    sendCard = { _, _ -> },
                    updateCard = { _, _ -> },
                )
            fun config(allow: Boolean) =
                BridgeConfig(
                    "cli_test",
                    "test",
                    "ou_test",
                    "feishu",
                    agyModel = "gemini-4-carbon",
                    agyThoughtLevel = "low",
                    agyAllowSharedAuth = allow,
                )
            suspend fun switch(backend: String) {
                assertTrue(
                    controller.handle(
                        ConfigActionInput(
                            "message-$backend",
                            "chat",
                            "ou_test",
                            InstanceConfigCardController.ACTION_NAME,
                            null,
                            mapOf("kind" to "backend", "backend" to backend),
                        )
                    )
                )
            }
            store.save(config(false))
            switch("agy")
            assertEquals("codex", store.load()?.backend)
            store.save(config(true))
            switch("agy")
            assertEquals("agy", store.load()?.backend)
            assertEquals("danger-full-access", store.load()?.sandboxMode)
            switch("traex")
            val final = assertNotNull(store.load())
            assertEquals("gemini-4-carbon", final.agyModel)
            assertEquals("low", final.agyThoughtLevel)
            assertTrue(final.agyAllowSharedAuth)
            assertEquals(SandboxMode.FULL_ACCESS, parseBackendSelection("agy").sandboxMode)
        }

    @Test
    fun `runtime permits PATH command names but rejects non string AGY fields`() {
        val workspace = Files.createDirectories(temp.resolve("workspace"))
        val runtime = RuntimeEnvironment(temp, "dev", "snapshot")
        Files.createDirectories(runtime.directory)
        val path = runtime.directory.resolve("runtime.json")
        val config =
            BridgeConfig(
                "cli_test",
                "test",
                "ou_test",
                "feishu",
                "danger-full-access",
                "agy",
                agyAllowSharedAuth = true,
            )
        Files.writeString(
            path,
            json("workspace" to workspace.toString(), "agyBinary" to "agy").toString(),
        )
        runtime.validate(config)
        for (key in listOf("agyBinary", "agyHome")) {
            for (literal in listOf("123", "true", "null", "{}", "[]", "\"\"")) {
                val value = json("workspace" to workspace.toString())
                value.add(key, com.google.gson.JsonParser.parseString(literal))
                Files.writeString(path, value.toString())
                assertFailsWith<IllegalArgumentException> { runtime.validate(config) }
            }
        }
    }

    @Test
    fun `DeepSeek and native Codex cannot overlap AGY state or launch directories`() {
        val workspace = Files.createDirectories(temp.resolve("workspace"))
        val runtime = RuntimeEnvironment(temp, "dev", "snapshot")
        Files.createDirectories(runtime.directory)
        val path = runtime.directory.resolve("runtime.json")
        val common = temp.resolve("shared-state").toString()
        Files.writeString(
            path,
            json("workspace" to workspace.toString(), "deepseekHome" to common, "agyHome" to common)
                .toString(),
        )
        val config =
            BridgeConfig("cli_test", "test", "ou_test", "feishu", "danger-full-access", "deepseek")
        assertFailsWith<IllegalArgumentException> { runtime.validate(config) }
        Files.writeString(
            path,
            json(
                    "workspace" to workspace.toString(),
                    "codexHome" to runtime.directory.resolve("backend/agy-launch").toString(),
                )
                .toString(),
        )
        val native =
            BridgeConfig(
                "cli_test",
                "test",
                "ou_test",
                "feishu",
                "danger-full-access",
                "deepseek",
                deepseekCodexEnabled = true,
            )
        assertFailsWith<IllegalArgumentException> { runtime.validate(native) }
    }
}
