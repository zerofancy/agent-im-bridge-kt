package top.ntutn.agent.bridge.telegram

import com.google.gson.JsonElement
import top.ntutn.agent.bridge.RunMeta
import top.ntutn.agent.bridge.bounded

/** Reserve enough room for the footer even when the final answer fills a 3000-character chunk. */
internal fun telegramMetaFooter(meta: RunMeta?, rich: Boolean = false): String {
    val line = meta?.displayLine()?.replace(Regex("[\\r\\n\\t]+"), " ")?.trim().orEmpty()
    if (line.isBlank()) {
        return ""
    }
    val limited = bounded(line, 600)
    val text =
        if (limited.length < line.length) {
            "$limited…"
        } else {
            limited
        }
    val safe =
        if (rich) {
            buildString {
                for (character in text) {
                    when (character) {
                        '&' -> {
                            append("&amp;")
                        }
                        '<' -> {
                            append("&lt;")
                        }
                        '>' -> {
                            append("&gt;")
                        }
                        else -> {
                            if (character in "\\`*_{}[]()#+-.!|~") {
                                append('\\')
                            }
                            append(character)
                        }
                    }
                }
            }
        } else {
            text
        }
    val projectUrl = "https://github.com/zerofancy/agent-im-bridge-kt"
    val project =
        if (rich) {
            "[agent-im-bridge-kt]($projectUrl)"
        } else {
            "agent-im-bridge-kt：$projectUrl"
        }
    return "\n\n—\n$safe　｜　$project"
}

internal fun formatElapsedSeconds(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0)
    val minutes = safe / 60
    val secs = safe % 60
    return when {
        minutes >= 60 -> {
            val hours = minutes / 60
            val remMinutes = minutes % 60
            "${hours}时${remMinutes}分${secs}秒"
        }
        minutes > 0 -> {
            "${minutes}分${secs}秒"
        }
        else -> {
            "${secs}秒"
        }
    }
}

internal fun telegramStreamingStatus(totalSeconds: Long, idleSeconds: Long): String =
    when {
        totalSeconds < 5 -> {
            "正在处理"
        }
        idleSeconds >= 10 -> {
            "正在处理 · 已用时 ${formatElapsedSeconds(totalSeconds)} · 当前步骤等待 ${formatElapsedSeconds(idleSeconds)}"
        }
        else -> {
            "正在处理 · 已用时 ${formatElapsedSeconds(totalSeconds)}"
        }
    }

/**
 * Read the server's structured representation, never interpret a quoted rich block as an
 * instruction.
 */
internal fun telegramRichPlainText(value: JsonElement): String {
    fun read(node: JsonElement?, depth: Int): String {
        if (node == null || node.isJsonNull || depth > 24) {
            return ""
        }
        if (node.isJsonPrimitive) {
            return node.asString
        }
        if (node.isJsonArray) {
            return node.asJsonArray.joinToString("") { read(it, depth + 1) }
        }
        val obj = node.asJsonObject
        if (obj.has("blocks")) {
            return obj.getAsJsonArray("blocks").joinToString("\n\n") { read(it, depth + 1) }
        }
        if (obj.has("cells")) {
            return obj.getAsJsonArray("cells").joinToString("\n") { row ->
                row.asJsonArray.joinToString(" | ") { read(it, depth + 1) }
            }
        }
        if (obj.has("items")) {
            return obj.getAsJsonArray("items").joinToString("\n") { read(it, depth + 1) }
        }
        val text = read(obj.get("text"), depth + 1)
        return if (obj.has("url")) {
            "$text (${obj["url"].asString})"
        } else {
            text
        }
    }
    return read(value, 0)
}
