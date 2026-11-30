package top.ntutn.agent.bridge.backend

import com.google.gson.JsonObject
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.ntutn.agent.bridge.*

/** Connection leases include controls, prompts and uncertain operations, not just model slots. */
internal class DoubaoAcpRuntime(
    private val backend: BackendSpec,
    private val mode: SandboxMode,
    private val scope: CoroutineScope,
    private val limit: Int,
    private val allowPermission: suspend (String) -> Boolean,
) {
    private val state = Mutex()
    private var connection: Deferred<DoubaoAcpClient>? = null
    @Volatile private var current: DoubaoAcpClient? = null
    private var leases = 0
    private var draining = false
    private var closed = false
    private var changed = CompletableDeferred<Unit>()
    private val loaded = mutableMapOf<String, JsonObject>()
    private val owned = mutableSetOf<String>()

    private fun wake() {
        changed.complete(Unit)
        changed = CompletableDeferred()
    }

    private suspend fun lease(stop: Deferred<Unit>?): DoubaoAcpClient {
        while (true) {
            var wait: CompletableDeferred<Unit>? = null
            val task =
                state.withLock {
                    if (closed) {
                        throw DoubaoTransportFailure()
                    }
                    if (loaded.size >= limit) {
                        draining = true
                    }
                    if (current?.process?.isAlive == false || connection?.isCancelled == true) {
                        draining = true
                    }
                    if (draining && leases > 0) {
                        wait = changed
                        null
                    } else {
                        if (connection == null || draining) {
                            val old = current
                            draining = false
                            loaded.clear()
                            connection =
                                scope
                                    .async(start = CoroutineStart.LAZY) {
                                        old?.retire()
                                        DoubaoAcpClient.start(backend, mode, allowPermission) {
                                                current = it
                                            }
                                            .also { server ->
                                                try {
                                                    server.initialize()
                                                } catch (error: Exception) {
                                                    server.close()
                                                    throw error
                                                }
                                            }
                                    }
                                    .also { it.start() }
                        }
                        leases++
                        connection
                    }
                }
            if (task == null) {
                kotlinx.coroutines.selects.select<Unit> {
                    wait!!.onAwait {}
                    stop?.onAwait { throw DoubaoNotSent() }
                }
                continue
            }
            try {
                return kotlinx.coroutines.selects.select {
                    task.onAwait { it }
                    stop?.onAwait { throw DoubaoNotSent() }
                }
            } catch (error: Exception) {
                release()
                throw error
            }
        }
    }

    private suspend fun release() =
        withContext(NonCancellable) {
            state.withLock {
                leases--
                wake()
            }
        }

    suspend fun <T> use(stop: Deferred<Unit>? = null, action: suspend (DoubaoAcpClient) -> T): T {
        val server = lease(stop)
        try {
            if (!server.healthy()) {
                server.exited.await()
                throw DoubaoTransportFailure()
            }
            return action(server)
        } finally {
            release()
        }
    }

    suspend fun acquire(id: String) =
        state.withLock {
            if (!owned.add(id)) {
                throw SessionControlException("目标 Doubao 会话正在使用，当前绑定未变。")
            }
        }

    suspend fun releaseSession(id: String) =
        withContext(NonCancellable) { state.withLock { owned.remove(id) } }

    suspend fun opened(id: String): JsonObject? = state.withLock { loaded[id]?.deepCopy() }

    suspend fun remember(id: String, value: JsonObject) =
        state.withLock { loaded[id] = value.deepCopy() }

    suspend fun healthy(): Boolean = current?.healthy() == true

    suspend fun close(deadline: ShutdownDeadline) {
        state.withLock {
            closed = true
            wake()
        }
        connection?.cancel()
        current?.close(deadline)
    }
}
