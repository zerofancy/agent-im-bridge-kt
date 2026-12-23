package top.ntutn.agent.bridge.backend

import com.google.gson.JsonObject
import top.ntutn.agent.bridge.AgentResult
import top.ntutn.agent.bridge.string

/** 失败结果的构造器：保留会话 ID，并把原始错误与已完成内容带出 runner。 */
internal class TurnFailureBuilder(private val sessionId: String?) {
    operator fun invoke(
        kind: AgentResult.Kind,
        diagnostic: String? = null,
        detail: String? = null,
        partialAnswer: String? = null,
    ) = AgentResult.Failure(
        kind,
        sessionId = sessionId,
        diagnostic = diagnostic,
        detail = detail,
        partialAnswer = partialAnswer,
    )
}

/**
 * 从 `turn/completed` 的 turn 对象里取错误描述。
 *
 * 不同后端可能用 `error` 字符串或 `error.message` 对象承载原因；取不到时返回 null，不猜测。
 */
internal fun turnErrorMessage(turn: JsonObject): String? {
    val error = turn.get("error") ?: return null
    if (error.isJsonPrimitive) {
        return error.asString.takeIf { it.isNotBlank() }
    }
    if (!error.isJsonObject) {
        return null
    }
    val message = error.asJsonObject.string("message")
    return message?.takeIf { it.isNotBlank() } ?: error.toString().takeIf { it.isNotBlank() }
}

/** 把后端错误归类成稳定诊断码；原始文本只进日志和卡片说明，不参与分支判定以外的用途。 */
internal fun classifyTurnError(detail: String?): String? {
    if (detail == null) {
        return null
    }
    val lower = detail.lowercase()
    val overloaded =
        listOf("high traffic", "3004", "429", "too many requests", "rate limit", "overloaded")
    return if (overloaded.any { it in lower }) { "model_overloaded" } else { "turn_failed" }
}

/** 本轮产出的最终答案；没有 final_answer 时退回到最后一条非过程消息。 */
internal fun finalAnswerText(messages: Map<String, Pair<String?, String>>): String {
    val final = messages.values.filter { it.first == "final_answer" }
    val answer =
        if (final.isNotEmpty()) {
            final.joinToString("\n\n") { it.second }
        } else {
            messages.values.lastOrNull { it.first == null }?.second.orEmpty()
        }
    return answer.trim()
}

/** 失败前已经产出的最后一条正文，用于告诉用户哪些内容已经完成。 */
internal fun lastAgentText(messages: Map<String, Pair<String?, String>>): String? =
    messages.values.lastOrNull { it.second.isNotBlank() }?.second
