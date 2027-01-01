package top.ntutn.agent.bridge.android

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil3.ImageLoader
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class AuthUiState(
    val address: String,
    val session: SessionInfo? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val restoreFailed: Boolean = false,
)

internal class AuthViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = AppPreferencesStore(application.appPreferencesDataStore)
    private val sessions = DeviceSessionManager(EncryptedDeviceSessionStore(application))
    private val transport = SessionChatTransport(sessions)
    private val images =
        BridgeImageLoader(
            application,
            transport,
            onUnauthorized = { viewModelScope.launch { refreshSession() } },
        )
    private val mutableState = MutableStateFlow(AuthUiState(DEFAULT_ADDRESS, busy = true))
    private val mutableImageSession = MutableStateFlow<ChatImageSession?>(null)
    val state = mutableState.asStateFlow()
    val imageSession = mutableImageSession.asStateFlow()
    val imageLoader: ImageLoader
        get() = images.imageLoader
    val chat = ChatController(viewModelScope, File(application.filesDir, "chat"), transport)
    private var foreground = true
    private var renewal: Job? = null
    private var signingOut = false
    private var boundImageScope: Pair<String, String>? = null

    init {
        viewModelScope.launch {
            sessions.session.collect { current ->
                if (current != null && !signingOut) {
                    bind(current)
                } else if (current == null) {
                    chat.closeSession()
                    val hadSession = mutableImageSession.value != null
                    mutableImageSession.value = null
                    boundImageScope = null
                    if (hadSession) {
                        viewModelScope.launch { images.clearCache() }
                    }
                    mutableState.update {
                        it.copy(
                            session = null,
                            message =
                                if (it.session != null && !signingOut) {
                                    "设备登录已失效，请重新登录。"
                                } else {
                                    it.message
                                },
                        )
                    }
                }
            }
        }
        restore()
    }

    private fun restore() {
        mutableState.update { it.copy(busy = true, message = "正在恢复登录…") }
        viewModelScope.launch {
            val savedAddress = preferences.serverAddress.first()
            mutableState.update {
                if (it.session == null) {
                    it.copy(address = savedAddress)
                } else {
                    it
                }
            }
            try {
                sessions.restore()
                sessions.session.value?.let { bind(it) }
                mutableState.update { it.copy(busy = false, restoreFailed = false, message = null) }
                refreshSession()
                scheduleRenewal()
            } catch (_: IOException) {
                mutableState.update {
                    it.copy(
                        busy = false,
                        restoreFailed = true,
                        message = "无法读取本机登录凭据。可重试，或清除本机登录后重新登录。",
                    )
                }
            }
        }
    }

    fun signIn(address: String, username: String, password: String, totp: String): Boolean {
        if (state.value.busy || state.value.restoreFailed || sessions.session.value != null) {
            return false
        }
        val origin = parseServerAddress(address)
        val invalid =
            when {
                origin == null -> {
                    "请输入 HTTPS 服务地址，可包含端口。"
                }
                username.isBlank() || username.toByteArray().size > 256 -> {
                    "请输入有效用户名。"
                }
                password.isEmpty() || password.toByteArray().size > 1_024 -> {
                    "请输入有效密码。"
                }
                totp.length != 6 || totp.any { it !in '0'..'9' } -> {
                    "请输入六位验证码。"
                }
                else -> {
                    null
                }
            }
        if (invalid != null) {
            mutableState.update { it.copy(message = invalid) }
            return false
        }
        val canonicalAddress = checkNotNull(origin).toString().removeSuffix("/")
        mutableState.value = AuthUiState(canonicalAddress, busy = true)
        viewModelScope.launch {
            try {
                preferences.setServerAddress(canonicalAddress)
                sessions.login(origin, username, password, totp)
                bind(checkNotNull(sessions.session.value))
                mutableState.update { it.copy(busy = false, message = null) }
                scheduleRenewal()
            } catch (failure: AuthHttpFailure) {
                val message =
                    when (failure.status) {
                        401 -> {
                            "用户名、密码或验证码错误。"
                        }
                        429 -> {
                            failure.retryAfter?.let { "尝试过于频繁，请在 $it 秒后重试。" } ?: "尝试过于频繁，请稍后重试。"
                        }
                        400 -> {
                            "登录参数无效，或服务尚未升级以支持设备登录。"
                        }
                        else -> {
                            "服务暂时无法登录（HTTP ${failure.status}）。"
                        }
                    }
                mutableState.update { it.copy(busy = false, message = message) }
            } catch (_: IOException) {
                mutableState.update {
                    it.copy(busy = false, message = "无法完成登录或安全保存凭据，请检查网络、服务版本和本机存储。")
                }
            }
        }
        return true
    }

    fun refreshSession() {
        if (state.value.busy) {
            return
        }
        if (state.value.restoreFailed) {
            restore()
            return
        }
        if (sessions.session.value == null) {
            return
        }
        mutableState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try {
                sessions.checkConnection()
                sessions.session.value?.let { bind(it) }
                mutableState.update { it.copy(busy = false, message = null) }
            } catch (_: LoginExpired) {
                mutableState.update { it.copy(busy = false, message = "设备登录已失效，请重新登录。") }
            } catch (failure: IOException) {
                mutableState.update { it.copy(busy = false, message = renewalMessage(failure)) }
            }
        }
    }

    fun signOut() {
        if (state.value.busy) {
            return
        }
        signingOut = true
        renewal?.cancel()
        chat.closeSession()
        mutableImageSession.value = null
        boundImageScope = null
        viewModelScope.launch { images.clearCache() }
        mutableState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try {
                val confirmed = sessions.logout()
                mutableState.value =
                    AuthUiState(
                        state.value.address,
                        message =
                            if (confirmed && !state.value.restoreFailed) {
                                "已退出登录。"
                            } else {
                                "已在本机退出，服务器撤销未确认。"
                            },
                    )
            } catch (_: IOException) {
                mutableState.update { it.copy(busy = false, message = "无法清除本机登录凭据，请重试退出。") }
                sessions.session.value?.let { bind(it) }
            } finally {
                signingOut = false
                scheduleRenewal()
            }
        }
    }

    fun setForeground(value: Boolean) {
        foreground = value
        chat.setForeground(value)
        if (value) {
            refreshSession()
            scheduleRenewal()
        } else {
            renewal?.cancel()
        }
    }

    private fun scheduleRenewal() {
        renewal?.cancel()
        if (!foreground || sessions.session.value == null) {
            return
        }
        renewal =
            viewModelScope.launch {
                while (foreground) {
                    delay(60_000)
                    val current = sessions.session.value ?: break
                    if (signingOut) {
                        break
                    }
                    try {
                        sessions.access(current.origin, checkNotNull(current.login.deviceId))
                    } catch (_: LoginExpired) {
                        break
                    } catch (failure: IOException) {
                        mutableState.update { it.copy(message = renewalMessage(failure)) }
                    }
                }
            }
    }

    private fun bind(current: DeviceSession) {
        val deviceId = checkNotNull(current.login.deviceId)
        val scopeKey = current.origin.toString() to current.login.session.environment
        if (boundImageScope != null && boundImageScope != scopeKey) {
            viewModelScope.launch { images.clearCache() }
        }
        boundImageScope = scopeKey
        mutableImageSession.value =
            ChatImageSession(current.origin, current.login.session.environment, deviceId)
        mutableState.update {
            it.copy(
                address = current.origin.toString().removeSuffix("/"),
                session = current.login.session,
            )
        }
        chat.openSession(
            current.origin,
            deviceId,
            current.login.session.environment,
        ) {
            refreshSession()
        }
    }

    override fun onCleared() {
        images.shutdown()
        super.onCleared()
    }

    private fun renewalMessage(failure: IOException): String =
        when ((failure as? AuthHttpFailure)?.status) {
            409 -> {
                "续期状态发生冲突，登录凭据已保留。请重试；持续失败时可退出后重新登录。"
            }
            429 -> {
                "续期请求过于频繁，将稍后重试，登录凭据已保留。"
            }
            else -> {
                "暂时无法确认连接或续期，登录凭据已保留。请检查网络后刷新。"
            }
        }
}
