package top.ntutn.agent.bridge

import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import top.ntutn.agent.bridge.backend.AgyAcpRunner
import top.ntutn.agent.bridge.backend.AppServerAgentRunner
import top.ntutn.agent.bridge.backend.DeepSeekHarnessRunner
import top.ntutn.agent.bridge.backend.DoubaoAcpRunner
import top.ntutn.agent.bridge.backend.OpenCodeRunner

sealed class AgentResult {
    abstract val sessionId: String?

    data class Success(
        val text: String,
        override val sessionId: String? = null,
        val images: List<AgentImage> = emptyList(),
        val deliveryIssues: List<ImageIssue> = emptyList(),
    ) : AgentResult()

    data class Failure(
        val kind: Kind,
        val exitCode: Int? = null,
        override val sessionId: String? = null,
        /** 稳定的诊断码，用于分支判定，不直接展示给用户。 */
        val diagnostic: String? = null,
        /** 后端原始错误详情，仅进日志，不直接展示给用户。 */
        val detail: String? = null,
        /** 失败前已经产出的内容，用于告知用户已完成的部分。 */
        val partialAnswer: String? = null,
    ) : AgentResult()

    enum class Kind {
        START,
        EXECUTION,
        EMPTY,
        PROTOCOL,
        STORAGE,
        SESSION_MISSING,
        STOPPED,
    }
}

class AgentRunHandle(val requestId: String = UUID.randomUUID().toString()) {
    internal var onStopping: () -> Unit = {}
    internal var onProgress: (AgentProgress) -> Unit = {}
    internal var onRunEvent: (AgentRunEvent) -> Unit = {}
    internal var onSubmitted: suspend (String) -> Unit = {}
    internal var onSubmitting: suspend () -> Unit = {}
    internal var onNotSubmitted: suspend () -> Unit = {}
    internal var sessionCommitting = false
    @Volatile internal var runMeta: RunMeta? = null
    /** 本轮模型覆盖；由档位路由在投递前写入，只有 app-server 后端消费。 */
    @Volatile internal var modelOverride: String? = null
    /** 中断发生时是否仍在排队，用于排队中 /stop 的降档判定。 */
    @Volatile internal var queuedAtStop = false
    internal var controlJob: Job? = null
    internal val stop = CompletableDeferred<Unit>()
    internal val threadId = CompletableDeferred<String>()
    internal val turnId = CompletableDeferred<String>()

    fun requestStop() {
        if (stop.complete(Unit)) {
            onStopping()
        }
    }

    val stopRequested: Boolean
        get() = stop.isCompleted
}

interface AgentRunner : AutoCloseable {
    val displayName: String
        get() = "Codex"

    suspend fun run(
        prompt: String,
        sessionId: String? = null,
        workspace: Path = Path.of("").toAbsolutePath(),
        sandboxMode: SandboxMode = SandboxMode.READ_ONLY,
        onSession: suspend (String) -> Unit = {},
    ): AgentResult

    // Compatibility for test/custom runners. App-server runners use native turn interruption.
    suspend fun runControlled(
        handle: AgentRunHandle,
        prompt: String,
        sessionId: String?,
        workspace: Path,
        sandboxMode: SandboxMode,
        onSession: suspend (String) -> Unit,
    ): AgentResult = coroutineScope {
        val task = async {
            if (handle.stopRequested) {
                AgentResult.Failure(AgentResult.Kind.STOPPED, sessionId = sessionId)
            } else {
                run(prompt, sessionId, workspace, sandboxMode, onSession)
            }
        }
        select {
            task.onAwait { it }
            handle.stop.onAwait {
                task.cancelAndJoin()
                AgentResult.Failure(AgentResult.Kind.STOPPED, sessionId = sessionId)
            }
        }
    }
}

/** Runtime-owned backends expose startup and health independently of individual chats. */
interface ManagedAgentRunner : AgentRunner {
    fun checkAvailable()

    suspend fun healthy(): Boolean
}

fun createAgentRunner(
    backend: BackendSpec,
    sandboxMode: SandboxMode,
    traexQueueStatus: Boolean = true,
    deepseekProvider: String = "deepseek-official",
    deepseekModel: String = "deepseek-v4-flash",
    deepseekCodexEnabled: Boolean = false,
    deepseekCodexModel: String = "gpt-6-astra",
    agyModel: String = "",
    agyThoughtLevel: String = "",
): ManagedAgentRunner =
    when (backend.id) {
        BackendId.AGY -> {
            AgyAcpRunner(backend, sandboxMode, agyModel, agyThoughtLevel)
        }
        BackendId.OPENCODE -> {
            OpenCodeRunner(backend, sandboxMode)
        }
        BackendId.DOUBAO -> {
            DoubaoAcpRunner(backend, sandboxMode)
        }
        BackendId.DEEPSEEK -> {
            DeepSeekHarnessRunner(
                backend,
                sandboxMode,
                deepseekProvider,
                deepseekModel,
                deepseekCodexEnabled,
                deepseekCodexModel,
            )
        }
        else -> {
            AppServerAgentRunner(backend, queueStatus = traexQueueStatus)
        }
    }
