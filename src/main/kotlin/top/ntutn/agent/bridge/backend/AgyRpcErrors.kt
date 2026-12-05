package top.ntutn.agent.bridge.backend

import com.google.gson.JsonObject
import java.io.IOException
import top.ntutn.agent.bridge.bounded
import top.ntutn.agent.bridge.string

internal class AgyRpcFailure(
    val code: Int?,
    val reason: Reason,
    val method: String,
    val rpcId: Long,
    val detail: String = "",
) :
    IOException(
        "AGY ACP rejected method=$method rpcId=$rpcId code=$code reason=$reason" +
            if (detail.isNotBlank()) {
                " detail=$detail"
            } else {
                ""
            }
    ) {
    enum class Reason {
        MISSING,
        INVALID,
        EXTERNAL,
        UNCERTAIN,
        UNKNOWN,
    }

    val uncertain: Boolean
        get() = reason == Reason.UNCERTAIN

    val rejectedBeforeTurn: Boolean
        get() = reason in setOf(Reason.MISSING, Reason.INVALID)
}

internal fun agyRpcFailure(error: JsonObject, method: String, rpcId: Long): AgyRpcFailure {
    val code = error["code"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
    val message = error.string("message").orEmpty().lowercase()
    val data = error.objectValue("data")
    val reason =
        when {
            data?.string("reason") in setOf("stop_unconfirmed", "cancel_unconfirmed") -> {
                AgyRpcFailure.Reason.UNCERTAIN
            }
            code == -32002 &&
                method in
                    setOf("session/resume", "session/load", "session/prompt", "session/close") -> {
                AgyRpcFailure.Reason.MISSING
            }
            code == -32602 -> {
                AgyRpcFailure.Reason.INVALID
            }
            method == "session/resume" &&
                code == -32603 &&
                message.startsWith("failed to read session ") -> {
                // Old CLI versions suggest load/retry. Do neither: this is a rejected resume.
                AgyRpcFailure.Reason.INVALID
            }
            method in
                setOf(
                    "session/new",
                    "session/resume",
                    "session/prompt",
                    "session/set_config_option",
                ) && code in setOf(-32000, -32603) && agyExternalFailure(message, data) -> {
                AgyRpcFailure.Reason.EXTERNAL
            }
            else -> {
                AgyRpcFailure.Reason.UNKNOWN
            }
        }
    val rawDetail =
        listOfNotNull(
                error.string("message")?.takeIf { it.isNotBlank() },
                data?.toString()?.takeIf { it.isNotBlank() },
            )
            .joinToString(" | ")
            .let { bounded(it, 1000) }
    return AgyRpcFailure(code, reason, method, rpcId, rawDetail)
}

private fun agyExternalFailure(message: String, data: JsonObject?): Boolean {
    val status =
        data?.get("status")?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
            ?: data?.get("statusCode")?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
    if (status in setOf(401, 402, 403, 408, 413, 429) || status != null && status in 500..599) {
        return true
    }
    return listOf(
            "authentication required",
            "unauthenticated",
            "invalid api key",
            "quota exceeded",
            "resource exhausted",
            "resource_exhausted",
            "resourceexhausted",
            "rate limit",
            "too many requests",
            "overloaded",
            "overload",
            "context length",
            "context_length",
            "maximum context",
            "network error",
            "network timeout",
            "request timed out",
            "socket timeout",
            "connection refused",
            "econnreset",
            "etimedout",
            "deadline exceeded",
            "deadline_exceeded",
            "deadlineexceeded",
            "code=unavailable",
            "service unavailable",
            "bad gateway",
            "gateway timeout",
        )
        .any { message.contains(it) } ||
        Regex("\\b(?:http(?: status)?|status(?: code)?)[: =]+5[0-9]{2}\\b").containsMatchIn(message)
}
