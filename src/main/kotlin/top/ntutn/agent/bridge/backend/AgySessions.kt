package top.ntutn.agent.bridge.backend

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.ntutn.agent.bridge.*

internal fun agyId(value: String): Boolean =
    try {
        UUID.fromString(value).toString() == value.lowercase()
    } catch (_: IllegalArgumentException) {
        false
    }

/** Owns the already-open session even when its optional presentation metadata is malformed. */
internal data class AgyOpenedSession(val id: String, val configOptions: JsonElement?)

/**
 * Admission ownership survives suspension, and is released only after ACP close confirms cleanup.
 */
internal class AgySessions(
    backend: BackendSpec,
    private val mode: SandboxMode,
    private val model: String,
    private val thoughtLevel: String,
    private val connection: suspend () -> AgyAcpClient,
) : AgentSessionController {
    private val registry =
        AgySessionRegistry(
            backend.sessionRegistryRoot ?: backend.runtimeRoot.resolveSibling("session-registry")
        )
    private val mutex = Mutex()
    private val owned = mutableSetOf<String>()

    suspend fun acquire(id: String) {
        requireSession(agyId(id))
        mutex.withLock {
            if (!owned.add(id)) {
                throw SessionControlException("目标会话正在运行；当前会话未变。")
            }
        }
    }

    suspend fun release(id: String) {
        mutex.withLock { owned.remove(id) }
    }

    suspend fun open(server: AgyAcpClient, id: String?, workspace: Path): AgyOpenedSession {
        if (id != null) {
            acquire(id)
            val record =
                try {
                    registry.get(id).also {
                        requireSession(it != null && sessionWorkspace(it.workspace) == workspace)
                    }
                } catch (error: Exception) {
                    withContext(NonCancellable) { release(id) }
                    throw error
                }
            var resumed = false
            try {
                val result =
                    server.request(
                        "session/resume",
                        parameters(workspace, id),
                        onNotSent = { release(id) },
                        onLateFailure = { settleResumeFailure(server, id, it) },
                    ) {
                        close(server, id)
                    }
                resumed = true
                try {
                    return configure(
                        server,
                        id,
                        workspace,
                        result["configOptions"],
                        record!!.selection,
                    )
                } catch (error: Exception) {
                    withContext(NonCancellable) { close(server, id) }
                    throw error
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: AgyNotSent) {
                // request's onNotSent already released this operation; never release a new owner.
                throw error
            } catch (error: java.io.IOException) {
                if (!resumed) {
                    withContext(NonCancellable) { settleResumeFailure(server, id, error) }
                }
                throw error
            } catch (error: Exception) {
                if (!resumed) {
                    FatalErrorHandler.unexpected(error)
                }
                throw error
            }
        }
        var created: String? = null
        try {
            val result =
                server.request("session/new", parameters(workspace)) { late ->
                    late.string("sessionId")?.takeIf(::agyId)?.let {
                        acquire(it)
                        close(server, it)
                    }
                }
            val next = result.string("sessionId")?.takeIf(::agyId) ?: throw AgyProtocolFailure()
            withContext(NonCancellable) {
                acquire(next)
                created = next
            }
            currentCoroutineContext().ensureActive()
            return configure(server, next, workspace, result["configOptions"], null)
        } catch (error: Exception) {
            created?.let { withContext(NonCancellable) { close(server, it) } }
            throw error
        }
    }

    /** A rejected resume never owns an Agent, so OCCUPIED must not close another owner's scope. */
    private suspend fun settleResumeFailure(
        server: AgyAcpClient,
        id: String,
        error: java.io.IOException,
    ) {
        when (error) {
            is AgyRpcFailure -> {
                if (error.method == "session/resume" && error.rejectedBeforeTurn) {
                    release(id)
                } else if (error.reason == AgyRpcFailure.Reason.EXTERNAL) {
                    close(server, id)
                } else if (error.uncertain) {
                    server.exited.await()
                    release(id)
                } else {
                    FatalErrorHandler.unexpected(error)
                }
            }
            is AgyTransportFailure,
            is AgyProtocolFailure -> {
                server.exited.await()
                release(id)
            }
            else -> {
                FatalErrorHandler.unexpected(error)
            }
        }
    }

    suspend fun close(server: AgyAcpClient, id: String) {
        try {
            server.request("session/close", json("sessionId" to id))
            release(id)
        } catch (_: AgyTransportFailure) {
            // A live runtime with a lost connection can still own work: hold admission.
            server.exited.await()
            release(id)
        } catch (error: AgyRpcFailure) {
            if (error.reason == AgyRpcFailure.Reason.MISSING) {
                release(id)
                return
            } else if (error.reason == AgyRpcFailure.Reason.UNKNOWN) {
                FatalErrorHandler.unexpected(error)
            }
            // A rejected/unconfirmed close does not establish that the worker is quiescent.
            server.exited.await()
            release(id)
        } catch (_: java.io.IOException) {
            // A failed close cannot prove quiescence while its process remains alive.
            server.exited.await()
            release(id)
        }
    }

    override suspend fun createSession(
        workspace: Path,
        sandboxMode: SandboxMode,
    ): SessionDescriptor = controlled {
        requireSession(sandboxMode == mode)
        val directory = sessionWorkspace(workspace)
        val server = connection()
        val id = open(server, null, directory).id
        withContext(NonCancellable) { close(server, id) }
        SessionDescriptor(id, directory, active = false, origin = "bridge")
    }

    override suspend fun inspectSession(sessionId: String): SessionDescriptor = controlled {
        requireSession(agyId(sessionId))
        val record =
            registry.get(sessionId)
                ?: throw SessionControlException("目标 AGY 会话未经当前 Bridge 登记；当前会话未变。")
        SessionDescriptor(
            sessionId,
            sessionWorkspace(record.workspace),
            active = mutex.withLock { sessionId in owned },
            origin = "bridge",
        )
    }

    override suspend fun prepareResume(
        sessionId: String,
        workspace: Path,
        sandboxMode: SandboxMode,
    ): SessionDescriptor = controlled {
        requireSession(sandboxMode == mode)
        val directory = sessionWorkspace(workspace)
        val server = connection()
        open(server, sessionId, directory)
        withContext(NonCancellable) { close(server, sessionId) }
        SessionDescriptor(sessionId, directory, active = false, origin = "bridge")
    }

    suspend fun recordConfig(id: String, options: JsonElement) {
        registry.update(id, options)
    }

    private suspend fun configure(
        server: AgyAcpClient,
        id: String,
        workspace: Path,
        initial: JsonElement?,
        stored: AgySelection?,
    ): AgyOpenedSession {
        var options = initial
        val initialSelection = agySelection(initial) ?: throw AgyProtocolFailure()
        val chosenModel = stored?.model ?: model.ifBlank { initialSelection.model }
        // An unspecified level belongs to the selected model, not the pre-switch default model.
        val chosenThought =
            if (stored != null) {
                stored.thoughtLevel.orEmpty()
            } else {
                thoughtLevel
            }
        server.request("session/set_mode", json("sessionId" to id, "modeId" to "default"))
        for ((key, value) in listOf("model" to chosenModel, "thought_level" to chosenThought)) {
            if (value.isNotBlank()) {
                val result =
                    server.request(
                        "session/set_config_option",
                        json("sessionId" to id, "configId" to key, "value" to value),
                    )
                options = result["configOptions"] ?: throw AgyProtocolFailure()
                requireSession(agyChoice(options, key) == value)
            }
        }
        registry.record(id, workspace, options)
        return AgyOpenedSession(id, options)
    }

    private fun parameters(workspace: Path, id: String? = null) =
        json("cwd" to workspace.toString(), "mcpServers" to JsonArray(), "sessionId" to id)

    private suspend fun <T> controlled(action: suspend () -> T): T =
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: AgyRpcFailure) {
            if (error.reason == AgyRpcFailure.Reason.UNKNOWN) {
                FatalErrorHandler.unexpected(error)
            }
            throw SessionControlException("后端拒绝会话操作；目标不存在、目录不符或正在运行，当前会话未变。")
        } catch (_: java.io.IOException) {
            throw SessionControlException("会话服务不可访问；当前会话未变。")
        }
}
