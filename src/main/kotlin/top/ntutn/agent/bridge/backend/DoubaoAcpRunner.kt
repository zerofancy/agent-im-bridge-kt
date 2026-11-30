package top.ntutn.agent.bridge.backend

import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.ntutn.agent.bridge.*

/** One instance-owned ACP process, with per-session admission and native cancellation. */
class DoubaoAcpRunner(
    private val backend: BackendSpec,
    private val mode: SandboxMode,
    maxLoadedSessions: Int = 64,
) : ManagedAgentRunner, AgentSessionEventController {
    init {
        require(backend.id == BackendId.DOUBAO && mode == SandboxMode.FULL_ACCESS) {
            "Doubao ACP 仅支持 danger-full-access。"
        }
        require(maxLoadedSessions > 0)
    }

    override val displayName = "Doubao"
    override val sessionControlTimeoutMs: Long? = null
    override val sessionBootstrapExecutesTurn = true
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + FatalErrorHandler.context)
    private val state = Mutex()
    private var closed = false
    private val active = mutableMapOf<AgentRunHandle, Deferred<AgentResult>>()
    private val permissions = mutableMapOf<String, AgentRunHandle>()
    private val registry =
        DoubaoSessionRegistry(
            backend.sessionRegistryRoot ?: backend.runtimeRoot.resolve("session-registry")
        )
    private val runtime =
        DoubaoAcpRuntime(backend, mode, scope, maxLoadedSessions) { id ->
            state.withLock { !closed && permissions[id]?.stopRequested == false }
        }
    private val sessions = DoubaoAcpSessions(runtime, registry)

    init {
        scope.launch {
            registry.pruneMissingWorkspaces()
            while (isActive) {
                delay(10 * 60_000L)
                registry.pruneMissingWorkspaces()
            }
        }
    }

    override fun checkAvailable() = runBlocking { runtime.use {} }

    override suspend fun healthy(): Boolean = runtime.healthy()

    override suspend fun run(
        prompt: String,
        sessionId: String?,
        workspace: Path,
        sandboxMode: SandboxMode,
        onSession: suspend (String) -> Unit,
    ): AgentResult =
        runControlled(AgentRunHandle(), prompt, sessionId, workspace, sandboxMode, onSession)

    override suspend fun runControlled(
        handle: AgentRunHandle,
        prompt: String,
        sessionId: String?,
        workspace: Path,
        sandboxMode: SandboxMode,
        onSession: suspend (String) -> Unit,
    ): AgentResult {
        require(sandboxMode == mode)
        val task =
            state.withLock {
                if (closed) {
                    return AgentResult.Failure(AgentResult.Kind.START, sessionId = sessionId)
                }
                scope
                    .async(start = CoroutineStart.LAZY) {
                        execute(handle, prompt, sessionId, workspace, onSession)
                    }
                    .also {
                        active[handle] = it
                        it.invokeOnCompletion { error ->
                            if (error != null) {
                                FatalErrorHandler.rethrowProgrammingError(error)
                            }
                        }
                        it.start()
                    }
            }
        try {
            return task.await()
        } catch (error: CancellationException) {
            handle.requestStop()
            withContext(NonCancellable) { task.join() }
            throw error
        } finally {
            withContext(NonCancellable) { state.withLock { active.remove(handle) } }
        }
    }

    private suspend fun execute(
        handle: AgentRunHandle,
        text: String,
        previous: String?,
        workspace: Path,
        onSession: suspend (String) -> Unit,
    ): AgentResult {
        var observed = previous
        fun failure(kind: AgentResult.Kind) = AgentResult.Failure(kind, sessionId = observed)
        if (handle.stopRequested) {
            return failure(AgentResult.Kind.STOPPED)
        }
        var owned: String? = null
        try {
            if (previous != null) {
                runtime.acquire(previous)
                owned = previous
            }
            return runtime.use(handle.stop) { server ->
                try {
                    val directory = sessionWorkspace(workspace)
                    val (id, metadata) = sessions.open(server, previous, directory)
                    val logical = previous ?: id
                    observed = logical
                    if (owned == null) {
                        runtime.acquire(logical)
                        owned = logical
                    }
                    handle.threadId.complete(logical)
                    handle.runMeta = doubaoRunMeta(metadata["configOptions"])
                    doubaoPersist { onSession(logical) }
                    if (handle.stopRequested) {
                        return@use failure(AgentResult.Kind.STOPPED)
                    }
                    server.request(
                        "session/set_mode",
                        json("sessionId" to id, "modeId" to "bypass_permissions"),
                    )
                    state.withLock { permissions[id] = handle }
                    try {
                        doubaoPrompt(server, runtime, handle, logical, id, text)
                    } finally {
                        withContext(NonCancellable) { state.withLock { permissions.remove(id) } }
                    }
                } catch (error: DoubaoRpcFailure) {
                    if (error.uncertain) {
                        server.exited.await()
                    }
                    failure(
                        if (error.code == -32002 && error.method == "session/load") {
                            AgentResult.Kind.SESSION_MISSING
                        } else {
                            AgentResult.Kind.EXECUTION
                        }
                    )
                } catch (_: DoubaoTransportFailure) {
                    server.exited.await()
                    failure(AgentResult.Kind.EXECUTION)
                }
            }
        } catch (_: DoubaoStorageFailure) {
            return failure(AgentResult.Kind.STORAGE)
        } catch (_: DoubaoLegacySessionUnavailable) {
            return AgentResult.Failure(
                AgentResult.Kind.PROTOCOL,
                sessionId = observed,
                diagnostic = "legacy_session_unmapped",
            )
        } catch (_: SessionControlException) {
            return failure(AgentResult.Kind.PROTOCOL)
        } catch (_: IOException) {
            return failure(
                if (handle.stopRequested) {
                    AgentResult.Kind.STOPPED
                } else {
                    AgentResult.Kind.START
                }
            )
        } finally {
            owned?.let { runtime.releaseSession(it) }
        }
    }

    override suspend fun createSession(
        workspace: Path,
        sandboxMode: SandboxMode,
    ): SessionDescriptor = createSession(workspace, sandboxMode, null, null, null, null)

    override suspend fun createSession(
        workspace: Path,
        sandboxMode: SandboxMode,
        bootstrapPrompt: String?,
        onProgress: ((AgentProgress) -> Unit)?,
        isCancelled: (() -> Boolean)?,
        onBootstrapAnswer: (suspend (String) -> Unit)?,
    ): SessionDescriptor =
        createSessionWithEvents(
            workspace,
            sandboxMode,
            bootstrapPrompt,
            onProgress,
            isCancelled,
            onBootstrapAnswer,
            null,
        )

    override suspend fun createSessionWithEvents(
        workspace: Path,
        sandboxMode: SandboxMode,
        bootstrapPrompt: String?,
        onProgress: ((AgentProgress) -> Unit)?,
        isCancelled: (() -> Boolean)?,
        onBootstrapAnswer: (suspend (String) -> Unit)?,
        onRunEvent: ((AgentRunEvent) -> Unit)?,
    ): SessionDescriptor = coroutineScope {
        val handle =
            AgentRunHandle().apply {
                this.onProgress = onProgress ?: {}
                this.onRunEvent = onRunEvent ?: {}
            }
        val watcher = launch {
            while (isActive) {
                if (isCancelled?.invoke() == true) {
                    handle.requestStop()
                    break
                }
                delay(25)
            }
        }
        try {
            val result =
                runControlled(
                    handle,
                    bootstrapPrompt ?: InitialSessionPrompt.BASIC,
                    null,
                    workspace,
                    sandboxMode,
                ) {}
            val success =
                result as? AgentResult.Success
                    ?: throw SessionControlException("Doubao 新会话初始化未成功，当前会话未变。")
            handle.onRunEvent(AgentRunEvent(AgentRunEvent.Kind.DONE))
            try {
                onBootstrapAnswer?.invoke(success.text)
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                // Delivery failure cannot undo an already initialized session.
            }
            sessions.inspect(success.sessionId!!)
        } finally {
            watcher.cancel()
        }
    }

    override suspend fun inspectSession(sessionId: String): SessionDescriptor =
        sessions.inspect(sessionId)

    override suspend fun prepareResume(
        sessionId: String,
        workspace: Path,
        sandboxMode: SandboxMode,
    ): SessionDescriptor {
        require(sandboxMode == mode)
        runtime.acquire(sessionId)
        try {
            runtime.use { server ->
                try {
                    sessions.open(server, sessionId, sessionWorkspace(workspace))
                } catch (_: DoubaoLegacySessionUnavailable) {
                    throw SessionControlException("旧会话未出现在 ACP 列表，无法核实映射；旧绑定和历史保留，请 /new 新建上下文。")
                } catch (error: DoubaoRpcFailure) {
                    if (error.uncertain) {
                        withContext(NonCancellable) { server.exited.await() }
                    }
                    throw SessionControlException("Doubao 会话恢复失败，当前绑定未变。")
                } catch (_: DoubaoTransportFailure) {
                    withContext(NonCancellable) { server.exited.await() }
                    throw SessionControlException("Doubao ACP 连接失效，当前绑定未变。")
                }
            }
            return sessions.inspect(sessionId)
        } finally {
            runtime.releaseSession(sessionId)
        }
    }

    override fun close(): Unit = runBlocking {
        val tasks =
            state.withLock {
                closed = true
                active.keys.forEach { it.requestStop() }
                active.values.toList()
            }
        val deadline = ShutdownDeadline()
        try {
            withTimeoutOrNull(500) { tasks.joinAll() }
        } finally {
            runtime.close(deadline)
            withTimeoutOrNull(deadline.remainingMillis().coerceAtLeast(1)) { tasks.joinAll() }
            scope.cancel()
        }
    }
}
