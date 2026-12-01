package top.ntutn.agent.bridge.android

import java.io.IOException
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test

class DeviceSessionManagerTest {
    private val origin = checkNotNull(parseServerAddress("https://example.com"))
    private val device = "11111111-1111-1111-1111-111111111111"
    private var now = Instant.parse("2026-12-01T00:00:00Z")

    private fun result(
        token: Char = 'a',
        expires: Instant = now + 8.hours,
        environment: String = "dev",
    ) =
        LoginResult(
            token.toString().repeat(43),
            SessionInfo(environment, expires),
            (token + 1).toString().repeat(43),
            now + 30.days,
            device,
        )

    private class MemoryStore : DeviceSessionStore {
        var bytes: ByteArray? = null
        var failWrite: ((DeviceSession?) -> Boolean)? = null

        override suspend fun load() = bytes?.let(DeviceSessionCodec::decode)

        override suspend fun save(session: DeviceSession?) {
            if (failWrite?.invoke(session) == true) {
                throw IOException("Disk unavailable")
            }
            bytes = session?.let(DeviceSessionCodec::encode)
        }
    }

    private inner class Api : AuthTransport {
        var logins = 0
        var refreshes = 0
        var onRefresh: suspend (String, String) -> LoginResult = { _, _ -> result('c') }
        var onRevoke: suspend () -> Unit = {}

        override suspend fun login(
            origin: HttpUrl,
            username: String,
            password: String,
            totp: String,
            rememberDevice: Boolean,
        ): LoginResult {
            assertTrue(rememberDevice)
            logins++
            return result()
        }

        override suspend fun session(origin: HttpUrl, token: String) = result().session

        override suspend fun refresh(
            origin: HttpUrl,
            token: String,
            requestId: String,
        ): LoginResult {
            refreshes++
            return onRefresh(token, requestId)
        }

        override suspend fun revoke(origin: HttpUrl, token: String) {
            onRevoke()
        }
    }

    @Test
    fun restoresWithoutNetworkAndRenewsAfterAccessExpiry(): Unit = runBlocking {
        val store = MemoryStore()
        val api = Api()
        val first = DeviceSessionManager(store, api) { now }
        first.login(origin, "u", "p", "123456")
        val restarted = DeviceSessionManager(store, api) { now }
        restarted.restore()
        assertEquals("a".repeat(43), restarted.access(origin, device))
        assertEquals(0, api.refreshes)
        now += 9.hours
        assertEquals("c".repeat(43), restarted.access(origin, device))
        assertEquals(1, api.refreshes)
        assertEquals(1, api.logins)
        assertNull(store.load()!!.pendingRequestId)
    }

    @Test
    fun lostResponseRecoversSameRequestAfterRestartThenRenewsExpiredReplay(): Unit = runBlocking {
        val store = MemoryStore()
        val api = Api()
        store.save(DeviceSession(origin, result(expires = now)))
        var request: String? = null
        val response = result('c')
        api.onRefresh = { token, id ->
            assertEquals(store.load()!!.pendingRequestId, id)
            request = id
            assertEquals("b".repeat(43), token)
            throw IOException("Lost response")
        }
        val first = DeviceSessionManager(store, api) { now }
        first.restore()
        assertThrows(IOException::class.java) { runBlocking { first.access(origin, device) } }
        now += 9.hours
        val restarted = DeviceSessionManager(store, api) { now }
        restarted.restore()
        api.onRefresh = { token, id ->
            if (token == "b".repeat(43)) {
                assertEquals(request, id)
                response
            } else {
                assertEquals("d".repeat(43), token)
                assertNotEquals(request, id)
                assertEquals("c".repeat(43), store.load()!!.login.token)
                result('e')
            }
        }
        assertEquals("e".repeat(43), restarted.access(origin, device))
        assertEquals(3, api.refreshes)
    }

    @Test
    fun concurrentUnauthorizedRequestsShareOneRotation(): Unit = runBlocking {
        val store = MemoryStore()
        val api = Api()
        store.save(DeviceSession(origin, result()))
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        api.onRefresh = { _, _ ->
            entered.complete(Unit)
            proceed.await()
            result('c')
        }
        val manager = DeviceSessionManager(store, api) { now }
        manager.restore()
        val calls = (1..12).map { async { manager.access(origin, device, "a".repeat(43)) } }
        entered.await()
        proceed.complete(Unit)
        assertEquals(setOf("c".repeat(43)), calls.awaitAll().toSet())
        assertEquals(1, api.refreshes)
    }

    @Test
    fun transientFailuresRetainRecoveryAndHonorRetryAfter(): Unit = runBlocking {
        for (status in listOf(409, 429, 503)) {
            val store = MemoryStore()
            val api = Api()
            store.save(DeviceSession(origin, result(expires = now)))
            api.onRefresh = { _, _ -> throw AuthHttpFailure(status, 17) }
            val manager = DeviceSessionManager(store, api) { now }
            manager.restore()
            repeat(2) {
                assertThrows(AuthHttpFailure::class.java) {
                    runBlocking { manager.access(origin, device) }
                }
            }
            assertEquals(1, api.refreshes)
            assertNotNull(manager.session.value)
            val pending = store.load()!!.pendingRequestId
            now += 18.seconds
            api.onRefresh = { _, id ->
                assertEquals(pending, id)
                result('c')
            }
            assertEquals("c".repeat(43), manager.access(origin, device))
        }
    }

    @Test
    fun onlyRefreshUnauthorizedClearsCredentials(): Unit = runBlocking {
        val store = MemoryStore()
        val api = Api()
        store.save(DeviceSession(origin, result(expires = now)))
        api.onRefresh = { _, _ -> throw AuthHttpFailure(401, null) }
        val manager = DeviceSessionManager(store, api) { now }
        manager.restore()
        assertThrows(LoginExpired::class.java) { runBlocking { manager.access(origin, device) } }
        assertNull(manager.session.value)
        assertNull(store.load())
    }

    @Test
    fun diskFailureBeforeAndAfterRotationKeepsRecoverableState(): Unit = runBlocking {
        val store = MemoryStore()
        val api = Api()
        store.save(DeviceSession(origin, result(expires = now)))
        val manager = DeviceSessionManager(store, api) { now }
        manager.restore()
        store.failWrite = { true }
        assertThrows(IOException::class.java) { runBlocking { manager.access(origin, device) } }
        assertEquals(0, api.refreshes)
        store.failWrite = { it?.pendingRequestId == null }
        assertThrows(IOException::class.java) { runBlocking { manager.access(origin, device) } }
        val pending = store.load()!!.pendingRequestId
        assertNotNull(pending)
        assertEquals("a".repeat(43), manager.session.value!!.login.token)
        store.failWrite = null
        api.onRefresh = { _, id ->
            assertEquals(pending, id)
            result('c')
        }
        assertEquals("c".repeat(43), manager.access(origin, device))
    }

    @Test
    fun cancelledRefreshLeavesRequestForNextProcess(): Unit = runBlocking {
        val store = MemoryStore()
        val api = Api()
        store.save(DeviceSession(origin, result(expires = now)))
        val entered = CompletableDeferred<String>()
        api.onRefresh = { _, id ->
            entered.complete(id)
            awaitCancellation()
        }
        val manager = DeviceSessionManager(store, api) { now }
        manager.restore()
        val call = launch { manager.access(origin, device) }
        val id = entered.await()
        call.cancelAndJoin()
        assertEquals(id, store.load()!!.pendingRequestId)
        val restarted = DeviceSessionManager(store, api) { now }
        restarted.restore()
        api.onRefresh = { _, request ->
            assertEquals(id, request)
            result('c')
        }
        assertEquals("c".repeat(43), restarted.access(origin, device))
    }

    @Test
    fun logoutIsDurableBeforeNetworkAndFailedLocalLogoutRetainsSession(): Unit = runBlocking {
        val store = MemoryStore()
        val api = Api()
        store.save(DeviceSession(origin, result()))
        val manager = DeviceSessionManager(store, api) { now }
        manager.restore()
        store.failWrite = { true }
        assertThrows(IOException::class.java) { runBlocking { manager.logout() } }
        assertNotNull(manager.session.value)
        store.failWrite = null
        api.onRevoke = {
            assertNull(store.load())
            throw IOException("Offline")
        }
        assertFalse(manager.logout())
        val restarted = DeviceSessionManager(store, api) { now }
        restarted.restore()
        assertNull(restarted.session.value)
    }

    @Test
    fun refusesDifferentOriginDeviceAndEnvironmentWithoutLosingRecovery(): Unit = runBlocking {
        val store = MemoryStore()
        val api = Api()
        store.save(DeviceSession(origin, result(expires = now)))
        val manager = DeviceSessionManager(store, api) { now }
        manager.restore()
        assertThrows(LoginExpired::class.java) {
            runBlocking {
                manager.access(checkNotNull(parseServerAddress("https://other.example")), device)
            }
        }
        assertThrows(LoginExpired::class.java) {
            runBlocking { manager.access(origin, "different-device") }
        }
        assertEquals(0, api.refreshes)
        api.onRefresh = { _, _ -> result('c', environment = "prod") }
        assertThrows(IOException::class.java) { runBlocking { manager.access(origin, device) } }
        assertEquals("dev", store.load()!!.login.session.environment)
        assertNotNull(store.load()!!.pendingRequestId)
    }
}
