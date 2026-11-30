package top.ntutn.agent.bridge.backend

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.nio.file.Path
import kotlinx.coroutines.*
import top.ntutn.agent.bridge.*

internal class DoubaoAcpSessions(
    private val runtime: DoubaoAcpRuntime,
    private val registry: DoubaoSessionRegistry,
) {
    suspend fun inspect(id: String): SessionDescriptor {
        if (!validDoubaoSessionId(id)) {
            throw SessionControlException("Doubao Session ID 格式无效，当前会话未变。")
        }
        val workspace =
            registry.workspace(id)
                ?: throw SessionControlException("该 Doubao 会话未由 Bridge 登记，无法安全恢复。")
        return SessionDescriptor(id, sessionWorkspace(workspace), active = false, origin = "bridge")
    }

    /** Preserve the legacy external ID while resolving its verified ACP alias for transport. */
    private suspend fun resolve(server: DoubaoAcpClient, id: String, workspace: Path): String {
        if (!id.matches(Regex("\\d{8,}"))) {
            return id
        }
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        val target = "conversation-$id"
        do {
            val page =
                server.request(
                    "session/list",
                    json("cwd" to workspace.toString(), "cursor" to cursor),
                    onLateFailure = { settleFailure(server, it) },
                    awaitSettlement = true,
                )
            val found =
                page["sessions"]
                    ?.arrayOrNull()
                    ?.mapNotNull { it.objectOrNull() }
                    ?.firstOrNull {
                        it.string("sessionId") == target && it.string("cwd") == workspace.toString()
                    }
            if (found != null) {
                return target
            }
            cursor = page.string("nextCursor")
            if (cursor != null && !seen.add(cursor)) {
                throw DoubaoProtocolFailure()
            }
        } while (cursor != null)
        throw DoubaoLegacySessionUnavailable()
    }

    suspend fun open(
        server: DoubaoAcpClient,
        id: String?,
        workspace: Path,
    ): Pair<String, JsonObject> {
        if (id != null) {
            val descriptor = inspect(id)
            if (canonicalDirectory(descriptor.workspace) != workspace) {
                throw SessionControlException("目标会话工作目录不同，当前绑定未变。")
            }
            val cached = runtime.opened(id)
            if (cached != null) {
                return cached.string("acpId")!! to cached
            }
            val target = resolve(server, id, workspace)
            suspend fun remember(value: JsonObject) {
                value.addProperty("acpId", target)
                checkDirectory(value, workspace)
                runtime.remember(id, value)
            }
            val value =
                server.request(
                    "session/load",
                    parameters(workspace, target),
                    onLateFailure = { settleFailure(server, it) },
                    onLateResponse = { remember(it) },
                    awaitSettlement = true,
                )
            withContext(NonCancellable) { remember(value) }
            return target to value
        }
        val value = server.request("session/new", parameters(workspace))
        val next =
            value.string("sessionId")?.takeIf(::validDoubaoSessionId)
                ?: throw DoubaoProtocolFailure()
        checkDirectory(value, workspace)
        value.addProperty("acpId", next)
        runtime.remember(next, value)
        doubaoPersist { registry.recordAcp(next, workspace) }
        return next to value
    }

    private suspend fun settleFailure(server: DoubaoAcpClient, error: java.io.IOException) {
        if (error is DoubaoTransportFailure || (error is DoubaoRpcFailure && error.uncertain)) {
            server.exited.await()
        }
    }

    private fun checkDirectory(value: JsonObject, workspace: Path) {
        if (value.objectValue("_meta")?.string("cwd") != workspace.toString()) {
            throw DoubaoProtocolFailure()
        }
    }

    private fun parameters(workspace: Path, id: String? = null) =
        json("cwd" to workspace.toString(), "mcpServers" to JsonArray(), "sessionId" to id)
}
