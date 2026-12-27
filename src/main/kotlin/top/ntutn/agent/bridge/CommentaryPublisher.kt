package top.ntutn.agent.bridge

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.slf4j.LoggerFactory

enum class CommentaryMode(val configValue: String) {
    THROTTLED("throttled"),
    ALL("all"),
    OFF("off");

    companion object {
        fun parse(value: String): CommentaryMode =
            entries.firstOrNull { it.configValue == value }
                ?: throw IllegalArgumentException("commentaryMode 必须为 throttled、all 或 off。")
    }
}

/**
 * Publishes user-facing intermediate commentary turns in real time with optional throttling,
 * coalescing, and deterministic teardown before the final answer card is sent.
 */
internal class CommentaryPublisher(
    scope: CoroutineScope,
    private val mode: CommentaryMode,
    private val canSend: () -> Boolean,
    private val send: suspend (String) -> Unit,
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val shortThresholdChars: Int = DEFAULT_SHORT_THRESHOLD_CHARS,
    private val shortHoldMs: Long = DEFAULT_SHORT_HOLD_MS,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    private data class Item(val id: String, val text: String)

    private val log = LoggerFactory.getLogger("top.ntutn.agent.bridge")
    private val accepting = MutableStateFlow(mode != CommentaryMode.OFF)
    private val finishing = AtomicBoolean(false)
    private val discardPending = AtomicBoolean(false)
    private val inbox = Channel<Item>(64)
    private val textBuffers = ConcurrentHashMap<String, StringBuffer>()
    private val worker: Job? =
        if (mode == CommentaryMode.OFF) {
            null
        } else {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { run() }
        }

    fun offer(event: AgentRunEvent) {
        if (!accepting.value || event.thought) {
            return
        }
        val key =
            if (event.itemId.isBlank()) {
                ""
            } else {
                "${event.turnId}/${event.itemId}"
            }
        when (event.kind) {
            AgentRunEvent.Kind.TEXT -> {
                if (key.isNotBlank() && (textBuffers.containsKey(key) || textBuffers.size < 64)) {
                    val buffer = textBuffers.computeIfAbsent(key) { StringBuffer() }
                    val remaining = MAX_COMMENTARY_CHARS - buffer.length
                    if (remaining > 0) {
                        buffer.append(event.text.take(remaining))
                    }
                }
            }
            AgentRunEvent.Kind.TEXT_END -> {
                val buffered =
                    if (key.isNotBlank()) {
                        textBuffers.remove(key)?.toString().orEmpty()
                    } else {
                        ""
                    }
                if (!event.commentary) {
                    return
                }
                val text = event.text.ifBlank { buffered }.trim()
                if (text.isNotEmpty()) {
                    inbox.trySend(Item(key, text))
                }
            }
            else -> {
                Unit
            }
        }
    }

    fun stopping() {
        accepting.value = false
        discardPending.set(true)
        inbox.close()
    }

    /**
     * Stops accepting further commentary, skips any pending cooldown/hold waits so stale buffered
     * text never delays the final answer, and waits briefly for any ready or in-flight send.
     */
    suspend fun finishAndAwait(timeoutMs: Long = 3_000L) {
        accepting.value = false
        finishing.set(true)
        inbox.close()
        val job = worker ?: return
        if (
            withTimeoutOrNull(timeoutMs) {
                job.join()
                true
            } != true
        ) {
            discardPending.set(true)
            job.cancelAndJoin()
        }
    }

    suspend fun close() {
        stopping()
        worker?.cancelAndJoin()
    }

    private suspend fun run() {
        val pending = mutableListOf<String>()
        val seenIds = mutableSetOf<String>()
        var firstPendingAt = 0L
        var lastSentAt = 0L
        var lastSentText = ""

        suspend fun flush() {
            if (pending.isEmpty() || discardPending.get() || !canSend()) {
                pending.clear()
                return
            }
            val text = pending.joinToString("\n\n").trim()
            pending.clear()
            firstPendingAt = 0L
            if (text.isEmpty() || text == lastSentText) {
                return
            }
            lastSentAt = clockMillis()
            lastSentText = text
            try {
                send(text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FatalErrorHandler.rethrowProgrammingError(e)
                log.warn("阶段性回复发送失败，已忽略并继续主流程: {}", e.javaClass.simpleName)
            }
        }

        fun enqueue(item: Item) {
            if (item.id.isNotBlank() && !seenIds.add(item.id)) {
                return
            }
            if (pending.isEmpty()) {
                firstPendingAt = clockMillis()
            }
            if (pending.lastOrNull() != item.text) {
                pending += item.text
            }
        }

        fun waitMillis(now: Long): Long {
            if (mode == CommentaryMode.ALL) {
                return 0L
            }
            val cooldown =
                if (lastSentAt > 0L) {
                    (lastSentAt + minIntervalMs - now).coerceAtLeast(0L)
                } else {
                    0L
                }
            val shortHold =
                if (pending.size == 1 && pending[0].length < shortThresholdChars) {
                    (firstPendingAt + shortHoldMs - now).coerceAtLeast(0L)
                } else {
                    0L
                }
            return maxOf(cooldown, shortHold)
        }

        while (true) {
            if (discardPending.get()) {
                pending.clear()
                return
            }
            if (pending.isEmpty()) {
                val first = inbox.receiveCatching().getOrNull() ?: return
                enqueue(first)
            }
            if (mode == CommentaryMode.THROTTLED) {
                while (true) {
                    val extra = inbox.tryReceive().getOrNull() ?: break
                    enqueue(extra)
                }
            }
            if (discardPending.get()) {
                pending.clear()
                return
            }
            val delayMs = waitMillis(clockMillis())
            if (delayMs > 0L) {
                if (finishing.get()) {
                    pending.clear()
                    return
                }
                val arrived = withTimeoutOrNull(delayMs) { inbox.receiveCatching() }
                if (arrived != null) {
                    val value = arrived.getOrNull()
                    if (value == null) {
                        pending.clear()
                        return
                    }
                    enqueue(value)
                    continue
                }
            }
            if (discardPending.get()) {
                pending.clear()
                return
            }
            flush()
        }
    }

    private companion object {
        const val DEFAULT_MIN_INTERVAL_MS = 8_000L
        const val DEFAULT_SHORT_THRESHOLD_CHARS = 12
        const val DEFAULT_SHORT_HOLD_MS = 15_000L
        const val MAX_COMMENTARY_CHARS = 6_000
    }
}
