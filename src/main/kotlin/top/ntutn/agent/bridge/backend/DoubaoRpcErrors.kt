package top.ntutn.agent.bridge.backend

import com.google.gson.JsonObject
import java.io.IOException
import top.ntutn.agent.bridge.SessionControlException
import top.ntutn.agent.bridge.bounded
import top.ntutn.agent.bridge.string

internal class DoubaoRpcFailure(
    val code: Int?,
    val method: String,
    val rpcId: Long,
    val uncertain: Boolean,
    val detail: String = "",
) :
    IOException(
        "Doubao ACP rejected method=$method rpcId=$rpcId code=$code uncertain=$uncertain" +
            if (detail.isNotBlank()) {
                " detail=$detail"
            } else {
                ""
            }
    )

internal fun doubaoRpcFailure(error: JsonObject, method: String, id: Long): DoubaoRpcFailure {
    val code = error["code"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
    val uncertain =
        error.objectValue("data")?.string("reason") == "stop_unconfirmed" ||
            code !in setOf(-32000, -32002, -32601, -32602, -32901, -32800)
    val rawDetail =
        listOfNotNull(
                error.string("message")?.takeIf { it.isNotBlank() },
                error["data"]?.takeUnless { it.isJsonNull }?.toString()?.takeIf { it.isNotBlank() },
            )
            .joinToString(" | ")
            .let { bounded(it, 1000) }
    return DoubaoRpcFailure(code, method, id, uncertain, rawDetail)
}

/** The binding cannot be restored and the prompt has not been submitted. */
internal class DoubaoSessionMissing(message: String) : SessionControlException(message)
