package top.ntutn.agent.bridge.backend

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*

/** Uses only a host-installed CLI and temporary conversations; never starts a Bridge service. */
@EnabledIfEnvironmentVariable(named = "AGY_LIVE_TEST", matches = "1")
class AgyLiveTest {
    @TempDir lateinit var temp: Path
    private val mode = SandboxMode.FULL_ACCESS

    private fun runner() =
        AgyAcpRunner(
            BackendSpec(
                BackendId.AGY,
                System.getenv("BRIDGE_AGY_BINARY") ?: "agy",
                temp.resolve("state"),
            ),
            mode,
        )

    @Test
    fun `installed AGY handles parallel conversations and restores history after restart`(): Unit =
        runBlocking {
            val workspace = Files.createDirectories(temp.resolve("workspace")).toRealPath()
            val a = "AGY_A_" + UUID.randomUUID().toString().take(8)
            val b = "AGY_B_" + UUID.randomUUID().toString().take(8)
            var saved: String? = null
            runner().use { r ->
                r.checkAvailable()
                val codec = top.ntutn.agent.bridge.feishu.cot.CotEvents("native-cot")
                val wire = mutableListOf<com.google.gson.JsonObject>()
                val handle = AgentRunHandle().apply { onRunEvent = { wire += codec.accept(it) } }
                val first = async {
                    r.runControlled(
                        handle,
                        "Do not use tools. Remember $a. Reply only with $a.",
                        null,
                        workspace,
                        mode,
                    ) {
                        saved = it
                    }
                }
                val second = async {
                    r.run(
                        "Do not use tools. Reply only with $b.",
                        workspace = workspace,
                        sandboxMode = mode,
                    )
                }
                assertEquals(a, assertIs<AgentResult.Success>(first.await()).text.trim())
                assertEquals(b, assertIs<AgentResult.Success>(second.await()).text.trim())
                assertEquals("RUN_STARTED", wire.first().string("event_type"))
                assertTrue(wire.any { it.string("event_type") == "TEXT_MESSAGE_CONTENT" })
            }
            runner().use { r ->
                val result =
                    r.run(
                        "Do not use tools. Reply only with the marker I asked you to remember.",
                        saved,
                        workspace,
                        mode,
                    )
                assertEquals(a, assertIs<AgentResult.Success>(result).text.trim())
            }
        }

    @Test
    fun `installed AGY cancels a running tool and keeps the runtime usable`(): Unit = runBlocking {
        val workspace = Files.createDirectories(temp.resolve("workspace")).toRealPath()
        val started = CompletableDeferred<Unit>()
        val handle =
            AgentRunHandle().apply {
                onRunEvent = {
                    if (it.kind == AgentRunEvent.Kind.TOOL_START) {
                        started.complete(Unit)
                    }
                }
            }
        runner().use { r ->
            val task = async {
                r.runControlled(
                    handle,
                    "Use the terminal tool to run sleep 45 in the workspace. Do not use subagents or background jobs, do not read or write files. Only after sleep finishes, reply DONE.",
                    null,
                    workspace,
                    mode,
                ) {}
            }
            withTimeout(60_000) { started.await() }
            delay(500)
            val children =
                ProcessHandle.of(r.processId()!!).get().descendants().use {
                    it.toArray().map { value -> value as ProcessHandle }
                }
            handle.requestStop()
            assertEquals(
                AgentResult.Kind.STOPPED,
                assertIs<AgentResult.Failure>(withTimeout(30_000) { task.await() }).kind,
            )
            withTimeout(5_000) {
                while (children.any { it.isAlive }) {
                    delay(50)
                }
            }
            assertTrue(r.healthy())
            assertEquals(
                "OK",
                assertIs<AgentResult.Success>(
                        r.run(
                            "Do not use tools. Reply only OK.",
                            workspace = workspace,
                            sandboxMode = mode,
                        )
                    )
                    .text
                    .trim(),
            )
        }
    }
}
