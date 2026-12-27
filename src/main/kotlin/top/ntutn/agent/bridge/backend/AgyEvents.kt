package top.ntutn.agent.bridge.backend

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.nio.file.Path
import top.ntutn.agent.bridge.*

/** AGY text chunks have no message ID. Aggregate contiguous public text after the last tool. */
internal class AgyEvents(
    private val session: String,
    private val handle: AgentRunHandle,
    private val roots: List<Path> = emptyList(),
    private val sandboxMode: SandboxMode = SandboxMode.FULL_ACCESS,
) {
    private val tracker = RunEventTracker(handle.onRunEvent)
    private val images = NativeImages(sandboxMode = sandboxMode)
    private val text = StringBuilder()
    private val thought = StringBuilder()

    private data class Tool(
        val title: String,
        val input: String?,
        val name: String?,
        val path: String?,
        val subagentType: String?,
    ) {
        val label: String
            get() = title + (input?.let { "\n" + commandBlock(it) } ?: "")
    }

    private val tools = linkedMapOf<String, Tool>()
    private val seenTools = mutableSetOf<String>()
    private val pendingTools = mutableSetOf<String>()
    private var separateThought = false
    private var segment = 0
    private var chunkImageIndex = 0
    private var afterTool = false
    private var invalid = false
    private var totalText = 0
    var accepted = false
        private set

    var hasImageGeneratorActivity = false
        private set

    var configOptions: JsonElement? = null
        private set

    fun accept(update: JsonObject): Boolean {
        when (update.string("sessionUpdate")) {
            "agent_message_chunk" -> {
                val content = update.objectValue("content") ?: return false
                when (content.string("type")) {
                    "text" -> {
                        val delta = content.string("text") ?: return false
                        begin()
                        totalText += delta.length
                        if (totalText > 2 * 1024 * 1024) {
                            invalid = true
                            return true
                        }
                        text.append(delta)
                        afterTool = true
                        tracker.text(
                            "agy-text-$segment",
                            text.toString(),
                            false,
                            session,
                            handle.requestId,
                        )
                        emitStatus("正在生成回复…")
                    }
                    "image" -> {
                        begin()
                        images.agyEmbedded(
                            "chunk-${chunkImageIndex++}",
                            "$session/${handle.requestId}",
                            content.string("data"),
                            content.string("mimeType"),
                            content.string("uri"),
                            roots,
                        )
                        emitStatus("正在生成回复…")
                    }
                    else -> {
                        return false
                    }
                }
            }
            "agent_thought_chunk" -> {
                val content = update.objectValue("content") ?: return false
                val delta = content.string("text") ?: return false
                if (content.string("type") == "text" && thought.length < 128 * 1024) {
                    begin()
                    if (separateThought && thought.isNotEmpty()) {
                        thought.append("\n\n".take(128 * 1024 - thought.length))
                    }
                    separateThought = false
                    thought.append(delta.take(128 * 1024 - thought.length))
                    tracker.text(
                        "agy-thought",
                        thought.toString(),
                        false,
                        session,
                        handle.requestId,
                        true,
                    )
                    emitStatus("模型思考中…")
                }
            }
            "tool_call",
            "tool_call_update" -> {
                val id = update.string("toolCallId") ?: return false
                if (id.length > 1024) {
                    invalid = true
                    return true
                }
                begin()
                val unseen = id !in seenTools
                val newTool =
                    unseen &&
                        (seenTools.size < 4096 || update.string("sessionUpdate") == "tool_call")
                if (unseen && seenTools.size < 4096) {
                    seenTools.add(id)
                }
                if (newTool) {
                    if (text.isNotEmpty()) {
                        tracker.text(
                            "agy-text-$segment",
                            text.toString(),
                            true,
                            session,
                            handle.requestId,
                            commentary = true,
                        )
                    }
                    text.clear()
                    segment++
                    afterTool = false
                    separateThought = true
                }
                val previous = tools[id]
                val title =
                    bounded(
                        update.string("title")?.takeIf { it.isNotBlank() }
                            ?: previous?.title
                            ?: "工具",
                        160,
                    )
                val input =
                    update["rawInput"]
                        ?.takeUnless { it.isJsonNull }
                        ?.let {
                            bounded(GsonBuilder().setPrettyPrinting().create().toJson(it), 1200)
                        } ?: previous?.input
                val name = update.string("name")?.takeIf { it.isNotBlank() } ?: previous?.name
                val path = extractToolPath(update) ?: previous?.path
                val subagentType = extractSubagentType(update) ?: previous?.subagentType
                if (
                    (name == "invoke_subagent" && subagentType == "image-generator") ||
                        name == "send_message"
                ) {
                    hasImageGeneratorActivity = true
                }
                val tool = Tool(title, input, name, path, subagentType)
                val label = tool.label
                if (tools.size >= 128 && id !in tools) {
                    tools.remove(tools.keys.first())
                }
                tools[id] = tool
                val status = update.string("status")
                if (status == "completed") {
                    collectToolImages(id, tool, update)
                }
                val done = status in setOf("completed", "failed")
                if (done) {
                    pendingTools.remove(id)
                } else {
                    pendingTools.add(id)
                }
                tracker.tool(
                    id,
                    label,
                    done,
                    status == "failed",
                    session,
                    handle.requestId,
                    title,
                )
                emitStatus(
                    if (pendingTools.isNotEmpty()) {
                        "正在执行工具 $title"
                    } else {
                        "工具已完成，等待模型思考下一步…"
                    }
                )
            }
            "bridge_output_overflow" -> {
                invalid = true
                return false
            }
            "config_option_update" -> {
                update["configOptions"]?.let {
                    configOptions = it
                    handle.runMeta = agyRunMeta(it)
                }
                return false
            }
            else -> {
                return false
            }
        }
        handle.onProgress(
            AgentProgress(
                bounded(
                    tools.values
                        .toList()
                        .takeLast(6)
                        .joinToString("\n\n") { it.label }
                        .ifBlank { "正在处理…" },
                    1800,
                ),
                bounded(text.toString(), 6000),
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

    private fun emitStatus(phase: String) {
        val label =
            if (seenTools.isNotEmpty()) {
                "$phase · 已调用 ${seenTools.size} 次工具"
            } else {
                phase
            }
        handle.onRunEvent(
            AgentRunEvent(
                AgentRunEvent.Kind.STATUS,
                text = label,
                threadId = session,
                turnId = handle.requestId,
            )
        )
    }

    fun addSubagentImage(sourceId: String, uri: String?, mime: String?) {
        images.agyFile(sourceId, "$session/${handle.requestId}", uri, mime, roots)
    }

    private fun collectToolImages(id: String, tool: Tool, update: JsonObject) {
        val request = "$session/${handle.requestId}"
        val readMime = update.string(AgyUpdates.BRIDGE_IMAGE_MIME)
        if (readMime != null && tool.name == "read_file") {
            images.agyFile(id, request, tool.path, readMime, roots)
        }
        val embedded = update[AgyUpdates.BRIDGE_IMAGES]?.arrayOrNull() ?: return
        if (embedded.size() == 0) {
            return
        }
        if (tool.name !in setOf("read_file", "generate_image")) {
            images.recordUnknownOutput()
            return
        }
        for ((index, raw) in embedded.withIndex()) {
            val item = raw.objectOrNull() ?: continue
            images.agyEmbedded(
                "$id/$index",
                request,
                item.string("data"),
                item.string("mimeType"),
                item.string("uri"),
                roots,
            )
        }
    }

    private fun extractToolPath(update: JsonObject): String? {
        for (field in listOf("rawInput", "args")) {
            val input = update.objectValue(field) ?: continue
            val value = input.string("Path") ?: input.string("path")
            if (!value.isNullOrBlank()) {
                return value
            }
        }
        val locations = update["locations"]?.arrayOrNull() ?: return null
        for (raw in locations) {
            val path = raw.objectOrNull()?.string("path")
            if (!path.isNullOrBlank()) {
                return path
            }
        }
        return null
    }

    private fun extractSubagentType(update: JsonObject): String? {
        for (field in listOf("rawInput", "args")) {
            val input = update.objectValue(field) ?: continue
            val value = input.string("TypeName") ?: input.string("typeName")
            if (!value.isNullOrBlank()) {
                return value
            }
        }
        return null
    }

    fun result(stopReason: String?): AgentResult {
        if (text.isNotEmpty()) {
            tracker.text("agy-text-$segment", text.toString(), true, session, handle.requestId)
        }
        if (thought.isNotEmpty()) {
            tracker.text("agy-thought", thought.toString(), true, session, handle.requestId, true)
        }
        return when {
            invalid -> {
                AgentResult.Failure(AgentResult.Kind.PROTOCOL, sessionId = session)
            }
            stopReason == "cancelled" -> {
                AgentResult.Failure(AgentResult.Kind.STOPPED, sessionId = session)
            }
            stopReason != "end_turn" -> {
                AgentResult.Failure(AgentResult.Kind.EXECUTION, sessionId = session)
            }
            else -> {
                val answer =
                    if (afterTool) {
                        text.toString()
                    } else {
                        ""
                    }
                images.result(answer, session)
            }
        }
    }
}
