package top.ntutn.agent.bridge.android

import java.io.IOException
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

/** Deliberately not a data class: credentials must never appear in generated toString output. */
internal class DeviceSession(
    val origin: HttpUrl,
    val login: LoginResult,
    val pendingRequestId: String? = null,
)

internal interface DeviceSessionStore {
    suspend fun load(): DeviceSession?

    suspend fun save(session: DeviceSession?)
}

internal class LoginExpired : IOException("Device login expired")

/** One owner serializes rotation and persists its recovery record before any network request. */
internal class DeviceSessionManager(
    private val store: DeviceSessionStore,
    private val client: AuthTransport = AuthClient(),
    private val now: () -> Instant = { Clock.System.now() },
) {
    private val mutex = Mutex()
    private val mutableSession = MutableStateFlow<DeviceSession?>(null)
    val session = mutableSession.asStateFlow()
    private var retryAt: Instant? = null
    private var retryFailure: IOException? = null

    suspend fun restore() = mutex.withLock { mutableSession.value = store.load() }

    suspend fun login(origin: HttpUrl, username: String, password: String, totp: String) =
        mutex.withLock {
            check(mutableSession.value == null)
            val result = client.login(origin, username, password, totp, rememberDevice = true)
            requireDevice(result)
            commit(DeviceSession(origin, result))
        }

    suspend fun access(origin: HttpUrl, deviceId: String, rejectedToken: String? = null): String =
        mutex.withLock {
            var current = requireSession(origin, deviceId)
            val needsRefresh =
                current.pendingRequestId != null ||
                    current.login.session.expiresAt <= now() + 1.minutes ||
                    current.login.token == rejectedToken
            if (needsRefresh) {
                retryAt?.let {
                    if (now() < it) {
                        throw checkNotNull(retryFailure)
                    }
                }
                current = rotate(current)
                // A recovered response can contain an expired access token. Persist it first,
                // then start a new logical rotation with the returned refresh credential.
                if (current.login.session.expiresAt <= now()) {
                    current = rotate(current)
                }
            }
            if (current.login.session.expiresAt <= now()) {
                throw IOException("Server returned expired access token")
            }
            current.login.token
        }

    suspend fun checkConnection() {
        val current = session.value ?: return
        val deviceId = checkNotNull(current.login.deviceId)
        var token = access(current.origin, deviceId)
        val details =
            try {
                client.session(current.origin, token)
            } catch (failure: AuthHttpFailure) {
                if (failure.status != 401) {
                    throw failure
                }
                token = access(current.origin, deviceId, token)
                client.session(current.origin, token)
            }
        if (details.environment != current.login.session.environment) {
            throw IOException("Server environment changed")
        }
    }

    /** Forget locally before contacting the server, so process death cannot resurrect logout. */
    suspend fun logout(): Boolean {
        val previous =
            mutex.withLock {
                val old = session.value
                commit(null)
                old
            } ?: return true
        return try {
            client.revoke(previous.origin, checkNotNull(previous.login.refreshToken))
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun requireSession(origin: HttpUrl, deviceId: String): DeviceSession {
        val current = session.value ?: throw LoginExpired()
        if (current.origin != origin || current.login.deviceId != deviceId) {
            throw LoginExpired()
        }
        return current
    }

    private suspend fun rotate(current: DeviceSession): DeviceSession {
        val pending =
            current.pendingRequestId?.let { current }
                ?: DeviceSession(current.origin, current.login, UUID.randomUUID().toString()).also {
                    commit(it)
                }
        val result =
            try {
                client.refresh(
                    pending.origin,
                    checkNotNull(pending.login.refreshToken),
                    checkNotNull(pending.pendingRequestId),
                )
            } catch (failure: AuthHttpFailure) {
                if (failure.status == 401) {
                    commit(null)
                    throw LoginExpired()
                }
                deferRetry(failure)
                throw failure
            } catch (failure: IOException) {
                deferRetry(failure)
                throw failure
            }
        requireDevice(result)
        if (
            result.deviceId != pending.login.deviceId ||
                result.session.environment != pending.login.session.environment
        ) {
            throw IOException("Device identity changed")
        }
        val next = DeviceSession(pending.origin, result)
        commit(next)
        return next
    }

    private fun deferRetry(failure: IOException) {
        val seconds = (failure as? AuthHttpFailure)?.retryAfter?.toLong() ?: 5L
        retryAt = now() + seconds.seconds
        retryFailure = failure
    }

    private suspend fun commit(next: DeviceSession?) =
        withContext(NonCancellable) {
            store.save(next)
            mutableSession.value = next
            retryAt = null
            retryFailure = null
        }

    private fun requireDevice(result: LoginResult) {
        if (
            result.refreshToken == null ||
                result.refreshExpiresAt == null ||
                result.deviceId == null
        ) {
            throw IOException("Server does not support device login")
        }
    }
}
