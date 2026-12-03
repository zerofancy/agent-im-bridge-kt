package top.ntutn.agent.bridge.backend

import com.google.gson.JsonObject
import java.util.ArrayDeque
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.ntutn.agent.bridge.*

/**
 * A slow session never blocks the shared reader. Text bursts coalesce with a bounded byte budget.
 */
internal class AgyUpdates(private val limit: Int = 8 * 1024 * 1024) {
    private data class Entry(val value: JsonObject, val text: StringBuilder?, var bytes: Int)

    private val mutex = Mutex()
    private val queue = ArrayDeque<Entry>()
    private var bytes = 0
    private var failed = false
    val ready = Channel<Unit>(Channel.CONFLATED)

    /** false is returned only for the first overflow, so cancellation is requested once. */
    suspend fun offer(update: JsonObject): Boolean =
        mutex.withLock {
            if (failed) {
                return@withLock true
            }
            val value =
                update.deepCopy().apply {
                    if (string("sessionUpdate") in setOf("tool_call", "tool_call_update")) {
                        remove("rawOutput")
                        remove("content")
                    }
                }
            val kind = value.string("sessionUpdate")
            val content = value.objectValue("content")
            val delta =
                content?.string("text")?.takeIf {
                    kind in setOf("agent_message_chunk", "agent_thought_chunk") &&
                        content.string("type") == "text"
                }
            val last = queue.peekLast()
            val merge =
                delta != null &&
                    last?.text != null &&
                    last.value.string("sessionUpdate") == kind &&
                    last.text.length + delta.length <= 64 * 1024
            val size =
                if (merge) {
                    delta.length * 2
                } else {
                    value.toString().length * 2 + 128
                }
            if (bytes + size > limit || !merge && queue.size >= 1024) {
                failed = true
                queue.clear()
                bytes = 0
                queue.add(Entry(json("sessionUpdate" to "bridge_output_overflow"), null, 0))
                ready.trySend(Unit)
                return@withLock false
            }
            if (merge) {
                last.text.append(delta)
                last.bytes += size
            } else {
                queue.add(Entry(value, delta?.let { StringBuilder(it) }, size))
            }
            bytes += size
            ready.trySend(Unit)
            true
        }

    suspend fun poll(): JsonObject? =
        mutex.withLock {
            val entry = queue.pollFirst() ?: return@withLock null
            bytes -= entry.bytes
            if (queue.isNotEmpty()) {
                ready.trySend(Unit)
            }
            entry.text?.let {
                entry.value.objectValue("content")!!.addProperty("text", it.toString())
            }
            entry.value
        }

    suspend fun close() =
        mutex.withLock {
            queue.clear()
            bytes = 0
            ready.close()
        }
}
