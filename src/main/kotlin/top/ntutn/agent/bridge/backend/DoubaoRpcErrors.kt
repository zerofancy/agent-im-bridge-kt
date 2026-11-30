package top.ntutn.agent.bridge.backend

import com.google.gson.JsonObject
import java.io.IOException
import top.ntutn.agent.bridge.string

/** External error bodies are classified at the boundary and never retained. */
internal class DoubaoRpcFailure(
    val code: Int?,
    val method: String,
    val rpcId: Long,
    val uncertain: Boolean,
) : IOException("Doubao ACP rejected method=$method rpcId=$rpcId code=$code uncertain=$uncertain")

internal fun doubaoRpcFailure(error: JsonObject, method: String, id: Long): DoubaoRpcFailure {
    val code = error["code"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
    val uncertain =
        error.objectValue("data")?.string("reason") == "stop_unconfirmed" ||
            code !in setOf(-32000, -32002, -32601, -32602, -32901, -32800)
    return DoubaoRpcFailure(code, method, id, uncertain)
}

/** An owned legacy ID is absent from the public ACP migration listing. */
internal class DoubaoLegacySessionUnavailable : IOException("legacy_session_unmapped")
