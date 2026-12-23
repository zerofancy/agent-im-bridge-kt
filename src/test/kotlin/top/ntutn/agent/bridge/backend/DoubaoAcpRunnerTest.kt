package top.ntutn.agent.bridge.backend

import com.google.gson.JsonParser
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.future.await
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*
import top.ntutn.agent.bridge.storage.SessionKey
import top.ntutn.agent.bridge.storage.SessionStore

class DoubaoAcpRunnerTest {
    @TempDir lateinit var temp: Path
    private val mode = SandboxMode.FULL_ACCESS

    private fun runner(limit: Int = 64): DoubaoAcpRunner {
        val executable = temp.resolve("doubao.py")
        Files.writeString(executable, javaClass.getResource("/fake-doubao-acp.py")!!.readText())
        executable.toFile().setExecutable(true)
        val (binary, arguments) = testScriptCommand(executable)
        return DoubaoAcpRunner(
            BackendSpec(
                BackendId.DOUBAO,
                binary,
                temp.resolve("runtime"),
                binaryArguments = arguments,
            ),
            mode,
            limit,
        )
    }

    private fun calls() =
        Files.readAllLines(temp.resolve("acp-requests")).map {
            JsonParser.parseString(it).asJsonObject
        }

    private suspend fun waitFile(name: String) =
        withTimeout(5_000) {
            while (!Files.exists(temp.resolve(name))) {
                delay(10)
            }
        }

    @Test
    fun `unlisted legacy session reports missing before submitting a prompt`(): Unit = runBlocking {
        val id = "38452710607246850"
        val registry = DoubaoSessionRegistry(temp.resolve("runtime/session-registry"))
        registry.record(id, temp, "legacy")
        runner().use { runner ->
            val result = assertIs<AgentResult.Failure>(runner.run("request", id, temp, mode))
            assertEquals(AgentResult.Kind.SESSION_MISSING, result.kind)
            assertEquals(id, result.sessionId)
            assertTrue(
                calls().none { it.string("method") in setOf("session/new", "session/prompt") }
            )
            assertEquals(id, runner.inspectSession(id).id)
            assertFailsWith<SessionControlException> { runner.prepareResume(id, temp, mode) }
        }
    }

    @Test
    fun `topic message replaces an unregistered binding and delivers the prompt once`(): Unit =
        runBlocking {
            val route = ReplyRoute("group", "message", topicId = "topic")
            val key =
                SessionKey(
                    "app",
                    route.chatId,
                    temp.toRealPath().toString(),
                    temp.resolve("runtime").toString(),
                    "doubao",
                    route.topicId,
                )
            val storePath = temp.resolve("sessions.json")
            val store = SessionStore(storePath)
            val missing = "12345678901234567"
            store.set(key, missing)
            val replies = CopyOnWriteArrayList<String>()
            ChatService(
                    runner(),
                    store,
                    { chat, topic -> key.copy(chatId = chat, topicId = topic) },
                    sandboxMode = mode,
                    sender =
                        ReplySender { _, message ->
                            replies += message
                            CompletableFuture.completedFuture(Unit)
                        },
                )
                .use { service ->
                    withTimeout(10_000) { service.accept(route, "retry-marker").await() }
                }
            val fresh = assertNotNull(SessionStore(storePath).get(key))
            assertNotEquals(missing, fresh)
            assertTrue(replies.any { it.contains("旧上下文") })
            assertTrue(replies.any { it.contains("retry-marker") })
            assertEquals(1, calls().count { it.string("method") == "session/new" })
            val prompt = calls().single { it.string("method") == "session/prompt" }
            assertEquals(fresh, prompt.getAsJsonObject("params").string("sessionId"))
            assertTrue(prompt.toString().contains("retry-marker"))
        }

    @Test
    fun `stop retries until delayed native admission confirms terminal`(): Unit = runBlocking {
        runner().use { runner ->
            val handle = AgentRunHandle()
            val task = async { runner.runControlled(handle, "delayed-hold", null, temp, mode) {} }
            val id = withTimeout(5_000) { handle.threadId.await() }
            waitFile("admitting-$id")
            handle.requestStop()
            assertEquals(
                AgentResult.Kind.STOPPED,
                assertIs<AgentResult.Failure>(withTimeout(5_000) { task.await() }).kind,
            )
            assertTrue(calls().count { it.string("method") == "session/cancel" } >= 2)
        }
    }

    @Test
    fun `cancelled load retains ownership until late result and caches loaded session`(): Unit =
        runBlocking {
            val id =
                runner().use { runner ->
                    assertIs<AgentResult.Success>(runner.run("first", null, temp, mode)).sessionId!!
                }
            Files.writeString(temp.resolve("delay-load"), "yes")
            runner().use { runner ->
                val task = async { runner.prepareResume(id, temp, mode) }
                waitFile("loading")
                task.cancel()
                delay(100)
                assertFalse(task.isCompleted)
                assertFailsWith<SessionControlException> { runner.prepareResume(id, temp, mode) }
                Files.writeString(temp.resolve("finish-load"), "yes")
                withTimeout(5_000) { task.join() }
                runner.prepareResume(id, temp, mode)
                assertEquals(1, calls().count { it.string("method") == "session/load" })
                assertIs<AgentResult.Success>(runner.run("after", id, temp, mode))
            }
        }

    @Test
    fun `missing registered native session is a recoverable control failure`(): Unit = runBlocking {
        val id = "11111111-2222-4333-8444-555555555555"
        DoubaoSessionRegistry(temp.resolve("runtime/session-registry")).record(id, temp, "test")
        runner().use { runner ->
            assertFailsWith<SessionControlException> { runner.prepareResume(id, temp, mode) }
            assertIs<AgentResult.Success>(runner.run("after", null, temp, mode))
        }
    }

    @Test
    fun `failed submitted callback interrupts but holds session until terminal`(): Unit =
        runBlocking {
            runner().use { runner ->
                val handle = AgentRunHandle().apply { onSubmitted = { throw IOException() } }
                val task = async {
                    runner.runControlled(handle, "ignore-stop", null, temp, mode) {}
                }
                val id = withTimeout(5_000) { handle.threadId.await() }
                waitFile("cancel-$id")
                delay(100)
                assertFalse(task.isCompleted)
                Files.writeString(temp.resolve("finish-$id"), "yes")
                assertEquals(
                    AgentResult.Kind.STORAGE,
                    assertIs<AgentResult.Failure>(withTimeout(5_000) { task.await() }).kind,
                )
            }
        }

    @Test
    fun `shares connection persists before prompt and separates thoughts from final answer`():
        Unit = runBlocking {
        runner().use { runner ->
            runner.checkAvailable()
            val events = CopyOnWriteArrayList<AgentRunEvent>()
            val handle = AgentRunHandle().apply { onRunEvent = { events += it } }
            var saved: String? = null
            val first =
                runner.runControlled(handle, "first", null, temp, mode) {
                    saved = it
                    assertTrue(calls().none { it.string("method") == "session/prompt" })
                }
            assertEquals("final first", assertIs<AgentResult.Success>(first).text)
            assertTrue(events.any { it.thought && it.text.contains("internal thought") })
            assertTrue(events.any { !it.thought && it.text.contains("final first") })
            assertEquals("Probe Model", handle.runMeta?.model)
            assertEquals("medium", handle.runMeta?.effort)
            assertEquals(
                "final second",
                assertIs<AgentResult.Success>(runner.run("second", saved, temp, mode)).text,
            )
            assertEquals(1, calls().count { it.string("method") == "initialize" })
            assertEquals(1, calls().count { it.string("method") == "session/new" })
            assertTrue(
                calls().none { it.string("method") in setOf("session/load", "session/close") }
            )
            assertTrue(runner.healthy())
        }
        Files.readAllLines(temp.resolve("acp-pids")).forEach {
            assertFalse(ProcessHandle.of(it.toLong()).map { it.isAlive }.orElse(false))
        }
    }

    @Test
    fun `idle rotation loads history without replaying thoughts or answers`(): Unit = runBlocking {
        runner(1).use { runner ->
            val first = assertIs<AgentResult.Success>(runner.run("first", null, temp, mode))
            val events = CopyOnWriteArrayList<AgentRunEvent>()
            val handle = AgentRunHandle().apply { onRunEvent = { events += it } }
            val second = runner.runControlled(handle, "second", first.sessionId, temp, mode) {}
            assertEquals("final second", assertIs<AgentResult.Success>(second).text)
            assertTrue(events.none { it.text.contains("REPLAY") })
            assertEquals(2, calls().count { it.string("method") == "initialize" })
            assertEquals(1, calls().count { it.string("method") == "session/load" })
        }
    }

    @Test
    fun `native stop is per session and waits for original terminal`(): Unit = runBlocking {
        runner().use { runner ->
            val handle = AgentRunHandle()
            val task = async { runner.runControlled(handle, "ignore-stop", null, temp, mode) {} }
            val id = withTimeout(5_000) { handle.threadId.await() }
            waitFile("started-$id")
            handle.requestStop()
            waitFile("cancel-$id")
            delay(100)
            assertFalse(task.isCompleted)
            assertEquals(
                "final other",
                assertIs<AgentResult.Success>(runner.run("other", null, temp, mode)).text,
            )
            Files.writeString(temp.resolve("finish-$id"), "yes")
            assertIs<AgentResult.Success>(withTimeout(5_000) { task.await() })
            assertEquals(1, calls().count { it.string("method") == "initialize" })
        }
    }

    @Test
    fun `stop while waiting for rotation does not submit and does not affect active task`(): Unit =
        runBlocking {
            runner(1).use { runner ->
                val active = AgentRunHandle()
                val first = async {
                    runner.runControlled(active, "ignore-stop", null, temp, mode) {}
                }
                val id = withTimeout(5_000) { active.threadId.await() }
                waitFile("started-$id")
                val pending = AgentRunHandle()
                val second = async { runner.runControlled(pending, "pending", null, temp, mode) {} }
                delay(100)
                pending.requestStop()
                assertEquals(
                    AgentResult.Kind.STOPPED,
                    assertIs<AgentResult.Failure>(withTimeout(2_000) { second.await() }).kind,
                )
                assertEquals(1, calls().count { it.string("method") == "session/prompt" })
                assertFalse(first.isCompleted)
                Files.writeString(temp.resolve("finish-$id"), "yes")
                first.await()
            }
        }

    @Test
    fun `caller cancellation awaits native cleanup and leaves shared readers available`(): Unit =
        runBlocking {
            runner().use { runner ->
                val handle = AgentRunHandle()
                val task = async { runner.runControlled(handle, "hold", null, temp, mode) {} }
                val id = withTimeout(5_000) { handle.threadId.await() }
                waitFile("started-$id")
                task.cancel()
                withTimeout(5_000) { task.join() }
                assertTrue(Files.exists(temp.resolve("cancel-$id")))
                assertEquals(
                    "final after",
                    assertIs<AgentResult.Success>(runner.run("after", id, temp, mode)).text,
                )
            }
        }

    @Test
    fun `uncertain stop keeps ownership until process cleanup`(): Unit = runBlocking {
        val runner = runner()
        try {
            val handle = AgentRunHandle()
            val task = async { runner.runControlled(handle, "uncertain", null, temp, mode) {} }
            withTimeout(5_000) { handle.turnId.await() }
            delay(100)
            assertFalse(task.isCompleted)
            withContext(Dispatchers.IO) { runner.close() }
            assertIs<AgentResult.Failure>(withTimeout(5_000) { task.await() })
        } finally {
            withContext(Dispatchers.IO) { runner.close() }
        }
    }

    @Test
    fun `bootstrap runs exactly once and callback failure does not roll back created session`():
        Unit = runBlocking {
        runner().use { runner ->
            assertTrue(runner.sessionBootstrapExecutesTurn)
            assertNull(runner.sessionControlTimeoutMs)
            val events = CopyOnWriteArrayList<AgentRunEvent>()
            val descriptor =
                runner.createSessionWithEvents(
                    temp,
                    mode,
                    "init",
                    null,
                    null,
                    { throw IOException() },
                ) {
                    events += it
                }
            assertTrue(events.any { it.kind == AgentRunEvent.Kind.START })
            assertTrue(events.any { it.thought })
            assertTrue(events.any { it.kind == AgentRunEvent.Kind.DONE })
            assertEquals(temp.toRealPath(), descriptor.workspace)
            assertEquals(1, calls().count { it.string("method") == "session/prompt" })
            runner.prepareResume(descriptor.id, temp, mode)
            assertTrue(calls().none { it.string("method") == "session/load" })
            assertFailsWith<SessionControlException> {
                runner.prepareResume(
                    descriptor.id,
                    Files.createDirectory(temp.resolve("different")),
                    mode,
                )
            }
        }
    }

    @Test
    fun `tool only response cannot become final answer and permission uses offered option id`():
        Unit = runBlocking {
        runner().use { runner ->
            assertEquals(
                AgentResult.Kind.EMPTY,
                assertIs<AgentResult.Failure>(runner.run("tool-only", null, temp, mode)).kind,
            )
            assertIs<AgentResult.Success>(runner.run("permission", null, temp, mode))
            assertTrue(
                calls().any {
                    it.objectValue("result")?.objectValue("outcome")?.string("optionId") == "YES"
                }
            )
        }
    }

    @Test
    fun `legacy numeric id is resolved only through matching directory list`(): Unit = runBlocking {
        Files.writeString(
            temp.resolve("acp-sessions.json"),
            """{"conversation-12345678":{"cwd":"${temp.toRealPath()}"}}""",
        )
        DoubaoSessionRegistry(temp.resolve("runtime/session-registry"))
            .record("12345678", temp, "legacy")
        runner().use { runner ->
            val result = assertIs<AgentResult.Success>(runner.run("legacy", "12345678", temp, mode))
            assertEquals("12345678", result.sessionId)
            assertEquals("final legacy", result.text)
            assertTrue(
                calls().any {
                    it.string("method") == "session/load" &&
                        it.objectValue("params")?.string("sessionId") == "conversation-12345678"
                }
            )
            assertEquals(
                AgentResult.Kind.SESSION_MISSING,
                assertIs<AgentResult.Failure>(runner.run("unknown", "87654321", temp, mode)).kind,
            )
        }
    }
}
