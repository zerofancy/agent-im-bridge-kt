package top.ntutn.agent.bridge.backend

import kotlin.test.*
import top.ntutn.agent.bridge.json

class DeepSeekRpcErrorsTest {
    private fun failure(detail: String, method: String = "session/prompt", code: Int = -32603) =
        deepSeekRpcFailure(json("code" to code, "message" to detail), method, 42)

    @Test
    fun `known upstream turn failures classify and retain diagnostic detail`() {
        for ((message, category) in
            listOf(
                "Invalid OAuth token for this user request" to DeepSeekRpcFailure.Category.AUTH,
                "OAuth token request denied" to DeepSeekRpcFailure.Category.AUTH,
                "authentication_unavailable" to DeepSeekRpcFailure.Category.AUTH,
                "DeepSeek Messages request failed (401)" to DeepSeekRpcFailure.Category.AUTH,
                "HTTP 429" to DeepSeekRpcFailure.Category.RATE_LIMIT,
                "rate_limit_error" to DeepSeekRpcFailure.Category.RATE_LIMIT,
                "Insufficient Balance" to DeepSeekRpcFailure.Category.QUOTA,
                "HTTP 402" to DeepSeekRpcFailure.Category.QUOTA,
                "DeepSeek Messages transport failed" to DeepSeekRpcFailure.Category.NETWORK,
                "ECONNRESET" to DeepSeekRpcFailure.Category.NETWORK,
                "DeepSeek Messages request failed (503)" to DeepSeekRpcFailure.Category.SERVER,
                "Provider finish_reason: content_filter" to DeepSeekRpcFailure.Category.PROVIDER,
                "context_length_exceeded" to DeepSeekRpcFailure.Category.PROVIDER,
            )) {
            val error = failure("Internal error: turn failed: $message")
            assertEquals(category, error.category, message)
            assertEquals(DeepSeekRpcFailure.Reason.EXTERNAL, error.reason)
            assertTrue(error.admittedTurnEnded)
            assertEquals("session/prompt", error.method)
            assertEquals(42, error.rpcId)
            assertTrue(error.detail.contains(message))
            assertTrue(error.toString().contains(message))
        }
    }

    @Test
    fun `internal output policy settlement and unknown failures remain unknown`() {
        for (message in
            listOf(
                "Internal error: unknown SECRET",
                "Internal error: turn failed: unexpected invariant SECRET",
                "Internal error: turn failed: TypeError while refreshing invalid OAuth token SECRET",
                "Internal error: turn failed: BRIDGE_DEEPSEEK_SESSION_POLICY_MISMATCH invalid OAuth token SECRET",
                "Internal error: turn failed: sandbox policy denied OAuth token SECRET",
                "Internal error: turn failed: policy resolver denied OAuth token SECRET",
                "Internal error: prompt was not queued: invalid OAuth token SECRET",
                "Internal error: assistant output delivery failed: HTTP 401 SECRET",
                "Internal error: prompt settlement failed: HTTP 429 SECRET",
            )) {
            assertEquals(DeepSeekRpcFailure.Reason.UNKNOWN, failure(message).reason, message)
        }
        assertEquals(
            DeepSeekRpcFailure.Reason.UNKNOWN,
            failure("Internal error: turn failed: Invalid OAuth token SECRET", "session/resume")
                .reason,
        )
        val close =
            failure(
                "Internal error: session close failed: Invalid OAuth token SECRET",
                "session/close",
            )
        assertEquals(DeepSeekRpcFailure.Reason.UNKNOWN, close.reason)
        assertEquals(DeepSeekRpcFailure.Envelope.CLOSE_FAILED, close.envelope)
        assertFalse(close.admittedTurnEnded)
        assertEquals(
            DeepSeekRpcFailure.Reason.UNKNOWN,
            failure("custom server error", code = -32001).reason,
        )
    }

    @Test
    fun `missing-session hints cannot be injected through arbitrary prompt errors`() {
        val missing = "Invalid params: session is not resumable: missing-id"
        assertEquals(
            DeepSeekRpcFailure.Reason.MISSING,
            failure(missing, "session/resume", -32602).reason,
        )
        assertEquals(DeepSeekRpcFailure.Reason.UNKNOWN, failure(missing).reason)
        assertEquals(DeepSeekRpcFailure.Reason.INVALID, failure(missing, code = -32602).reason)
        assertTrue(failure(missing, "session/resume", -32602).detail.contains("missing-id"))
    }
}
