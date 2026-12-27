package top.ntutn.agent.bridge.backend

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import top.ntutn.agent.bridge.*

/** A reducer for one ACP prompt window; raw thoughts and tool outputs never enter the final answer. */
internal class DeepSeekEvents(private val session: String, private val handle: AgentRunHandle) {
    private data class ToolInfo(val title: String, val label: String)

    private val messages = linkedMapOf<String, StringBuilder>()
    private val thoughts = linkedMapOf<String, StringBuilder>()
    private val unsupportedImages = mutableSetOf<String>()
    private val tools = linkedMapOf<String, ToolInfo>()
    private val seenTools = mutableSetOf<String>()
    private val pendingTools = mutableSetOf<String>()
    private val stepMessages = mutableSetOf<String>()
    private val tracker = RunEventTracker(handle.onRunEvent)
    private var currentMessage: String? = null
    private var currentThought: String? = null
    private var finalAfterTool = false
    private var invalid = false
    private var totalText = 0
    private var totalThought = 0
    private var lastUsedTokens: Long? = null
    private var lastContextSize: Long? = null
    var accepted = false
        private set

    fun accept(update: JsonObject): Boolean {
        when (update.string("sessionUpdate")) {
            "agent_message_chunk" -> {
                val id = update.string("messageId")
                if (id.isNullOrBlank() || (id in messages && currentMessage != id)) {
                    invalid = true
                    return false
                }
                val content = update.objectValue("content") ?: return false
                begin()
                recordStep(id)
                currentMessage
                    ?.takeIf { it != id }
                    ?.let { previous ->
                        val previousText = messages[previous].toString()
                        tracker.text(
                            previous,
                            previousText,
                            true,
                            session,
                            handle.requestId,
                            commentary = previousText.isNotBlank(),
                        )
                    }
                currentMessage = id
                val value = messages.getOrPut(id) { StringBuilder() }
                if (content.string("type") != "text") {
                    if (content.string("type") == "image") {
                        unsupportedImages += id
                    }
                    finalAfterTool = true
                    return true
                }
                val text = content.string("text") ?: return false
                if (id.length > 512 || totalText + text.length > MAX_TEXT || messages.size > 512) {
                    invalid = true
                    return true
                }
                totalText += text.length
                value.append(text)
                finalAfterTool = true
                tracker.text(id, value.toString(), false, session, handle.requestId)
                emitStatus("正在生成回复…")
            }
            "agent_thought_chunk" -> {
                val content = update.objectValue("content") ?: return false
                if (content.string("type") != "text") {
                    return false
                }
                val text = content.string("text") ?: return false
                if (text.isBlank()) {
                    return false
                }
                val id = update.string("messageId")?.takeIf { it.isNotBlank() } ?: "thought"
                begin()
                recordStep(id)
                if (currentThought != null && currentThought != id) {
                    val previous = currentThought!!
                    tracker.text(
                        "dsh-thought-$previous",
                        thoughts[previous].toString(),
                        true,
                        session,
                        handle.requestId,
                        true,
                    )
                }
                currentThought = id
                val remaining = MAX_THOUGHT - totalThought
                if (remaining > 0 && (id in thoughts || thoughts.size < 128)) {
                    val clipped = text.take(remaining)
                    totalThought += clipped.length
                    val value = thoughts.getOrPut(id) { StringBuilder() }
                    if (value.isNotEmpty()) {
                        value.append("\n")
                    }
                    value.append(clipped)
                    tracker.text(
                        "dsh-thought-$id",
                        value.toString(),
                        false,
                        session,
                        handle.requestId,
                        true,
                    )
                }
                emitStatus("已完成本步思考，等待下一步…")
            }
            "tool_call",
            "tool_call_update" -> {
                val id = update.string("toolCallId")
                if (id.isNullOrBlank()) {
                    invalid = true
                    return false
                }
                begin()
                finalAfterTool = false
                val isNew = id !in seenTools
                if (isNew) {
                    if (seenTools.size < 4096) {
                        seenTools += id
                    }
                    currentMessage?.let { previous ->
                        val previousText = messages[previous]?.toString().orEmpty()
                        if (previousText.isNotBlank()) {
                            tracker.text(
                                previous,
                                previousText,
                                true,
                                session,
                                handle.requestId,
                                commentary = true,
                            )
                        }
                    }
                }
                val previous = tools[id]
                val title =
                    bounded(
                        update.string("title")?.takeIf { it.isNotBlank() }
                            ?: previous?.title
                            ?: "工具",
                        160,
                    )
                val formattedInput =
                    update["rawInput"]
                        ?.takeUnless { it.isJsonNull }
                        ?.let { formatToolInput(title, it) }
                val label =
                    when {
                        formattedInput != null -> {
                            formattedInput
                        }
                        previous != null -> {
                            previous.label
                        }
                        else -> {
                            title
                        }
                    }
                val status = update.string("status")
                val done = status in setOf("completed", "failed")
                if (tools.size >= 128 && id !in tools) {
                    tools.remove(tools.keys.first())
                }
                tools[id] = ToolInfo(title, label)
                if (done) {
                    pendingTools.remove(id)
                } else {
                    pendingTools.add(id)
                }
                tracker.tool(id, label, done, status == "failed", session, handle.requestId, title)
                val phase =
                    if (pendingTools.isNotEmpty()) {
                        "正在执行工具 $title"
                    } else {
                        "工具已完成，等待模型思考下一步…"
                    }
                emitStatus(phase)
            }
            "usage_update" -> {
                val used = update["used"]?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
                val size = update["size"]?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
                if (used == null || used < 0) {
                    return false
                }
                begin()
                lastUsedTokens = used
                if (size != null && size > 0) {
                    lastContextSize = size
                }
                val phase =
                    if (pendingTools.isNotEmpty()) {
                        "正在执行工具…"
                    } else {
                        "模型思考中…"
                    }
                emitStatus(phase)
            }
            "config_option_update" -> {
                handle.runMeta = deepSeekRunMeta(update["configOptions"])
                return false
            }
            else -> {
                return false
            }
        }
        handle.onProgress(
            AgentProgress(
                tools.values
                    .toList()
                    .takeLast(6)
                    .joinToString("\n\n") { it.label }
                    .let { bounded(it, 1800) }
                    .ifBlank { "正在处理…" },
                bounded(messages[currentMessage]?.toString().orEmpty(), 6000),
            )
        )
        return true
    }

    private fun begin() {
        if (!accepted) {
            accepted = true
            handle.onRunEvent(
                AgentRunEvent(
                    AgentRunEvent.Kind.START,
                    threadId = session,
                    turnId = handle.requestId,
                )
            )
        }
    }

    private fun recordStep(id: String) {
        if (stepMessages.size < 1024) {
            stepMessages += id
        }
    }

    private fun emitStatus(phase: String) {
        val parts = mutableListOf<String>()
        if (stepMessages.isNotEmpty()) {
            parts += "第 ${stepMessages.size} 步"
        }
        parts += phase
        if (seenTools.isNotEmpty()) {
            parts += "已调用 ${seenTools.size} 次工具"
        }
        val used = lastUsedTokens
        if (used != null) {
            val size = lastContextSize
            val usage =
                if (size != null && size > 0) {
                    val percent = ((used * 100) / size).coerceIn(0, 100)
                    "上下文 ${formatTokens(used)} / ${formatTokens(size)}（$percent%）"
                } else {
                    "上下文 ${formatTokens(used)}"
                }
            parts += usage
        }
        handle.onRunEvent(
            AgentRunEvent(
                AgentRunEvent.Kind.STATUS,
                text = parts.joinToString(" · "),
                threadId = session,
                turnId = handle.requestId,
            )
        )
    }

    private fun formatToolInput(title: String, raw: com.google.gson.JsonElement): String {
        val obj = raw.objectOrNull()
        if (obj != null) {
            val summary =
                when (title.lowercase()) {
                    "read",
                    "read_file" -> {
                        val path = obj.string("file_path") ?: obj.string("path")
                        if (!path.isNullOrBlank()) {
                            val offset = obj["offset"]?.takeIf { it.isJsonPrimitive }?.asString
                            val limit = obj["limit"]?.takeIf { it.isJsonPrimitive }?.asString
                            val range =
                                when {
                                    offset != null && limit != null -> {
                                        " (offset=$offset, limit=$limit)"
                                    }
                                    offset != null -> {
                                        " (offset=$offset)"
                                    }
                                    limit != null -> {
                                        " (limit=$limit)"
                                    }
                                    else -> {
                                        ""
                                    }
                                }
                            "$title ${bounded(path, 160)}$range"
                        } else {
                            null
                        }
                    }
                    "grep",
                    "glob",
                    "find",
                    "search" -> {
                        val pattern = obj.string("pattern") ?: obj.string("query")
                        val path = obj.string("path") ?: obj.string("directory")
                        if (!pattern.isNullOrBlank()) {
                            val target =
                                if (!path.isNullOrBlank()) {
                                    " @ ${bounded(path, 100)}"
                                } else {
                                    ""
                                }
                            "$title ${bounded(pattern, 100)}$target"
                        } else {
                            null
                        }
                    }
                    "bash",
                    "shell",
                    "exec" -> {
                        val cmd = obj.string("command") ?: obj.string("cmd")
                        if (!cmd.isNullOrBlank()) {
                            "$title\n${commandBlock(bounded(cmd, 600))}"
                        } else {
                            null
                        }
                    }
                    else -> {
                        null
                    }
                }
            if (summary != null) {
                return summary
            }
        }
        val pretty = GsonBuilder().setPrettyPrinting().create().toJson(raw)
        return bounded(title, 160) + "\n" + commandBlock(bounded(pretty, 800))
    }

    private fun formatTokens(count: Long): String =
        if (count >= 1000) {
            "${count / 1000}k"
        } else {
            count.toString()
        }

    fun result(stopReason: String?): AgentResult {
        currentMessage?.let {
            tracker.text(it, messages[it].toString(), true, session, handle.requestId)
        }
        currentThought?.let {
            tracker.text("dsh-thought-$it", thoughts[it].toString(), true, session, handle.requestId, true)
        }
        if (stopReason == "cancelled") {
            return AgentResult.Failure(AgentResult.Kind.STOPPED, sessionId = session)
        }
        if (invalid) {
            return AgentResult.Failure(AgentResult.Kind.PROTOCOL, sessionId = session)
        }
        if (stopReason != "end_turn") {
            return AgentResult.Failure(AgentResult.Kind.EXECUTION, sessionId = session)
        }
        val text = messages[currentMessage]?.toString().orEmpty()
        if (!finalAfterTool || text.isBlank()) {
            return AgentResult.Failure(AgentResult.Kind.EMPTY, sessionId = session)
        }
        return AgentResult.Success(
            text,
            session,
            deliveryIssues =
                if (currentMessage in unsupportedImages) {
                    listOf(ImageIssue.UNSUPPORTED)
                } else {
                    emptyList()
                },
        )
    }

    private companion object {
        const val MAX_TEXT = 2 * 1024 * 1024
        const val MAX_THOUGHT = 128 * 1024
    }
}
