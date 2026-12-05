package top.ntutn.agent.bridge

internal fun publicProgressText(value: String, maxChars: Int = 600): String {
    val summary = bounded(value, maxChars)
    return if (summary.length < value.length) {
        "$summary…（已截断）"
    } else {
        summary
    }
}

internal fun publicToolName(value: String): String =
    bounded(value.trim().ifBlank { "bridge_tool" }, 80)

internal fun publicToolLabel(name: String, command: String?): String =
    publicProgressText(
        if (command.isNullOrBlank()) {
            name
        } else {
            "$name：$command"
        }
    )
