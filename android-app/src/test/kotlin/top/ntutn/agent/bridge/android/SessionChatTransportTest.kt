package top.ntutn.agent.bridge.android

import java.io.IOException
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test

class SessionChatTransportTest {
    private val origin = checkNotNull(parseServerAddress("https://example.com"))
    private val device = "11111111-1111-1111-1111-111111111111"
    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private val frame = ChatSnapshot(1, "boot", "dev", emptyList(), null)

    private fun credentials(token: Char) =
        LoginResult(
            token.toString().repeat(43),
            SessionInfo("dev", now + 8.hours),
            (token + 1).toString().repeat(43),
            now + 30.days,
            device,
        )

    private inner class Fixture {
        var stored: DeviceSession? = DeviceSession(origin, credentials('a'))
        var rotations = 0
        var failure: IOException? = null
        val api =
            object : AuthTransport {
                override suspend fun login(
                    origin: HttpUrl,
                    username: String,
                    password: String,
                    totp: String,
                    rememberDevice: Boolean,
                ) = credentials('a')

                override suspend fun session(origin: HttpUrl, token: String) =
                    credentials('a').session

                override suspend fun refresh(
                    origin: HttpUrl,
                    token: String,
                    requestId: String,
                ): LoginResult {
                    rotations++
                    failure?.let { throw it }
                    return credentials('c')
                }

                override suspend fun revoke(origin: HttpUrl, token: String) {}
            }
        val manager =
            DeviceSessionManager(
                object : DeviceSessionStore {
                    override suspend fun load() = stored

                    override suspend fun save(session: DeviceSession?) {
                        stored = session
                    }
                },
                api,
            ) {
                now
            }
        var posts = 0
        val reads = mutableListOf<String>()
        var rejectAll = false
        val raw =
            object : ChatTransport {
                override suspend fun snapshot(
                    origin: HttpUrl,
                    token: String,
                    conversationId: String?,
                ): ChatSnapshot {
                    reads.add(token)
                    if (token == "a".repeat(43) || rejectAll) {
                        throw ChatHttpFailure(401)
                    }
                    return frame
                }

                override fun events(origin: HttpUrl, token: String, conversationId: String) = flow {
                    emit(snapshot(origin, token, conversationId))
                }

                override suspend fun create(origin: HttpUrl, token: String, id: String) {
                    posts++
                    throw ChatHttpFailure(401)
                }

                override suspend fun send(
                    origin: HttpUrl,
                    token: String,
                    conversationId: String,
                    requestId: String,
                    prompt: String,
                ) {
                    posts++
                    throw IOException("Response lost")
                }
            }
        val transport = SessionChatTransport(manager, raw)
    }

    @Test
    fun snapshotAndStreamRenewWithoutDiscardingDevice(): Unit = runBlocking {
        for (stream in listOf(false, true)) {
            val fixture = Fixture()
            fixture.manager.restore()
            val result =
                if (stream) {
                    fixture.transport.events(origin, device, "conversation").single()
                } else {
                    fixture.transport.snapshot(origin, device, null)
                }
            assertEquals(frame, result)
            assertEquals(listOf("a".repeat(43), "c".repeat(43)), fixture.reads)
            assertEquals(1, fixture.rotations)
            assertNotNull(fixture.stored)
        }
    }

    @Test
    fun neitherUnauthorizedNorUnknownWritesAreAutomaticallyReplayed(): Unit = runBlocking {
        val fixture = Fixture()
        fixture.manager.restore()
        val failure =
            assertThrows(IOException::class.java) {
                runBlocking { fixture.transport.create(origin, device, "creation") }
            }
        assertFalse(failure is ChatHttpFailure)
        assertEquals(1, fixture.posts)
        assertEquals(1, fixture.rotations)
        assertThrows(IOException::class.java) {
            runBlocking {
                fixture.transport.send(origin, device, "conversation", "request", "prompt")
            }
        }
        assertEquals(2, fixture.posts)
        assertEquals(1, fixture.rotations)
    }

    @Test
    fun persistentAccessRejectionDoesNotLoopOrEraseLogin(): Unit = runBlocking {
        val fixture = Fixture()
        fixture.manager.restore()
        fixture.rejectAll = true
        val failure =
            assertThrows(IOException::class.java) {
                runBlocking { fixture.transport.snapshot(origin, device, null) }
            }
        assertFalse(failure is ChatHttpFailure)
        assertEquals(2, fixture.reads.size)
        assertEquals(1, fixture.rotations)
        assertNotNull(fixture.stored)
    }

    @Test
    fun onlyRevokedRefreshIsReportedAsLoggedOut(): Unit = runBlocking {
        for (code in listOf(401, 409, 429, 503)) {
            val fixture = Fixture()
            fixture.manager.restore()
            fixture.failure = AuthHttpFailure(code, 10)
            val failure =
                assertThrows(ChatHttpFailure::class.java) {
                    runBlocking { fixture.transport.snapshot(origin, device, null) }
                }
            assertEquals(code, failure.status)
            assertEquals(code != 401, fixture.stored != null)
        }
    }
}
