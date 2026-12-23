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

    @Test
    fun `model overload is reported as busy with preserved work instead of login advice`(): Unit =
        runBlocking {
            val replies = mutableListOf<String>()
            val delivery = ReplyDelivery(null, "Traex", { _, text -> replies += text }, null)
            delivery.deliver(
                ReplyRoute("chat", "message"),
                AgentRunHandle(),
                AgentResult.Failure(
                    AgentResult.Kind.EXECUTION,
                    diagnostic = "model_overloaded",
                    detail = "The model is experiencing high traffic, please try again later (3004)",
                    partialAnswer = "prod 配置已改为 Doubao，并完成重启。",
                ),
                null,
            )
            val reply = replies.single()
            assertTrue(reply.contains("模型当前繁忙"))
            assertTrue(reply.contains("本轮未完成"))
            assertTrue(reply.contains("prod 配置已改为 Doubao"))
            assertFalse(reply.contains("3004"))
            assertFalse(reply.contains("high traffic"))
            assertFalse(reply.contains("请检查本机登录"))
        }

    @Test
    fun `execution failure without partial output keeps the diagnostic advice`(): Unit = runBlocking {
        val replies = mutableListOf<String>()
        val delivery = ReplyDelivery(null, "Traex", { _, text -> replies += text }, null)
        delivery.deliver(
            ReplyRoute("chat", "message"),
            AgentRunHandle(),
            AgentResult.Failure(AgentResult.Kind.EXECUTION, diagnostic = "turn_failed"),
            null,
        )
        val reply = replies.single()
        assertTrue(reply.contains("执行失败"))
        assertTrue(reply.contains("请检查本机登录"))
        assertFalse(reply.contains("本轮已完成的部分输出"))
    }
}
