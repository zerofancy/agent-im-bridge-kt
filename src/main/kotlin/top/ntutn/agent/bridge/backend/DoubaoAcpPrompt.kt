package top.ntutn.agent.bridge.backend

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import top.ntutn.agent.bridge.*

internal suspend fun doubaoPersist(action: suspend () -> Unit) {
    try {
        action()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        FatalErrorHandler.rethrowProgrammingError(error)
        throw DoubaoStorageFailure()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun doubaoPrompt(
    server: DoubaoAcpClient,
    runtime: DoubaoAcpRuntime,
    handle: AgentRunHandle,
    logicalId: String,
    id: String,
    text: String,
): AgentResult = coroutineScope {
    val updates = server.subscribe(id)
    val events = DoubaoAcpEvents(logicalId, handle)
    var submitted = false
    var storageFailed = false
    suspend fun accepted() {
        if (!submitted) {
            submitted = true
            handle.turnId.complete(handle.requestId)
            try {
                withContext(NonCancellable) { doubaoPersist { handle.onSubmitted(logicalId) } }
            } catch (_: DoubaoStorageFailure) {
                storageFailed = true
                handle.requestStop()
            }
        }
    }
    suspend fun consume(update: JsonObject) {
        if (events.accept(update)) {
            accepted()
        }
        if (update.string("sessionUpdate") == "config_option_update") {
            runtime.opened(logicalId)?.let { cached ->
                cached.add("configOptions", update["configOptions"])
                runtime.remember(logicalId, cached)
            }
        }
    }
    try {
        doubaoPersist { handle.onSubmitting() }
        if (handle.stopRequested) {
            withContext(NonCancellable) { doubaoPersist { handle.onNotSubmitted() } }
            return@coroutineScope AgentResult.Failure(
                AgentResult.Kind.STOPPED,
                sessionId = logicalId,
            )
        }
        handle.onRunEvent(
            AgentRunEvent(AgentRunEvent.Kind.START, threadId = logicalId, turnId = handle.requestId)
        )
        val response =
            async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    Result.success(
                        server.request(
                            "session/prompt",
                            json(
                                "sessionId" to id,
                                "prompt" to
                                    JsonArray().apply {
                                        add(json("type" to "text", "text" to text))
                                    },
                            ),
                        )
                    )
                } catch (error: IOException) {
                    Result.failure(error)
                }
            }
        var nextCancel = 0L
        while (!response.isCompleted) {
            if (handle.stopRequested && System.nanoTime() >= nextCancel) {
                nextCancel = System.nanoTime() + 250_000_000L
                try {
                    server.notify("session/cancel", json("sessionId" to id))
                } catch (_: DoubaoTransportFailure) {
                    // The original response remains uncertain until this process exits.
                }
            }
            select<Unit> {
                updates.onReceiveCatching { it.getOrNull()?.let { update -> consume(update) } }
                response.onAwait {}
                onTimeout(50) {}
            }
        }
        while (true) {
            val update = updates.tryReceive().getOrNull() ?: break
            consume(update)
        }
        val outcome = response.await()
        val failure = outcome.exceptionOrNull()
        if (failure != null) {
            if (
                failure is DoubaoNotSent ||
                    failure is DoubaoRpcFailure && !failure.uncertain && !submitted
            ) {
                withContext(NonCancellable) { doubaoPersist { handle.onNotSubmitted() } }
            }
            throw failure
        }
        val reason = outcome.getOrThrow().string("stopReason")
        if (reason == "end_turn" || reason == "max_tokens") {
            accepted()
        }
        if (storageFailed) {
            throw DoubaoStorageFailure()
        }
        events.result(reason)
    } finally {
        withContext(NonCancellable) { server.unsubscribe(id) }
    }
}
