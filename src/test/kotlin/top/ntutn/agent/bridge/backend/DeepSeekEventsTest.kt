package top.ntutn.agent.bridge.backend

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import top.ntutn.agent.bridge.*

class DeepSeekEventsTest {
    private fun chunk(id: String, type: String, value: String) =
        json(
            "sessionUpdate" to "agent_message_chunk",
            "messageId" to id,
            "content" to json("type" to type, "text" to value, "data" to value),
        )

    @Test
    fun `an unsupported final image cannot reuse earlier process text as the answer`() {
        val events = DeepSeekEvents("session", AgentRunHandle())
        events.accept(chunk("process", "text", "working"))
        events.accept(chunk("final-image", "image", "binary-not-for-chat"))
        assertTrue(events.accepted)
        assertEquals(
            AgentResult.Kind.EMPTY,
            assertIs<AgentResult.Failure>(events.result("end_turn")).kind,
        )
    }

    @Test
    fun `image alongside final text reports unsupported delivery without forwarding data`() {
        val updates = mutableListOf<AgentProgress>()
        val handle = AgentRunHandle().apply { onProgress = { updates += it } }
        val events = DeepSeekEvents("session", handle)
        events.accept(chunk("final", "image", "binary-not-for-chat"))
        events.accept(chunk("final", "text", "public answer"))
        val result = assertIs<AgentResult.Success>(events.result("end_turn"))
        assertEquals("public answer", result.text)
        assertEquals(listOf(ImageIssue.UNSUPPORTED), result.deliveryIssues)
        assertTrue(result.images.isEmpty())
        assertFalse(updates.toString().contains("binary-not-for-chat"))
    }

    @Test
    fun `image-only committed output proves acceptance while cancellation remains stopped`() {
        val events = DeepSeekEvents("session", AgentRunHandle())
        assertTrue(events.accept(chunk("image", "image", "binary")))
        assertTrue(events.accepted)
        assertEquals(
            AgentResult.Kind.STOPPED,
            assertIs<AgentResult.Failure>(events.result("cancelled")).kind,
        )
    }

    @Test
    fun `thoughts usage and tool updates emit detailed progress without entering final answer`() {
        val runEvents = mutableListOf<AgentRunEvent>()
        val handle = AgentRunHandle().apply { onRunEvent = { runEvents += it } }
        val events = DeepSeekEvents("session", handle)
        assertTrue(
            events.accept(
                json(
                    "sessionUpdate" to "agent_thought_chunk",
                    "messageId" to "m1",
                    "content" to json("type" to "text", "text" to "Inspecting build configuration"),
                )
            )
        )
        assertTrue(
            events.accept(
                json("sessionUpdate" to "usage_update", "used" to 99000, "size" to 1048576)
            )
        )
        assertTrue(
            events.accept(
                json(
                    "sessionUpdate" to "tool_call",
                    "toolCallId" to "call-1",
                    "title" to "read",
                    "status" to "in_progress",
                    "rawInput" to json("file_path" to "src/Main.kt", "limit" to 50),
                )
            )
        )
        assertTrue(
            events.accept(
                json(
                    "sessionUpdate" to "tool_call_update",
                    "toolCallId" to "call-1",
                    "status" to "completed",
                )
            )
        )
        assertTrue(events.accept(chunk("m2", "text", "final answer")))
        val result = assertIs<AgentResult.Success>(events.result("end_turn"))
        assertEquals("final answer", result.text)
        assertFalse(result.text.contains("Inspecting build configuration"))
        assertTrue(runEvents.any { it.kind == AgentRunEvent.Kind.START })
        assertTrue(
            runEvents.any {
                it.kind == AgentRunEvent.Kind.TEXT &&
                    it.thought &&
                    it.text.contains("Inspecting build configuration")
            }
        )
        assertTrue(
            runEvents.any {
                it.kind == AgentRunEvent.Kind.STATUS && it.text.contains("上下文 99k / 1048k（9%）")
            }
        )
        val toolEnd = runEvents.last { it.kind == AgentRunEvent.Kind.TOOL_END }
        assertTrue(toolEnd.text.contains("read src/Main.kt (limit=50)"))
    }

    @Test
    fun `pre-tool message is emitted as commentary while final answer is not`() {
        val runEvents = mutableListOf<AgentRunEvent>()
        val handle = AgentRunHandle().apply { onRunEvent = { runEvents += it } }
        val events = DeepSeekEvents("session", handle)
        events.accept(chunk("m1", "text", "我先读取配置文件确认当前模式。"))
        events.accept(
            json(
                "sessionUpdate" to "tool_call",
                "toolCallId" to "call-1",
                "title" to "read",
                "status" to "in_progress",
            )
        )
        events.accept(
            json(
                "sessionUpdate" to "tool_call_update",
                "toolCallId" to "call-1",
                "status" to "completed",
            )
        )
        events.accept(chunk("m2", "text", "最终回复内容"))
        assertEquals("最终回复内容", assertIs<AgentResult.Success>(events.result("end_turn")).text)
        val commentaryEnds = runEvents.filter { it.kind == AgentRunEvent.Kind.TEXT_END && it.commentary }
        assertEquals(listOf("我先读取配置文件确认当前模式。"), commentaryEnds.map { it.text })
        assertTrue(runEvents.none { it.kind == AgentRunEvent.Kind.TEXT_END && it.commentary && it.itemId == "m2" })
    }
}
