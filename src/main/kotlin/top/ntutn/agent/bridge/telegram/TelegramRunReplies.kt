package top.ntutn.agent.bridge.telegram

import kotlinx.coroutines.CoroutineScope
import top.ntutn.agent.bridge.*

/** Reuses Telegram's draft/edit, throttling, stop button and uncertain-delivery handling. */
internal class TelegramRunReplies(private val cards: CardReplies) :
    CardReplies by cards, RunReplyProvider {
    override fun diagnostics() = mapOf("telegramProgressMode" to "events")

    override fun presentation(
        scope: CoroutineScope,
        route: ReplyRoute,
        requestId: String,
        beforeReply: suspend () -> Unit,
    ): ReplyPresentation =
        TelegramRunPresentation(
            StreamingReply(scope, cards, route, beforeReply, requestId = requestId)
        )
}

internal class TelegramRunPresentation(private val reply: ReplyPresentation) :
    ReplyPresentation by reply {
    override val imageAnswerInResultCard = true
    private val process = TelegramRunProcess()
    private var answer = ""
    private var backendDone = false

    override fun event(value: AgentRunEvent) {
        process.accept(value)
        reply.progress(AgentProgress(process.render(), answer))
    }

    override fun progress(value: AgentProgress) {
        answer = value.answer
        reply.progress(
            if (backendDone) {
                value
            } else {
                AgentProgress(process.render(), answer)
            }
        )
    }

    override fun backendFinished(result: AgentResult) {
        backendDone = true
        process.finish()
        reply.progress(AgentProgress(process.render(), answer))
        reply.backendFinished(result)
    }
}

/** Owned by the turn reader, like AgentProgressReducer. No I/O or background jobs. */
internal class TelegramRunProcess(private val clockNanos: () -> Long = System::nanoTime) {
    private data class Entry(val text: String, val pending: Boolean = false)

    private val entries = linkedMapOf<String, Entry>()
    private val texts = linkedMapOf<String, String>()
    private val toolStartedAt = mutableMapOf<String, Long>()
    private var statusLine = ""
    private var thoughtKey = ""
    private var thoughtText = ""
    private var finished = false

    fun accept(event: AgentRunEvent) {
        val key = event.itemId
        when (event.kind) {
            AgentRunEvent.Kind.START -> {
                entries.clear()
                texts.clear()
                toolStartedAt.clear()
                statusLine = ""
                thoughtKey = ""
                thoughtText = ""
                finished = false
            }
            AgentRunEvent.Kind.TEXT -> {
                if (event.thought) {
                    if (thoughtKey != key) {
                        thoughtKey = key
                        thoughtText = ""
                    }
                    thoughtText = (thoughtText + event.text).takeLast(1600)
                } else if (key in texts || texts.size < 32) {
                    texts[key] = bounded(texts[key].orEmpty() + event.text, 6000)
                }
            }
            AgentRunEvent.Kind.TEXT_END -> {
                if (!event.thought) {
                    texts.remove(key)?.let { entries["text/$key"] = Entry(publicProgressText(it)) }
                }
            }
            AgentRunEvent.Kind.TOOL_START,
            AgentRunEvent.Kind.TOOL_END -> {
                val pending = event.kind == AgentRunEvent.Kind.TOOL_START
                val mark =
                    if (pending) {
                        toolStartedAt.putIfAbsent(key, clockNanos())
                        "◌"
                    } else if (event.failed) {
                        "✗"
                    } else {
                        "✓"
                    }
                val durationSuffix =
                    if (pending) {
                        ""
                    } else {
                        val started = toolStartedAt.remove(key)
                        if (started != null) {
                            formatToolDuration((clockNanos() - started) / 1_000_000L)
                        } else {
                            ""
                        }
                    }
                val label =
                    publicProgressText(event.text.ifBlank { publicToolName(event.toolName) })
                val decorated =
                    if (durationSuffix.isBlank()) {
                        "$mark $label"
                    } else {
                        val firstLine = label.substringBefore('\n')
                        val rest = label.substringAfter('\n', "")
                        if (rest.isEmpty()) {
                            "$mark $firstLine$durationSuffix"
                        } else {
                            "$mark $firstLine$durationSuffix\n$rest"
                        }
                    }
                entries["tool/$key"] = Entry(decorated, pending)
            }
            AgentRunEvent.Kind.STATUS -> {
                statusLine = publicProgressText(event.text, 240)
            }
            else -> {}
        }
        while (entries.size > 12) {
            entries.remove(entries.keys.first())
        }
    }

    fun finish() {
        finished = true
        entries.replaceAll { _, entry ->
            if (entry.pending) {
                Entry("? ${entry.text.removePrefix("◌ ")}（结果未确认）")
            } else {
                entry
            }
        }
        texts.clear()
        toolStartedAt.clear()
    }

    fun render(): String {
        val header =
            if (!finished && statusLine.isNotBlank()) {
                statusLine
            } else {
                ""
            }
        val thoughtBlock =
            if (!finished && thoughtText.isNotBlank()) {
                val excerpt = formatThoughtExcerpt(thoughtText)
                if (excerpt.isNotBlank()) {
                    "💭 思考：$excerpt"
                } else {
                    ""
                }
            } else {
                ""
            }
        val fixedBudget =
            (if (header.isNotBlank()) {
                header.length + 2
            } else {
                0
            }) +
                if (thoughtBlock.isNotBlank()) {
                    thoughtBlock.length + 2
                } else {
                    0
                }
        val bodyLimit = (1800 - fixedBudget).coerceAtLeast(200)
        val lines = entries.values.map { it.text }.filter { it.isNotBlank() }.toMutableList()
        while (lines.size > 1 && lines.sumOf { it.length + 2 } > bodyLimit) {
            lines.removeAt(0)
        }
        val sections = mutableListOf<String>()
        if (header.isNotBlank()) {
            sections += header
        }
        sections += lines
        if (thoughtBlock.isNotBlank()) {
            sections += thoughtBlock
        }
        return bounded(sections.joinToString("\n\n"), 1800).ifBlank { "正在处理…" }
    }

    private fun formatToolDuration(elapsedMs: Long): String {
        val safe = elapsedMs.coerceAtLeast(0L)
        if (safe < 100L) {
            return ""
        }
        return if (safe < 10_000L) {
            val tenths = safe / 100L
            " (${tenths / 10}.${tenths % 10}s)"
        } else {
            " (${formatElapsedSeconds(safe / 1000L)})"
        }
    }

    private fun formatThoughtExcerpt(raw: String): String {
        val cleaned =
            raw.trim()
                .lines()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .takeLast(4)
                .joinToString(" ")
        if (cleaned.isBlank()) {
            return ""
        }
        val tail =
            if (cleaned.length > 280) {
                "…" + cleaned.takeLast(280)
            } else {
                cleaned
            }
        return publicProgressText(tail, 300)
    }
}
