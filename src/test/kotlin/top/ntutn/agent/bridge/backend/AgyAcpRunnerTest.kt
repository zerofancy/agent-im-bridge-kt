package top.ntutn.agent.bridge.backend

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*

class AgyAcpRunnerTest {
    @TempDir lateinit var temp: Path
    private val mode = SandboxMode.FULL_ACCESS

    private fun backend(): BackendSpec {
        val script = temp.resolve("agy.py")
        Files.writeString(script, javaClass.getResource("/fake-agy-acp.py")!!.readText())
        check(script.toFile().setExecutable(true))
        val (binary, args) = testScriptCommand(script)
        return BackendSpec(BackendId.AGY, binary, temp.resolve("runtime"), binaryArguments = args)
    }

    private fun runner(model: String = "gemini-4-carbon", thought: String = "low") =
        AgyAcpRunner(backend(), mode, model, thought)

    private suspend fun waitFile(name: String) =
        withTimeout(5_000) {
            while (!Files.exists(temp.resolve(name))) {
                delay(10)
            }
        }

    @Test
    fun `persists before prompt joins chunks exposes thoughts and closes session`(): Unit =
        runBlocking {
            val progress = mutableListOf<AgentProgress>()
            val events = mutableListOf<AgentRunEvent>()
            var saved: String? = null
            var submitted = 0
            runner().use { runner ->
                val handle =
                    AgentRunHandle().apply {
                        onProgress = { progress += it }
                        onRunEvent = { events += it }
                        onSubmitted = { submitted++ }
                        onSubmitting = {
                            assertNotNull(saved)
                            assertTrue(
                                requests(temp).none { it.string("method") == "session/prompt" }
                            )
                        }
                    }
                val result =
                    runner.runControlled(handle, "hello", null, temp, mode) {
                        assertTrue(requests(temp).none { it.string("method") == "session/prompt" })
                        saved = it
                    }
                assertEquals("final hello", assertIs<AgentResult.Success>(result).text)
                assertEquals(1, submitted)
                assertEquals("gemini-4-carbon", handle.runMeta?.model)
                assertEquals("low", handle.runMeta?.effort)
                assertTrue(progress.any { it.answer == "process text" })
                assertTrue(events.isNotEmpty())
                assertFalse(progress.toString().contains("SECRET"))
                assertTrue(runner.healthy())
                assertTrue(requests(temp).any { it.string("method") == "session/close" })
            }
            assertFalse(
                ProcessHandle.of(Files.readString(temp.resolve("pid")).toLong())
                    .map { it.isAlive }
                    .orElse(false)
            )
        }

    @Test
    fun `empty native sessions resume after restart with stored model and workspace`(): Unit =
        runBlocking {
            val session = runner().use { it.createSession(temp, mode) }
            runner("gemini-4-neon", "high").use { runner ->
                assertEquals(temp.toRealPath(), runner.inspectSession(session.id).workspace)
                val handle = AgentRunHandle()
                val result = runner.runControlled(handle, "again", session.id, temp, mode) {}
                assertEquals("final again", assertIs<AgentResult.Success>(result).text)
                assertEquals("gemini-4-carbon", handle.runMeta?.model)
                assertEquals("low", handle.runMeta?.effort)
                val other = Files.createDirectory(temp.resolve("other"))
                assertFailsWith<SessionControlException> {
                    runner.prepareResume(session.id, other, mode)
                }
                assertFailsWith<SessionControlException> {
                    runner.inspectSession("11111111-1111-4111-8111-111111111111")
                }
            }
        }

    @Test
    fun `concurrent sessions stay separate and stop does not cancel common reader`(): Unit =
        runBlocking {
            runner().use { runner ->
                val stopped = AgentRunHandle()
                val task = async { runner.runControlled(stopped, "wait", null, temp, mode) {} }
                val id = withTimeout(5_000) { stopped.threadId.await() }
                waitFile("waiting-$id")
                val other = async { runner.run("other", workspace = temp, sandboxMode = mode) }
                stopped.requestStop()
                assertEquals(
                    AgentResult.Kind.STOPPED,
                    assertIs<AgentResult.Failure>(withTimeout(5_000) { task.await() }).kind,
                )
                assertEquals("final other", assertIs<AgentResult.Success>(other.await()).text)
                assertEquals(
                    "final next",
                    assertIs<AgentResult.Success>(runner.run("next", id, temp, mode)).text,
                )
                assertTrue(runner.healthy())
            }
        }

    @Test
    fun `storage failure and stop before submission never send prompt`(): Unit = runBlocking {
        runner().use { runner ->
            val result =
                runner.run("hello", workspace = temp, sandboxMode = mode) { throw IOException() }
            assertEquals(AgentResult.Kind.STORAGE, assertIs<AgentResult.Failure>(result).kind)
            val handle = AgentRunHandle()
            val stopped =
                runner.runControlled(handle, "hello", null, temp, mode) { handle.requestStop() }
            assertEquals(AgentResult.Kind.STOPPED, assertIs<AgentResult.Failure>(stopped).kind)
            assertTrue(requests(temp).none { it.string("method") == "session/prompt" })
        }
    }

    @Test
    fun `full access permissions use offered one-shot option and empty output stays empty`(): Unit =
        runBlocking {
            runner().use { runner ->
                val answer = runner.run("permission", workspace = temp, sandboxMode = mode)
                assertEquals("allow-this-call", assertIs<AgentResult.Success>(answer).text)
                assertEquals(
                    AgentResult.Kind.EMPTY,
                    assertIs<AgentResult.Failure>(
                            runner.run("empty", workspace = temp, sandboxMode = mode)
                        )
                        .kind,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                AgyAcpRunner(backend(), SandboxMode.READ_ONLY)
            }
        }

    @Test
    fun `unconfirmed cancellation occupies slot until owned process exits`(): Unit = runBlocking {
        Files.createFile(temp.resolve("ignore-cancel"))
        val runner = runner()
        try {
            val handle = AgentRunHandle()
            val task = async { runner.runControlled(handle, "wait", null, temp, mode) {} }
            val id = withTimeout(5_000) { handle.threadId.await() }
            waitFile("waiting-$id")
            handle.requestStop()
            waitFile("cancel-$id")
            delay(150)
            assertTrue(task.isActive)
            withContext(Dispatchers.IO) { runner.close() }
            withTimeout(5_000) { task.join() }
            assertEquals(
                AgentResult.Kind.START,
                assertIs<AgentResult.Failure>(
                        runner.run("queued", workspace = temp, sandboxMode = mode)
                    )
                    .kind,
            )
        } finally {
            runner.close()
        }
    }

    @Test
    fun `late empty session creation closes before returning cancellation`(): Unit = runBlocking {
        Files.createFile(temp.resolve("delay-new"))
        runner().use { runner ->
            val task = async { runner.createSession(temp, mode) }
            withTimeout(5_000) {
                while (requests(temp).none { it.string("method") == "session/new" }) {
                    delay(10)
                }
            }
            task.cancelAndJoin()
            withTimeout(5_000) {
                while (requests(temp).none { it.string("method") == "session/close" }) {
                    delay(10)
                }
            }
            assertTrue(requests(temp).none { it.string("method") == "session/prompt" })
        }
    }

    @Test
    fun `duplicate new ID cannot close another running conversation`(): Unit = runBlocking {
        runner().use { runner ->
            val handle = AgentRunHandle()
            val active = async { runner.runControlled(handle, "wait", null, temp, mode) {} }
            val id = withTimeout(5_000) { handle.threadId.await() }
            waitFile("waiting-$id")
            Files.createFile(temp.resolve("duplicate-new"))
            assertEquals(
                AgentResult.Kind.PROTOCOL,
                assertIs<AgentResult.Failure>(
                        runner.run("other", workspace = temp, sandboxMode = mode)
                    )
                    .kind,
            )
            assertTrue(active.isActive)
            assertTrue(requests(temp).none { it.string("method") == "session/close" })
            handle.requestStop()
            assertEquals(
                AgentResult.Kind.STOPPED,
                assertIs<AgentResult.Failure>(withTimeout(5_000) { active.await() }).kind,
            )
        }
    }
}
