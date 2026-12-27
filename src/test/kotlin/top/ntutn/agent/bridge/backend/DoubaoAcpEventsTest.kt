package top.ntutn.agent.bridge.backend

import kotlin.test.*
import org.junit.jupiter.api.Test
import top.ntutn.agent.bridge.*

class DoubaoAcpEventsTest {
    @Test
    fun `thought and message revisions sharing an id are distinct and bounded`() {
        val recorded = mutableListOf<AgentRunEvent>()
        val reducer =
            DoubaoAcpEvents("session", AgentRunHandle().apply { onRunEvent = { recorded += it } })
        fun chunk(kind: String, text: String) =
            reducer.accept(
                json(
                    "sessionUpdate" to kind,
                    "messageId" to "same",
                    "content" to json("type" to "text", "text" to text),
                )
            )
        chunk("agent_thought_chunk", "reason one")
        chunk("agent_message_chunk", "intermediate")
        chunk("agent_thought_chunk", "reason two")
        chunk("agent_message_chunk", "final")
        assertEquals("final", assertIs<AgentResult.Success>(reducer.result("end_turn")).text)
        val ids = recorded.filter { it.kind == AgentRunEvent.Kind.TEXT }.map { it.itemId }
        assertEquals(4, ids.distinct().size)
        assertEquals(2, recorded.count { it.kind == AgentRunEvent.Kind.TEXT && it.thought })
        val commentaryEnds =
            recorded.filter { it.kind == AgentRunEvent.Kind.TEXT_END && it.commentary }
        assertEquals(listOf("intermediate"), commentaryEnds.map { it.text })
    }

    @Test
    fun `thought only response is empty and long thoughts retain terminal capacity`() {
        val recorded = mutableListOf<AgentRunEvent>()
        val reducer =
            DoubaoAcpEvents("session", AgentRunHandle().apply { onRunEvent = { recorded += it } })
        reducer.accept(
            json(
                "sessionUpdate" to "agent_thought_chunk",
                "messageId" to "thought",
                "content" to json("type" to "text", "text" to "想".repeat(140_000)),
            )
        )
        assertEquals(
            AgentResult.Kind.EMPTY,
            assertIs<AgentResult.Failure>(reducer.result("end_turn")).kind,
        )
        assertTrue(recorded.filter { it.thought }.sumOf { it.text.length } < 132_000)
        assertTrue(recorded.any { it.text.contains("展示已截断") })
        assertTrue(recorded.any { it.kind == AgentRunEvent.Kind.TEXT_END })
    }
}
