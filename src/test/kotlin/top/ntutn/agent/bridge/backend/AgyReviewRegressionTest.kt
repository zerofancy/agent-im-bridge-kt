package top.ntutn.agent.bridge.backend

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*
import top.ntutn.agent.bridge.feishu.cot.*

class AgyReviewRegressionTest {
    @TempDir lateinit var temp: Path
    private val mode = SandboxMode.FULL_ACCESS

    private fun runner(model: String = "", thought: String = ""): AgyAcpRunner {
        val script = temp.resolve("agy.py")
        Files.writeString(script, javaClass.getResource("/fake-agy-acp.py")!!.readText())
        check(script.toFile().setExecutable(true))
        val (binary, args) = testScriptCommand(script)
        return AgyAcpRunner(
            BackendSpec(BackendId.AGY, binary, temp.resolve("runtime"), binaryArguments = args),
            mode,
            model,
            thought,
        )
    }

    private fun chunk(text: String, thought: Boolean = false) =
        json(
            "sessionUpdate" to
                if (thought) {
                    "agent_thought_chunk"
                } else {
                    "agent_message_chunk"
                },
            "content" to json("type" to "text", "text" to text),
        )

    @Test
    fun `AGY events produce visible COT content after RUN_STARTED`(): Unit = runBlocking {
        val api = FakeCotApi()
        val reporter =
            CotProgressReporter(
                this,
                CotRuntime(api, CotRunStore(temp.resolve("cot"))),
                ReplyRoute("chat", "message"),
                "request",
                { fail("unexpected fallback") },
                1,
            )
        runner().use { r ->
            val handle = AgentRunHandle().apply { onRunEvent = reporter::offer }
            val result = r.runControlled(handle, "hello", null, temp, mode) {}
            reporter.finished(result)
            reporter.close()
            assertIs<AgentResult.Success>(result)
            assertEquals("RUN_STARTED", api.events.first().string("event_type"))
            assertTrue(api.events.any { it.string("event_type") == "TEXT_MESSAGE_CONTENT" })
            assertTrue(api.events.any { it.string("event_type") == "TOOL_CALL_START" })
            assertEquals(1, api.events.count { it.string("event_type") == "RUN_FINISHED" })
        }
    }

    @Test
    fun `more than 128 tools do not split segments on every partial update`() {
        val emitted = mutableListOf<AgentRunEvent>()
        val handle = AgentRunHandle().apply { onRunEvent = { emitted += it } }
        val events = AgyEvents("session", handle)
        repeat(200) { index ->
            val id = "tool-$index"
            events.accept(
                json(
                    "sessionUpdate" to "tool_call",
                    "toolCallId" to id,
                    "title" to "Terminal",
                    "status" to "in_progress",
                    "rawInput" to json("command" to "echo value"),
                )
            )
            repeat(3) {
                events.accept(
                    json(
                        "sessionUpdate" to "tool_call_update",
                        "toolCallId" to id,
                        "status" to "in_progress",
                    )
                )
            }
            events.accept(
                json(
                    "sessionUpdate" to "tool_call_update",
                    "toolCallId" to id,
                    "status" to "completed",
                )
            )
        }
        events.accept(chunk("final"))
        assertEquals("final", assertIs<AgentResult.Success>(events.result("end_turn")).text)
        assertEquals(1, emitted.count { it.kind == AgentRunEvent.Kind.START })
        assertTrue(
            emitted.last { it.kind == AgentRunEvent.Kind.TOOL_END }.text.contains("Terminal")
        )
        assertTrue(
            emitted.last { it.kind == AgentRunEvent.Kind.TOOL_END }.text.contains("echo value")
        )
    }

    @Test
    fun `text burst coalesces without loss and ignored tool output consumes no budget`(): Unit =
        runBlocking {
            val inbox = AgyUpdates(16_000)
            repeat(2000) { assertTrue(inbox.offer(chunk("a"))) }
            assertEquals("a".repeat(2000), inbox.poll()?.objectValue("content")?.string("text"))
            assertNull(inbox.poll())
            assertTrue(
                inbox.offer(
                    json(
                        "sessionUpdate" to "tool_call_update",
                        "toolCallId" to "tool",
                        "rawOutput" to "x".repeat(100_000),
                    )
                )
            )
            assertFalse(inbox.poll()!!.has("rawOutput"))
            inbox.close()
        }

    @Test
    fun `mailbox overflow affects only its session`(): Unit = runBlocking {
        val first = AgyUpdates(512)
        val second = AgyUpdates(512)
        assertFalse(first.offer(chunk("x".repeat(1000))))
        assertTrue(first.offer(chunk("more")))
        assertEquals("bridge_output_overflow", first.poll()?.string("sessionUpdate"))
        assertTrue(second.offer(chunk("OK")))
        assertEquals("OK", second.poll()?.objectValue("content")?.string("text"))
        first.close()
        second.close()
    }

    @Test
    fun `selected model gets its own default thought level and unknown terminal still closes`():
        Unit = runBlocking {
        Files.createFile(temp.resolve("carbon-low-only"))
        runner("gemini-4-carbon").use { r ->
            val handle = AgentRunHandle()
            assertIs<AgentResult.Success>(r.runControlled(handle, "hello", null, temp, mode) {})
            assertEquals("low", handle.runMeta?.effort)
            val id = handle.threadId.await()
            assertEquals(
                AgentResult.Kind.PROTOCOL,
                assertIs<AgentResult.Failure>(
                        withTimeout(5_000) { r.run("future-stop", id, temp, mode) }
                    )
                    .kind,
            )
            assertTrue(r.healthy())
            assertEquals(
                "final after",
                assertIs<AgentResult.Success>(r.run("after", id, temp, mode)).text,
            )
        }
    }

    @Test
    fun `external new resume and prompt failures leave the runtime alive`(): Unit = runBlocking {
        runner().use { r ->
            val session = r.createSession(temp, mode)
            Files.createFile(temp.resolve("resume-auth"))
            assertEquals(
                AgentResult.Kind.EXECUTION,
                assertIs<AgentResult.Failure>(r.run("hello", session.id, temp, mode)).kind,
            )
            Files.delete(temp.resolve("resume-auth"))
            assertEquals(
                AgentResult.Kind.EXECUTION,
                assertIs<AgentResult.Failure>(r.run("external", session.id, temp, mode)).kind,
            )
            Files.createFile(temp.resolve("new-external"))
            assertEquals(
                AgentResult.Kind.EXECUTION,
                assertIs<AgentResult.Failure>(r.run("hello", workspace = temp, sandboxMode = mode))
                    .kind,
            )
            Files.delete(temp.resolve("new-external"))
            assertIs<AgentResult.Success>(r.run("after", session.id, temp, mode))
            assertTrue(r.healthy())
        }
    }

    @Test
    fun `slow submission callback cannot break another session during text burst`(): Unit =
        runBlocking {
            runner().use { r ->
                val handle = AgentRunHandle().apply { onSubmitted = { delay(300) } }
                val burst = async { r.runControlled(handle, "burst", null, temp, mode) {} }
                val other = async { r.run("other", workspace = temp, sandboxMode = mode) }
                assertEquals(
                    "a".repeat(600),
                    assertIs<AgentResult.Success>(withTimeout(5_000) { burst.await() }).text,
                )
                assertEquals("final other", assertIs<AgentResult.Success>(other.await()).text)
                assertTrue(r.healthy())
            }
        }

    @Test
    fun `registry creation IO is STORAGE and corrupt or symlinked registries are rejected`(): Unit =
        runBlocking {
            Files.createFile(temp.resolve("session-registry"))
            runner().use { r ->
                assertEquals(
                    AgentResult.Kind.STORAGE,
                    assertIs<AgentResult.Failure>(
                            r.run("hello", workspace = temp, sandboxMode = mode)
                        )
                        .kind,
                )
            }
            Files.delete(temp.resolve("session-registry"))
            val directory = Files.createDirectory(temp.resolve("session-registry"))
            val path = directory.resolve("agy-sessions.json")
            Files.writeString(
                path,
                "{\"version\":1,\"sessions\":{\"11111111-1111-4111-8111-111111111111\":{}}}",
            )
            assertFailsWith<IllegalStateException> { AgySessionRegistry(directory) }
            Files.delete(path)
            if (!System.getProperty("os.name").startsWith("Windows")) {
                Files.createSymbolicLink(path, directory.resolve("missing"))
                assertFailsWith<IllegalArgumentException> { AgySessionRegistry(directory) }
            }
        }

    @Test
    fun `metadata write failure preserves answer and retries the new model before resume`(): Unit =
        runBlocking {
            val path = temp.resolve("session-registry/agy-sessions.json")
            var old: ByteArray? = null
            var id: String? = null
            runner().use { r ->
                val handle =
                    AgentRunHandle().apply {
                        onSubmitted = {
                            old = Files.readAllBytes(path)
                            Files.delete(path)
                            Files.createDirectory(path)
                        }
                    }
                assertIs<AgentResult.Success>(
                    r.runControlled(handle, "model-update", null, temp, mode) { id = it }
                )
                assertEquals(
                    AgentResult.Kind.STORAGE,
                    assertIs<AgentResult.Failure>(r.run("after", id, temp, mode)).kind,
                )
                Files.delete(path)
                Files.write(path, old!!)
                val next = AgentRunHandle()
                assertIs<AgentResult.Success>(r.runControlled(next, "after", id, temp, mode) {})
                assertEquals("gemini-4-carbon", next.runMeta?.model)
            }
        }

    @Test
    fun `external classification is bounded to known vendor failures and retains diagnostic detail`() {
        for (method in listOf("session/new", "session/resume", "session/prompt")) {
            for (message in
                listOf(
                    "authentication required",
                    "HTTP 503 overloaded",
                    "context length exceeded",
                    "network error ETIMEDOUT",
                )) {
                val error =
                    agyRpcFailure(
                        json("code" to -32603, "message" to "$message detail"),
                        method,
                        1,
                    )
                assertEquals(AgyRpcFailure.Reason.EXTERNAL, error.reason)
                assertTrue(error.detail.contains(message))
                assertTrue(error.toString().contains(message))
            }
        }
        assertEquals(
            AgyRpcFailure.Reason.UNKNOWN,
            agyRpcFailure(
                    json("code" to -32603, "message" to "unexpected internal invariant"),
                    "session/prompt",
                    1,
                )
                .reason,
        )
        assertEquals(
            AgyRpcFailure.Reason.UNCERTAIN,
            agyRpcFailure(
                    json("code" to -32603, "data" to json("reason" to "stop_unconfirmed")),
                    "session/prompt",
                    1,
                )
                .reason,
        )
    }

    @Test
    fun `thought separator is bounded at the presentation limit`() {
        val events = AgyEvents("session", AgentRunHandle())
        events.accept(chunk("x".repeat(128 * 1024 - 1), true))
        events.accept(json("sessionUpdate" to "tool_call", "toolCallId" to "tool"))
        events.accept(chunk("next thought", true))
        events.accept(chunk("answer"))
        assertEquals("answer", assertIs<AgentResult.Success>(events.result("end_turn")).text)
    }

    @Test
    fun `pre-tool AGY message emits commentary end without marking final answer`() {
        val emitted = mutableListOf<AgentRunEvent>()
        val events = AgyEvents("session", AgentRunHandle().apply { onRunEvent = { emitted += it } })
        events.accept(chunk("先跑一遍单测确认现状。"))
        events.accept(json("sessionUpdate" to "tool_call", "toolCallId" to "tool-1", "title" to "Terminal"))
        events.accept(chunk("全部修复并验证通过。"))
        assertEquals("全部修复并验证通过。", assertIs<AgentResult.Success>(events.result("end_turn")).text)
        val commentaryEnds =
            emitted.filter { it.kind == AgentRunEvent.Kind.TEXT_END && it.commentary }
        assertEquals(listOf("先跑一遍单测确认现状。"), commentaryEnds.map { it.text })
    }

    @Test
    fun `model without thought option does not inherit the previous model level`(): Unit =
        runBlocking {
            Files.createFile(temp.resolve("carbon-no-thought"))
            runner("gemini-4-carbon").use { r ->
                val handle = AgentRunHandle()
                assertIs<AgentResult.Success>(r.runControlled(handle, "hello", null, temp, mode) {})
                assertNull(handle.runMeta?.effort)
                assertTrue(
                    requests(temp).none {
                        it.objectValue("params")?.string("configId") == "thought_level"
                    }
                )
            }
        }
}
