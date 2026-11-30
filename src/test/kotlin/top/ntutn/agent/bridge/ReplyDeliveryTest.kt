package top.ntutn.agent.bridge

import kotlin.test.*
import kotlinx.coroutines.runBlocking

class ReplyDeliveryTest {
    @Test
    fun `legacy ACP failure gives recovery command without exposing arbitrary diagnostics`(): Unit =
        runBlocking {
            val replies = mutableListOf<String>()
            val delivery = ReplyDelivery(null, "Doubao", { _, text -> replies += text }, null)
            for (diagnostic in listOf("legacy_session_unmapped", "SECRET external payload")) {
                delivery.deliver(
                    ReplyRoute("chat", "message"),
                    AgentRunHandle(),
                    AgentResult.Failure(AgentResult.Kind.PROTOCOL, diagnostic = diagnostic),
                    null,
                )
            }
            assertTrue(replies.first().contains("/new"))
            assertTrue(replies.first().contains("旧绑定和历史已保留"))
            assertFalse(replies.last().contains("SECRET"))
            assertFalse(replies.last().contains("/new"))
        }
}
