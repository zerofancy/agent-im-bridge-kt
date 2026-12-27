package top.ntutn.agent.bridge.backend

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import top.ntutn.agent.bridge.*

internal fun doubaoRunMeta(value: JsonElement?): RunMeta? {
    val options = value?.arrayOrNull()?.mapNotNull { it.objectOrNull() } ?: return null
    val model = options.singleOrNull { it.string("id") == "model" } ?: return null
    val selected = model.string("currentValue") ?: return null
    val choice =
        model["options"]
            ?.arrayOrNull()
            ?.mapNotNull { it.objectOrNull() }
            ?.firstOrNull { it.string("value") == selected } ?: return null
    val effort = options.singleOrNull { it.string("id") == "effort" }
    val selectedEffort =
        effort?.string("currentValue")?.takeIf { item ->
            effort["options"]?.arrayOrNull()?.any { it.objectOrNull()?.string("value") == item } ==
                true
        }
    return RunMeta(
        model = choice.string("name") ?: selected,
        effort = selectedEffort,
        source = RunMetaSource.THREAD,
    )
}

/** One reducer per prompt. Replay never reaches this reducer; thoughts never reach its answer. */
internal class DoubaoAcpEvents(private val session: String, private val handle: AgentRunHandle) {
    private val tracker = RunEventTracker(handle.onRunEvent)
    private val texts = linkedMapOf<String, StringBuilder>()
    private val tools = mutableMapOf<String, String>()
    private val revisions = mutableMapOf<String, Int>()
    private val finished = mutableSetOf<String>()
    private var current: String? = null
    private var answerId: String? = null
    private var synthetic = 0
    private var bytes = 0
    private var thoughtBytes = 0
    private var invalid = false
    private var afterTool = false

    fun accept(update: JsonObject): Boolean {
        when (val kind = update.string("sessionUpdate")) {
            "agent_message_chunk",
            "agent_thought_chunk" -> {
                val content = update.objectValue("content") ?: return false
                if (content.string("type") != "text") {
                    return false
                }
                val delta = content.string("text") ?: return false
                val thought = kind == "agent_thought_chunk"
                val native = update.string("messageId") ?: "synthetic-${++synthetic}"
                val channel = if (thought) {
                    "thought"
                } else {
                    "message"
                }
                val base = "$channel/$native"
                var revision = revisions[base] ?: 0
                if ("$base/$revision" in finished) {
                    revision++
                    revisions[base] = revision
                }
                val id = "$base/$revision"
                if (id.length > 1024 || texts.size >= 512 && id !in texts) {
                    invalid = true
                    return true
                }
                current
                    ?.takeIf { it != id }
                    ?.let { previous ->
                        val previousThought = previous.startsWith("thought/")
                        tracker.text(
                            previous,
                            texts[previous].toString(),
                            true,
                            session,
                            handle.requestId,
                            thought = previousThought,
                            commentary = !previousThought,
                        )
                        finished.add(previous)
                    }
                current = id
                val text = texts.getOrPut(id) { StringBuilder() }
                if (thought) {
                    if (thoughtBytes >= 128 * 1024) {
                        return true
                    }
                    val fragment = delta.take(128 * 1024 - thoughtBytes)
                    thoughtBytes += fragment.length
                    if (text.isEmpty()) {
                        text.append("思考\n\n")
                    }
                    text.append(fragment)
                    if (thoughtBytes >= 128 * 1024) {
                        text.append("\n（思考展示已截断）")
                    }
                } else {
                    bytes += delta.length
                    if (bytes > 2 * 1024 * 1024) {
                        invalid = true
                        return true
                    }
                    text.append(delta)
                    answerId = id
                    afterTool = true
                }
                tracker.text(id, text.toString(), false, session, handle.requestId, thought)
                handle.onProgress(
                    AgentProgress(
                        process =
                            tools.values.toList().takeLast(6).joinToString("\n\n").ifBlank {
                                "正在处理…"
                            },
                        answer = bounded(texts[answerId]?.toString().orEmpty(), 6000),
                    )
                )
                return true
            }
            "tool_call",
            "tool_call_update" -> {
                val id = update.string("toolCallId") ?: return false
                if (id !in tools) {
                    current
                        ?.takeIf { !it.startsWith("thought/") && it !in finished }
                        ?.let { previous ->
                            tracker.text(
                                previous,
                                texts[previous].toString(),
                                true,
                                session,
                                handle.requestId,
                                thought = false,
                                commentary = true,
                            )
                            finished.add(previous)
                        }
                }
                val title = update.string("title") ?: tools[id] ?: "工具"
                val status = update.string("status")
                tools[id] = bounded(title, 160)
                afterTool = false
                tracker.tool(
                    id,
                    title,
                    status in setOf("completed", "failed"),
                    status == "failed",
                    session,
                    handle.requestId,
                    title,
                )
                return true
            }
            "config_option_update" -> {
                handle.runMeta = doubaoRunMeta(update["configOptions"])
            }
            "plan" -> {
                handle.onRunEvent(
                    AgentRunEvent(
                        AgentRunEvent.Kind.STATUS,
                        "plan",
                        bounded(update["entries"]?.toString().orEmpty(), 1200),
                        threadId = session,
                        turnId = handle.requestId,
                    )
                )
            }
            else -> {
                Unit
            }
        }
        return false
    }

    fun result(reason: String?): AgentResult {
        current?.let {
            tracker.text(
                it,
                texts[it].toString(),
                true,
                session,
                handle.requestId,
                thought = it.startsWith("thought/"),
            )
        }
        if (reason == "cancelled") {
            return AgentResult.Failure(AgentResult.Kind.STOPPED, sessionId = session)
        }
        if (invalid) {
            return AgentResult.Failure(AgentResult.Kind.PROTOCOL, sessionId = session)
        }
        if (reason != "end_turn") {
            return AgentResult.Failure(AgentResult.Kind.EXECUTION, sessionId = session)
        }
        val text = texts[answerId]?.toString().orEmpty()
        return if (afterTool && text.isNotBlank()) {
            AgentResult.Success(text, session)
        } else {
            AgentResult.Failure(AgentResult.Kind.EMPTY, sessionId = session)
        }
    }
}
