package top.ntutn.agent.bridge.android

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

internal data class DirectoryPickerUiState(
    val open: Boolean = false,
    val initialPath: String = "",
    val currentPath: String = "",
    val parent: String? = null,
    val home: String = "",
    val roots: List<String> = emptyList(),
    val separator: String = "/",
    val truncated: Boolean = false,
    val showHidden: Boolean = false,
    val filter: String = "",
    val entries: List<DirectoryEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val unsupported: Boolean = false,
) {
    val visibleEntries: List<DirectoryEntry>
        get() {
            val query = filter.trim()
            return if (query.isEmpty()) {
                entries
            } else {
                entries.filter { it.name.contains(query, ignoreCase = true) }
            }
        }
}

private class DirectorySession(
    val origin: HttpUrl,
    val token: String,
    val onUnauthorized: () -> Unit,
)

internal class DirectoryPickerController(
    private val scope: CoroutineScope,
    private val transport: DirectoryTransport?,
) {
    private val mutableState = MutableStateFlow(DirectoryPickerUiState())
    val state = mutableState.asStateFlow()
    private var session: DirectorySession? = null
    private var loadingJob: Job? = null
    private var generation = Any()

    fun openSession(origin: HttpUrl, token: String, onUnauthorized: () -> Unit) {
        val previous = session
        if (previous != null && previous.origin == origin && previous.token == token) {
            return
        }
        closeSession()
        session = DirectorySession(origin, token, onUnauthorized)
    }

    fun closeSession() {
        session = null
        cancelLoad()
        mutableState.value = DirectoryPickerUiState()
    }

    fun open(initialPath: String) {
        val trimmed = initialPath.trim()
        mutableState.value =
            DirectoryPickerUiState(
                open = true,
                initialPath = trimmed,
                showHidden = mutableState.value.showHidden,
                loading = true,
            )
        browse(trimmed.ifBlank { null }, clearFilter = true)
    }

    fun close() {
        cancelLoad()
        mutableState.update { it.copy(open = false, loading = false, error = null) }
    }

    fun editFilter(value: String) {
        mutableState.update { it.copy(filter = value) }
    }

    fun navigateToInput() {
        val current = state.value
        val resolved =
            resolveUserInputPath(
                current.filter,
                current.currentPath,
                current.parent,
                current.separator,
            )
        if (resolved.isNotBlank()) {
            browse(resolved, clearFilter = true)
        }
    }

    fun goParent() {
        val parent = state.value.parent ?: return
        browse(parent, clearFilter = true)
    }

    fun goHome() {
        val home = state.value.home.ifBlank { null }
        browse(home, clearFilter = true)
    }

    fun goInitial() {
        val initial = state.value.initialPath.ifBlank { null }
        browse(initial, clearFilter = true)
    }

    fun refresh() {
        val target = state.value.currentPath.ifBlank { state.value.initialPath.ifBlank { null } }
        browse(target, clearFilter = false)
    }

    fun toggleHidden() {
        val next = !state.value.showHidden
        mutableState.update { it.copy(showHidden = next) }
        val target = state.value.currentPath.ifBlank { state.value.initialPath.ifBlank { null } }
        browse(target, clearFilter = false, showHiddenOverride = next)
    }

    fun browse(
        path: String?,
        clearFilter: Boolean = true,
        showHiddenOverride: Boolean? = null,
    ) {
        val activeSession = session
        val client = transport
        if (activeSession == null || client == null) {
            mutableState.update {
                it.copy(loading = false, error = "当前未连接到服务端，无法浏览目录。")
            }
            return
        }
        cancelLoad()
        val requestGeneration = Any()
        generation = requestGeneration
        val showHidden = showHiddenOverride ?: state.value.showHidden
        mutableState.update {
            it.copy(
                loading = true,
                error = null,
                unsupported = false,
                filter =
                    if (clearFilter) {
                        ""
                    } else {
                        it.filter
                    },
            )
        }
        loadingJob =
            scope.launch {
                try {
                    val listing =
                        client.listDirectories(
                            activeSession.origin,
                            activeSession.token,
                            path,
                            showHidden,
                        )
                    if (isCurrent(activeSession, requestGeneration)) {
                        mutableState.update {
                            it.copy(
                                currentPath = listing.path,
                                parent = listing.parent,
                                home = listing.home,
                                roots = listing.roots,
                                separator = listing.separator,
                                truncated = listing.truncated,
                                entries = listing.entries,
                                loading = false,
                                error = null,
                                unsupported = false,
                            )
                        }
                    }
                } catch (error: IOException) {
                    if (!isCurrent(activeSession, requestGeneration)) {
                        return@launch
                    }
                    val http = error as? ChatHttpFailure
                    if (http?.status == 401) {
                        closeSession()
                        activeSession.onUnauthorized()
                        return@launch
                    }
                    val unsupported = http?.status == 404 && http.errorCode == "not_found"
                    val message = describeDirectoryError(error, unsupported)
                    mutableState.update {
                        it.copy(loading = false, error = message, unsupported = unsupported)
                    }
                }
            }
    }

    private fun cancelLoad() {
        generation = Any()
        loadingJob?.cancel()
        loadingJob = null
    }

    private fun isCurrent(expectedSession: DirectorySession, expectedGeneration: Any): Boolean =
        session === expectedSession && generation === expectedGeneration && state.value.open
}

private fun describeDirectoryError(error: IOException, unsupported: Boolean): String {
    if (unsupported) {
        return "当前服务端版本暂不支持目录浏览，请先升级 Bridge 服务，或直接发送 /cd <路径> 切换目录。"
    }
    if (error is ChatPayloadTooLarge) {
        return "目录列表超出手机端读取上限，请直接输入完整路径跳转。"
    }
    val http = error as? ChatHttpFailure
    if (http != null) {
        val serverMessage = http.serverMessage?.takeIf { it.isNotBlank() }
        if (serverMessage != null) {
            return serverMessage
        }
        return when (http.status) {
            403 -> {
                "没有权限读取该目录。"
            }
            404 -> {
                "目录不存在。"
            }
            400 -> {
                "路径格式无效或目标不是目录。"
            }
            429 -> {
                "请求过于频繁，请稍后重试。"
            }
            else -> {
                "无法读取服务端目录（HTTP ${http.status}）。"
            }
        }
    }
    return "无法读取服务端目录，请检查网络后重试。"
}
