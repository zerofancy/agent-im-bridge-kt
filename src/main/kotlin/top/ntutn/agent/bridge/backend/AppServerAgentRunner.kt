package top.ntutn.agent.bridge.backend

import com.google.gson.JsonArray
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import top.ntutn.agent.bridge.*
import top.ntutn.agent.bridge.modelroute.ContextUsageProbe
import top.ntutn.agent.bridge.modelroute.ModelHealthProbe
import top.ntutn.agent.bridge.modelroute.TierHealth

open class AppServerAgentRunner(val backend: BackendSpec, queueStatus: Boolean = true) :
    ManagedAgentRunner, AgentSessionController, ModelHealthProbe, ContextUsageProbe {
    init {
        require(backend.id != BackendId.OPENCODE)
    }

    // 排队状态只有 Traex 能上报；开关默认开启，其他后端一律关闭。
    private val queueStatusEnabled = queueStatus && backend.id == BackendId.TRAEX
    override val displayName: String
        get() = backend.displayName

    private val log = LoggerFactory.getLogger("top.ntutn.agent.bridge")
    private val mutex = Mutex()
    private val connectionMutex = Mutex()
    private val runMeta = AppServerRunMeta(backend.displayName, log)
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + FatalErrorHandler.context)
    private val active = mutableMapOf<AgentRunHandle, Deferred<AgentResult>>()
    private var client: AppServerClient? = null
    private var closed = false
    private val sessions = AgentSessionAppServer(backend, ::connection)
    override suspend fun createSession(
        workspace: Path,
        sandboxMode: SandboxMode,
    ): SessionDescriptor = sessions.createSession(workspace, sandboxMode)

    override suspend fun inspectSession(sessionId: String): SessionDescriptor =
        sessions.inspectSession(sessionId)

    override suspend fun prepareResume(
        sessionId: String,
        workspace: Path,
        sandboxMode: SandboxMode,
    ): SessionDescriptor = sessions.prepareResume(sessionId, workspace, sandboxMode)

    private suspend fun connection(): AppServerClient =
        connectionMutex.withLock {
            if (mutex.withLock { closed }) {
                throw TransportFailure()
            }
            client
                ?.takeIf { it.process.isAlive }
                ?.let {
                    return@withLock it
                }
            client?.close()
            val next = AppServerClient.start(backend)
            client = next
            try {
                next.initialize()
                next
            } catch (e: Exception) {
                next.close()
                client = null
                throw e
            }
        }
    internal suspend fun processId(): Long? = connectionMutex.withLock { client?.process?.pid() }

    override suspend fun healthy(): Boolean = connectionMutex.withLock { client?.healthy() == true }

    /** 读取 `model/list` 的负载与每日额度快照；失败返回 null，由 router 按可用处理。 */
    override suspend fun modelHealth(modelId: String): TierHealth? =
        queryModelHealth(backend, ::connection, modelId)

    override suspend fun contextTokens(threadId: String): Int? =
        queryContextTokens(::connection, threadId)

    override fun checkAvailable(): Unit = runBlocking {
        try {
            connection()
            Unit
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FatalErrorHandler.rethrowProgrammingError(e)
            throw IllegalArgumentException(
                "${displayName} app-server 启动或握手失败，请检查 --${backend.id.configValue}-bin、CLI 版本及配置；不再支持 exec 回退。"
            )
        }
    }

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
        val task =
            mutex.withLock {
                if (closed) {
                    return AgentResult.Failure(AgentResult.Kind.START, sessionId = sessionId)
                }
                check(handle !in active)
                scope
                    .async(start = CoroutineStart.LAZY) {
                        execute(handle, prompt, sessionId, workspace, sandboxMode, onSession)
                    }
                    .also { task ->
                        task.invokeOnCompletion { error ->
                            if (error != null) {
                                FatalErrorHandler.rethrowProgrammingError(error)
                            }
                        }
                        active[handle] = task
                        task.start()
                    }
            }
        try {
            return task.await()
        } catch (e: CancellationException) {
            handle.requestStop()
            withContext(NonCancellable) { task.join() }
            throw e
        } finally {
            withContext(NonCancellable) { mutex.withLock { active.remove(handle) } }
        }
    }

    private suspend fun execute(
        handle: AgentRunHandle,
        prompt: String,
        sessionId: String?,
        workspace: Path,
        sandboxMode: SandboxMode,
        onSession: suspend (String) -> Unit,
    ): AgentResult = coroutineScope {
        var observed = sessionId
        val failure = TurnFailureBuilder(observed)
        if (handle.stopRequested) {
            return@coroutineScope failure(AgentResult.Kind.STOPPED)
        }
        if (sessionId != null && !validSessionId(sessionId)) {
            log.warn(
                "${displayName} 会话校验失败 requestId={} reason=invalid_session_id",
                handle.requestId,
            )
            return@coroutineScope failure(AgentResult.Kind.PROTOCOL)
        }
        val server =
            try {
                connection()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FatalErrorHandler.rethrowProgrammingError(e)
                return@coroutineScope failure(AgentResult.Kind.START)
            }
        try {
            val params =
                json(
                    "cwd" to workspace.toString(),
                    "approvalPolicy" to "never",
                    "sandbox" to sandboxMode.cliValue,
                )
            if (sessionId != null) {
                params.addProperty("threadId", sessionId)
                if (backend.excludeTurns) {
                    params.addProperty("excludeTurns", true)
                }
            } else {
                params.addProperty("ephemeral", false)
            }
            if (handle.stopRequested) {
                return@coroutineScope failure(AgentResult.Kind.STOPPED)
            }
            val thread =
                try {
                    sessions.open(
                        server,
                        sessionId,
                        workspace,
                        sandboxMode,
                        if (sessionId == null) {
                            "thread/start"
                        } else {
                            "thread/resume"
                        },
                        params,
                    )
                } catch (e: RpcFailure) {
                    log.warn(
                        "${displayName} 会话请求失败 requestId={} sessionId={} method={} code={} reason={}",
                        handle.requestId,
                        sessionId,
                        if (sessionId == null) {
                            "thread/start"
                        } else {
                            "thread/resume"
                        },
                        e.code,
                        e.safeReason(),
                    )
                    return@coroutineScope failure(
                        if (sessionId != null && backend.isMissingSession(e, sessionId)) {
                            AgentResult.Kind.SESSION_MISSING
                        } else if (backend.id == BackendId.TRAEX) {
                            AgentResult.Kind.EXECUTION
                        } else {
                            AgentResult.Kind.PROTOCOL
                        }
                    )
                }
            val id = thread.getAsJsonObject("thread")?.string("id")
            if (id == null || !validSessionId(id) || (sessionId != null && id != sessionId)) {
                log.warn(
                    "${displayName} 会话响应校验失败 requestId={} reason={}",
                    handle.requestId,
                    if (id == null) {
                        "missing_thread_id"
                    } else if (!validSessionId(id)) {
                        "invalid_thread_id"
                    } else {
                        "thread_id_mismatch"
                    },
                )
                return@coroutineScope failure(AgentResult.Kind.PROTOCOL)
            }
            observed = id
            handle.threadId.complete(id)
            // Finish persisting the binding before honoring stop; never submit a turn after that
            // stop.
            try {
                onSession(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FatalErrorHandler.rethrowProgrammingError(e)
                return@coroutineScope failure(AgentResult.Kind.STORAGE)
            }
            // Metadata is only used for the result card; never widen the crash window between
            // thread creation and the durable session binding for it.
            handle.runMeta = runMeta.resolve(server, thread)
            if (handle.stopRequested) {
                return@coroutineScope failure(AgentResult.Kind.STOPPED)
            }
            val events = server.subscribe(id)
            var interrupt: Job? = null
            var queueRefresh: Job? = null
            try {
                val policy =
                    when (sandboxMode) {
                        SandboxMode.READ_ONLY -> {
                            json("type" to "readOnly")
                        }
                        SandboxMode.WORKSPACE_WRITE -> {
                            json(
                                "type" to "workspaceWrite",
                                "writableRoots" to JsonArray().apply { add(workspace.toString()) },
                                "networkAccess" to false,
                                "excludeTmpdirEnvVar" to false,
                                "excludeSlashTmp" to false,
                            )
                        }
                        SandboxMode.FULL_ACCESS -> {
                            json("type" to "dangerFullAccess")
                        }
                    }
                if (handle.stopRequested) {
                    return@coroutineScope failure(AgentResult.Kind.STOPPED)
                }
                // A submitted start must resolve before stop can target its turn. Never cancel this
                // RPC on /stop.
                val submission = turnStartParams(id, workspace, policy, prompt, handle.modelOverride)
                val started =
                    try {
                        startSessionTurn(server, handle, submission)
                    } catch (e: AgentSessionSubmissionFailure) {
                        return@coroutineScope failure(e.kind)
                    } catch (e: RpcFailure) {
                        val failed = failure(AgentResult.Kind.EXECUTION, detail = e.safeReason())
                        return@coroutineScope failed
                    } catch (_: TransportFailure) {
                        handle.onRunEvent(AgentRunEvent(AgentRunEvent.Kind.UNKNOWN))
                        // Submission outcome is unknown. Do not release the slot while the owned
                        // process lives.
                        server.exited.await()
                        return@coroutineScope failure(AgentResult.Kind.EXECUTION)
                    }
                val turnId = started.getAsJsonObject("turn")?.string("id")
                if (turnId == null) {
                    log.warn(
                        "${displayName} 轮次响应校验失败 requestId={} sessionId={} reason=missing_turn_id；等待后端退出",
                        handle.requestId,
                        id,
                    )
                    server.exited.await()
                    return@coroutineScope failure(AgentResult.Kind.PROTOCOL)
                }
                handle.turnId.complete(turnId)
                // Only confirmed submissions belong in the reply-context LRU.
                withContext(NonCancellable) {
                    sessions.submitted(id)
                    handle.onSubmitted(id)
                }
                val progress =
                    AgentProgressReducer(id, turnId, queueStatusEnabled = queueStatusEnabled)
                log.info(
                    "${displayName} 轮次开始 requestId={} sessionId={} turnId={}",
                    handle.requestId,
                    id,
                    turnId,
                )
                // 卡片元数据以本轮显式覆盖的模型为准，否则会继续显示会话默认模型。
                handle.runMeta = runMeta.resolveOverride(server, handle.runMeta, handle.modelOverride)
                interrupt = launch {
                    handle.stop.await()
                    // 记录停止瞬间是否仍处于排队：只有排队中的中断才允许降档。
                    handle.queuedAtStop = progress.queueSnapshot() != null
                    log.info(
                        "${displayName} 请求中断 requestId={} sessionId={} turnId={}",
                        handle.requestId,
                        id,
                        turnId,
                    )
                    try {
                        interruptTurn(backend, progress, server, id, turnId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        FatalErrorHandler.rethrowProgrammingError(e)
                        log.warn(
                            "${displayName} 中断未获确认 requestId={}；继续等待轮次结束，可用本机 --stop 退出",
                            handle.requestId,
                        )
                    }
                }
                val messages = linkedMapOf<String, Pair<String?, String>>()
                val images = NativeImages(sandboxMode = sandboxMode)
                var sawAuthoritativeAgentMessage = false
                if (queueStatusEnabled) {
                    queueRefresh = trackQueueProgress(progress, handle)
                }
                val runEvents = NativeRunEvents(id, turnId, handle.onRunEvent)
                fun finishSuccessOrEmpty(): AgentResult =
                    images.result(finalAnswerText(messages), id)
                for (event in events) {
                    runEvents.accept(event)
                    progress.accept(event)?.let(handle.onProgress)
                    val p = event.getAsJsonObject("params") ?: continue
                    when (event.string("method")) {
                        "thread/settings/updated" -> {
                            // Settings can change between turns; keep the card in sync.
                            handle.runMeta = runMeta.applySettings(handle.runMeta, p)
                        }
                        "item/completed" -> {
                            if (p.string("turnId") == turnId) {
                                val item = p.getAsJsonObject("item") ?: continue
                                if (p.string("threadId") == id) {
                                    val roots = listOf(workspace, backend.runtimeRoot)
                                    if (backend.id == BackendId.CODEX) {
                                        images.codex(item, "$id/$turnId", roots)
                                    } else if (backend.id == BackendId.TRAEX) {
                                        images.traex(item, "$id/$turnId", roots)
                                    }
                                }
                                if (item.string("type") == "agentMessage") {
                                    val itemId = item.string("id") ?: continue
                                    messages[itemId] =
                                        item.string("phase") to item.string("text").orEmpty()
                                    if (item.string("phase") == "final_answer") {
                                        sawAuthoritativeAgentMessage = true
                                    }
                                }
                            }
                        }
                        "turn/completed" -> {
                            val turn = p.getAsJsonObject("turn") ?: continue
                            if (turn.string("id") != turnId) {
                                continue
                            }
                            val status = turn.string("status")
                            val detail = turnErrorMessage(turn)
                            log.info(
                                "${displayName} 轮次结束 requestId={} sessionId={} turnId={} status={} detail={}",
                                handle.requestId,
                                id,
                                turnId,
                                status,
                                detail ?: "-",
                            )
                            if (handle.stopRequested || status == "interrupted") {
                                return@coroutineScope failure(AgentResult.Kind.STOPPED)
                            }
                            if (status != "completed") {
                                val failed =
                                    failure(
                                        AgentResult.Kind.EXECUTION,
                                        diagnostic = classifyTurnError(detail),
                                        detail = detail,
                                        partialAnswer = lastAgentText(messages),
                                    )
                                return@coroutineScope failed
                            }
                            return@coroutineScope finishSuccessOrEmpty()
                        }
                        "thread/status/changed" -> {
                            if (backend.id == BackendId.TRAEX && p.string("threadId") == id) {
                                val status = p.getAsJsonObject("status")?.string("type") ?: continue
                                if (status != "idle" || !sawAuthoritativeAgentMessage) {
                                    continue
                                }
                                log.info(
                                    "${displayName} 线程空闲收尾 requestId={} sessionId={} turnId={} status={}",
                                    handle.requestId,
                                    id,
                                    turnId,
                                    status,
                                )
                                if (handle.stopRequested) {
                                    return@coroutineScope failure(AgentResult.Kind.STOPPED)
                                }
                                return@coroutineScope finishSuccessOrEmpty()
                            }
                        }
                    }
                }
                failure(AgentResult.Kind.EXECUTION)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FatalErrorHandler.rethrowProgrammingError(e)
                log.warn(
                    "${displayName} 执行结果不明 requestId={} sessionId={}；等待后端退出，可用本机 --stop 退出",
                    handle.requestId,
                    id,
                )
                handle.onRunEvent(AgentRunEvent(AgentRunEvent.Kind.UNKNOWN))
                server.exited.await()
                failure(AgentResult.Kind.PROTOCOL)
            } finally {
                queueRefresh?.cancelAndJoin()
                interrupt?.cancelAndJoin()
                server.unsubscribe(id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: TransportFailure) {
            failure(AgentResult.Kind.EXECUTION)
        } catch (e: Exception) {
            FatalErrorHandler.rethrowProgrammingError(e)
            log.warn(
                "${displayName} 会话处理异常 requestId={} exceptionType={}",
                handle.requestId,
                e.javaClass.simpleName,
            )
            failure(AgentResult.Kind.PROTOCOL)
        }
    }

    override fun close() = runBlocking {
        val deadline = ShutdownDeadline()
        val tasks =
            mutex.withLock {
                if (closed) {
                    return@runBlocking
                }
                closed = true
                active.keys.forEach { it.requestStop() }
                active.values.toList()
            }
        val current = connectionMutex.withLock { client.also { client = null } }
        current?.close()
        val joinTasksMillis = deadline.remainingMillis()
        if (joinTasksMillis > 0) {
            withTimeoutOrNull(joinTasksMillis) { tasks.joinAll() }
        }
        scope.cancel()
        val joinScopeMillis = deadline.remainingMillis()
        if (joinScopeMillis > 0) {
            withTimeoutOrNull(joinScopeMillis) { scope.coroutineContext.job.join() }
        }
    }
}
