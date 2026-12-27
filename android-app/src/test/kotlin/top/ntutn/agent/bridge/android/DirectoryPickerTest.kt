package top.ntutn.agent.bridge.android

import java.io.IOException
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DirectoryPickerTest {
    @get:Rule val temporary = TemporaryFolder()

    private val certificate =
        HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val serverCertificates =
        HandshakeCertificates.Builder().heldCertificate(certificate).build()
    private val clientCertificates =
        HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    private val http =
        OkHttpClient.Builder()
            .sslSocketFactory(
                clientCertificates.sslSocketFactory(),
                clientCertificates.trustManager,
            )
            .build()
    private val client = ChatClient(http)
    private val origin = "https://bridge.example/".toHttpUrl()

    @Test
    fun buildsBreadcrumbsForUnixWindowsAndUncPaths() {
        assertEquals(listOf(PathBreadcrumb("/", "/")), pathBreadcrumbs("/", "/"))
        assertEquals(
            listOf(
                PathBreadcrumb("/", "/"),
                PathBreadcrumb("home", "/home"),
                PathBreadcrumb("zero", "/home/zero"),
                PathBreadcrumb("Project", "/home/zero/Project"),
            ),
            pathBreadcrumbs("/home/zero/Project", "/"),
        )
        assertEquals(
            listOf(PathBreadcrumb("C:\\", "C:\\")),
            pathBreadcrumbs("C:\\", "\\"),
        )
        assertEquals(
            listOf(
                PathBreadcrumb("C:\\", "C:\\"),
                PathBreadcrumb("Users", "C:\\Users"),
                PathBreadcrumb("zero", "C:\\Users\\zero"),
            ),
            pathBreadcrumbs("C:\\Users\\zero", "\\"),
        )
        assertEquals(
            listOf(
                PathBreadcrumb("\\\\srv\\share", "\\\\srv\\share"),
                PathBreadcrumb("repo", "\\\\srv\\share\\repo"),
            ),
            pathBreadcrumbs("\\\\srv\\share\\repo", "\\"),
        )
    }

    @Test
    fun resolvesUserInputPathsAndFormatsCdCommandsSafely() {
        assertEquals(
            "/home/zero/Project/sub",
            resolveUserInputPath("sub", "/home/zero/Project", "/home/zero", "/"),
        )
        assertEquals(
            "/home/zero",
            resolveUserInputPath("..", "/home/zero/Project", "/home/zero", "/"),
        )
        assertEquals("~/docs", resolveUserInputPath("~/docs", "/home/zero/Project", "/home/zero", "/"))
        assertEquals("/var/log", resolveUserInputPath("/var/log", "/home/zero/Project", "/home/zero", "/"))
        assertEquals("D:\\", resolveUserInputPath("D:", "C:\\Users", "C:\\", "\\"))

        assertEquals("/cd /home/zero/my project", formatCdCommand("/home/zero/my project"))
        assertEquals("/cd \"/tmp/trailing \"", formatCdCommand("/tmp/trailing "))
        assertEquals("/cd '/tmp/has \"quote\" '", formatCdCommand("/tmp/has \"quote\" "))
    }

    @Test
    fun chatClientListsDirectoriesAndParsesStructuredErrors() {
        httpsServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(
                        """{
                          "path": "/home/zero/c++ 目录",
                          "parent": "/home/zero",
                          "home": "/home/zero",
                          "roots": ["/"],
                          "separator": "/",
                          "truncated": false,
                          "entries": [
                            {"name": "app", "path": "/home/zero/c++ 目录/app", "readable": true, "hidden": false},
                            {"name": ".git", "path": "/home/zero/c++ 目录/.git", "readable": true, "hidden": true}
                          ]
                        }"""
                    )
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(404)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody("""{"error":"directory_not_found","message":"目录不存在。"}""")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(404)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody("""{"error":"not_found"}""")
            )

            val serverOrigin = server.url("/")
            val listing = runBlocking {
                client.listDirectories(serverOrigin, TOKEN, "/home/zero/c++ 目录", showHidden = true)
            }
            assertEquals("/home/zero/c++ 目录", listing.path)
            assertEquals("/home/zero", listing.parent)
            assertEquals("/home/zero", listing.home)
            assertEquals(listOf("/"), listing.roots)
            assertFalse(listing.truncated)
            assertEquals(2, listing.entries.size)
            assertEquals(".git", listing.entries[1].name)
            assertTrue(listing.entries[1].hidden)

            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("Bearer $TOKEN", request.getHeader("Authorization"))
            assertEquals("/home/zero/c++ 目录", request.requestUrl?.queryParameter("path"))
            assertEquals("true", request.requestUrl?.queryParameter("showHidden"))

            val missing =
                assertThrows(ChatHttpFailure::class.java) {
                    runBlocking { client.listDirectories(serverOrigin, TOKEN, "/missing") }
                }
            assertEquals(404, missing.status)
            assertEquals("directory_not_found", missing.errorCode)
            assertEquals("目录不存在。", missing.serverMessage)

            val unsupported =
                assertThrows(ChatHttpFailure::class.java) {
                    runBlocking { client.listDirectories(serverOrigin, TOKEN, "/any") }
                }
            assertEquals(404, unsupported.status)
            assertEquals("not_found", unsupported.errorCode)
            assertNull(unsupported.serverMessage)
        }
    }

    @Test
    fun sessionTransportRenewsExpiredTokenForDirectoryListing() = runBlocking {
        val now = Instant.parse("2026-12-01T00:00:00Z")
        val device = "11111111-1111-1111-1111-111111111111"
        val firstToken = "a".repeat(43)
        val secondToken = "c".repeat(43)
        val initialCreds =
            LoginResult(
                firstToken,
                SessionInfo("dev", now + 8.hours),
                "b".repeat(43),
                now + 30.days,
                device,
            )
        val renewedCreds =
            LoginResult(
                secondToken,
                SessionInfo("dev", now + 8.hours),
                "d".repeat(43),
                now + 30.days,
                device,
            )
        var stored: DeviceSession? = DeviceSession(origin, initialCreds)
        val manager =
            DeviceSessionManager(
                object : DeviceSessionStore {
                    override suspend fun load() = stored

                    override suspend fun save(session: DeviceSession?) {
                        stored = session
                    }
                },
                object : AuthTransport {
                    override suspend fun login(
                        origin: HttpUrl,
                        username: String,
                        password: String,
                        totp: String,
                        rememberDevice: Boolean,
                    ) = initialCreds

                    override suspend fun session(origin: HttpUrl, token: String) =
                        initialCreds.session

                    override suspend fun refresh(
                        origin: HttpUrl,
                        token: String,
                        requestId: String,
                    ) = renewedCreds

                    override suspend fun revoke(origin: HttpUrl, token: String) {}
                },
            ) {
                now
            }
        manager.restore()

        val seenTokens = mutableListOf<String>()
        val expected = sampleListing("/home/zero")
        val raw =
            object : ChatTransport, DirectoryTransport {
                override suspend fun snapshot(origin: HttpUrl, token: String, conversationId: String?) =
                    error("unused")

                override fun events(origin: HttpUrl, token: String, conversationId: String) =
                    error("unused")

                override suspend fun create(origin: HttpUrl, token: String, id: String) =
                    error("unused")

                override suspend fun send(
                    origin: HttpUrl,
                    token: String,
                    conversationId: String,
                    requestId: String,
                    prompt: String,
                ) = error("unused")

                override suspend fun listDirectories(
                    origin: HttpUrl,
                    token: String,
                    path: String?,
                    showHidden: Boolean,
                ): DirectoryListing {
                    seenTokens.add(token)
                    if (token == firstToken) {
                        throw ChatHttpFailure(401)
                    }
                    return expected
                }
            }
        val transport = SessionChatTransport(manager, raw)
        assertEquals(expected, transport.listDirectories(origin, device, "/home/zero"))
        assertEquals(listOf(firstToken, secondToken), seenTokens)
    }

    @Test
    fun controllerCancelsStaleLoadsClassifiesUnsupportedAndHandlesNavigation() = runBlocking {
        val lifecycle = SupervisorJob(coroutineContext.job)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val requests = mutableListOf<Pair<String?, Boolean>>()
        val transport =
            object : DirectoryTransport {
                override suspend fun listDirectories(
                    origin: HttpUrl,
                    token: String,
                    path: String?,
                    showHidden: Boolean,
                ): DirectoryListing {
                    requests.add(path to showHidden)
                    return when (path) {
                        "/slow" -> {
                            firstStarted.complete(Unit)
                            releaseFirst.await()
                            sampleListing("/slow")
                        }
                        "/old-server" -> {
                            throw ChatHttpFailure(404, errorCode = "not_found")
                        }
                        else -> {
                            sampleListing(path ?: "/home/zero", showHidden)
                        }
                    }
                }
            }
        val controller =
            DirectoryPickerController(CoroutineScope(coroutineContext + lifecycle), transport)
        try {
            controller.openSession(origin, TOKEN) {}
            controller.open("/slow")
            withTimeout(5_000) { firstStarted.await() }
            controller.browse("/fast")
            val fast = withTimeout(5_000) { controller.state.first { !it.loading && it.currentPath == "/fast" } }
            releaseFirst.complete(Unit)
            assertEquals("/fast", fast.currentPath)

            controller.toggleHidden()
            withTimeout(5_000) { controller.state.first { !it.loading && it.showHidden } }
            assertEquals("/fast" to true, requests.last())

            controller.browse("/old-server")
            val oldServer = withTimeout(5_000) { controller.state.first { !it.loading && it.error != null } }
            assertTrue(oldServer.unsupported)
            assertTrue(oldServer.error.orEmpty().contains("升级 Bridge 服务"))
        } finally {
            lifecycle.cancelAndJoin()
        }
    }

    @Test
    fun chatControllerChangeDirectorySubmitsCdWithoutClearingDraft() = runBlocking {
        val conversationId = "4f679248-29ee-47a4-a08f-a81ca39cf645"
        val execution = ChatExecution("空闲", 0)
        val posts = mutableListOf<ChatSubmission>()
        val transport =
            object : ChatTransport {
                override suspend fun snapshot(origin: HttpUrl, token: String, conversationId: String?) =
                    ChatSnapshot(
                        1L,
                        "boot",
                        "dev",
                        listOf(ConversationSummary(conversationId ?: "4f679248-29ee-47a4-a08f-a81ca39cf645", "测试", 0L, execution)),
                        conversationId?.let { ChatConversation(it, "测试", "/home/zero", execution, emptyList()) },
                    )

                override fun events(origin: HttpUrl, token: String, conversationId: String): Flow<ChatSnapshot> =
                    flow {
                        emit(snapshot(origin, token, conversationId))
                        awaitCancellation()
                    }

                override suspend fun create(origin: HttpUrl, token: String, id: String) = Unit

                override suspend fun send(
                    origin: HttpUrl,
                    token: String,
                    conversationId: String,
                    requestId: String,
                    prompt: String,
                ) {
                    posts.add(ChatSubmission(requestId, conversationId, prompt))
                }
            }
        val lifecycle = SupervisorJob(coroutineContext.job)
        val controller =
            ChatController(
                CoroutineScope(coroutineContext + lifecycle),
                temporary.newFolder(),
                transport,
            )
        try {
            controller.openSession(origin, TOKEN, "dev") {}
            withTimeout(5_000) { controller.state.first { it.conversations.isNotEmpty() } }
            controller.select(conversationId)
            withTimeout(5_000) { controller.state.first { it.selected != null } }

            controller.editDraft("还没有发送的草稿")
            controller.changeDirectory("/home/zero/Project/new repo")
            withTimeout(5_000) { controller.state.first { !it.sending && !it.retryAvailable && posts.size == 1 } }

            assertEquals("/cd /home/zero/Project/new repo", posts.single().prompt)
            assertEquals("还没有发送的草稿", controller.state.value.draft)
        } finally {
            lifecycle.cancelAndJoin()
        }
    }

    private fun httpsServer() =
        MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start()
        }

    private fun sampleListing(path: String, showHidden: Boolean = false) =
        DirectoryListing(
            path = path,
            parent =
                if (path == "/") {
                    null
                } else {
                    "/home/zero"
                },
            home = "/home/zero",
            roots = listOf("/"),
            separator = "/",
            truncated = false,
            entries =
                buildList {
                    if (showHidden) {
                        add(DirectoryEntry(".hidden", "$path/.hidden", readable = true, hidden = true))
                    }
                    add(DirectoryEntry("repo", "$path/repo", readable = true, hidden = false))
                },
        )

    private companion object {
        const val TOKEN = "test-token"
    }
}
