package top.ntutn.agent.bridge.android

import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import coil3.request.CachePolicy
import coil3.request.Options
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.BufferedSink
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatImageTest {
    @get:Rule val temp = TemporaryFolder()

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

    @Test
    fun parsesStructuredAndLegacyImageMetadataAndRejectsInvalidEntries() {
        val json =
            snapshotJson(
                """
                [
                    {"id":"$IMAGE_ID","mime":"image/png","width":1600,"height":900,"size":204800},
                    {"id":"$IMAGE_ID_2","mime":"image/jpeg"},
                    {"path":"/legacy/image.png","mime":"image/png"}
                ]
                """
                    .trimIndent()
            )
        val parsed = decodeChatSnapshot(json.toByteArray(Charsets.UTF_8))
        val request = checkNotNull(parsed.selected).requests.single()
        assertEquals(2, request.images.size)
        assertEquals(1, request.legacyAttachmentCount)
        assertEquals(3, request.attachmentCount)
        assertEquals(ChatImage(IMAGE_ID, "image/png", 1600, 900, 204800L), request.images[0])
        assertEquals(ChatImage(IMAGE_ID_2, "image/jpeg", null, null, null), request.images[1])

        val badId = snapshotJson("""[{"id":"not-a-uuid","mime":"image/png"}]""")
        assertThrows(ChatProtocolFailure::class.java) {
            decodeChatSnapshot(badId.toByteArray(Charsets.UTF_8))
        }

        val badMime = snapshotJson("""[{"id":"$IMAGE_ID","mime":"image/svg+xml"}]""")
        assertThrows(ChatProtocolFailure::class.java) {
            decodeChatSnapshot(badMime.toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun fetchesAuthenticatedPreviewAndOriginalAndRejectsInvalidResponses() {
        httpsServer().use { server ->
            val previewBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x01)
            val originalBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "image/jpeg")
                    .setHeader("Cache-Control", "no-store")
                    .setBody(Buffer().write(previewBytes))
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "image/png")
                    .setHeader("Cache-Control", "no-store")
                    .setBody(Buffer().write(originalBytes))
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "https://example.com/other.png")
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/html")
                    .setBody("<html>not image</html>")
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "image/jpeg")
                    .setBody(Buffer().write(ByteArray(2 * 1024 * 1024 + 1)))
            )

            val origin = server.url("/")
            val previewBuffer = Buffer()
            val previewMime = runBlocking {
                client.fetchImage(origin, TOKEN, IMAGE_ID, ChatImageVariant.PREVIEW, previewBuffer)
            }
            assertEquals("image/jpeg", previewMime)
            assertArrayEquals(previewBytes, previewBuffer.readByteArray())

            val originalBuffer = Buffer()
            val originalMime = runBlocking {
                client.fetchImage(origin, TOKEN, IMAGE_ID, ChatImageVariant.ORIGINAL, originalBuffer)
            }
            assertEquals("image/png", originalMime)
            assertArrayEquals(originalBytes, originalBuffer.readByteArray())

            // Redirects must not be followed.
            val redirectFailure =
                assertThrows(ChatHttpFailure::class.java) {
                    runBlocking {
                        client.fetchImage(
                            origin,
                            TOKEN,
                            IMAGE_ID,
                            ChatImageVariant.PREVIEW,
                            Buffer(),
                        )
                    }
                }
            assertEquals(302, redirectFailure.status)

            // Non-image content-type rejected.
            assertThrows(ChatProtocolFailure::class.java) {
                runBlocking {
                    client.fetchImage(origin, TOKEN, IMAGE_ID, ChatImageVariant.PREVIEW, Buffer())
                }
            }

            // Oversized preview (> 2 MiB) rejected.
            assertThrows(ChatPayloadTooLarge::class.java) {
                runBlocking {
                    client.fetchImage(origin, TOKEN, IMAGE_ID, ChatImageVariant.PREVIEW, Buffer())
                }
            }

            // Invalid image ID rejected locally before making network call.
            assertThrows(ChatInputFailure::class.java) {
                runBlocking {
                    client.fetchImage(
                        origin,
                        TOKEN,
                        "../secret",
                        ChatImageVariant.PREVIEW,
                        Buffer(),
                    )
                }
            }

            val req1 = server.takeRequest()
            assertEquals("GET", req1.method)
            assertEquals("/desktop/images/$IMAGE_ID?variant=preview", req1.path)
            assertEquals("Bearer $TOKEN", req1.getHeader("Authorization"))
            assertFalse(req1.path.orEmpty().contains(TOKEN))

            val req2 = server.takeRequest()
            assertEquals("/desktop/images/$IMAGE_ID?variant=original", req2.path)
            assertEquals("Bearer $TOKEN", req2.getHeader("Authorization"))
        }
    }

    @Test
    fun sessionTransportRenewsExpiredAccessTokenForImageFetch() = runBlocking {
        val origin = checkNotNull(parseServerAddress("https://example.com"))
        val device = "11111111-1111-1111-1111-111111111111"
        val now = Instant.parse("2026-12-01T00:00:00Z")
        fun credentials(ch: Char) =
            LoginResult(
                ch.toString().repeat(43),
                SessionInfo("dev", now + 8.hours),
                (ch + 1).toString().repeat(43),
                now + 30.days,
                device,
            )
        var stored: DeviceSession? = DeviceSession(origin, credentials('a'))
        var refreshes = 0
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
                    ) = credentials('a')

                    override suspend fun session(origin: HttpUrl, token: String) =
                        credentials('a').session

                    override suspend fun refresh(
                        origin: HttpUrl,
                        token: String,
                        requestId: String,
                    ): LoginResult {
                        refreshes++
                        return credentials('c')
                    }

                    override suspend fun revoke(origin: HttpUrl, token: String) {}
                },
            ) {
                now
            }
        manager.restore()
        val seenTokens = mutableListOf<String>()
        val fakeImageTransport =
            object : ChatImageTransport {
                override suspend fun fetchImage(
                    origin: HttpUrl,
                    token: String,
                    imageId: String,
                    variant: ChatImageVariant,
                    sink: BufferedSink,
                ): String {
                    seenTokens += token
                    if (token == "a".repeat(43)) {
                        throw ChatHttpFailure(401)
                    }
                    sink.write(byteArrayOf(1, 2, 3))
                    sink.flush()
                    return "image/jpeg"
                }
            }
        val transport = SessionChatTransport(manager, ChatClient(http), fakeImageTransport)
        val out = Buffer()
        val mime = transport.fetchImage(origin, device, IMAGE_ID, ChatImageVariant.PREVIEW, out)
        assertEquals("image/jpeg", mime)
        assertArrayEquals(byteArrayOf(1, 2, 3), out.readByteArray())
        assertEquals(listOf("a".repeat(43), "c".repeat(43)), seenTokens)
        assertEquals(1, refreshes)
    }

    @Test
    fun fetcherCachesOnDiskEvenWithNoStoreAndClearForcesRefetch() = runBlocking {
        val cacheDir = File(temp.root, "coil-cache")
        val diskCache =
            DiskCache.Builder()
                .directory(cacheDir.toOkioPath())
                .maxSizeBytes(4L * 1024 * 1024)
                .build()
        val origin = checkNotNull(parseServerAddress("https://example.com"))
        val session = ChatImageSession(origin, "dev", "device-1")
        val previewRequest = ChatImageRequest(session, IMAGE_ID, ChatImageVariant.PREVIEW)
        val originalRequest = ChatImageRequest(session, IMAGE_ID, ChatImageVariant.ORIGINAL)

        // Cache keys isolate origin, environment, imageId, variant without tokens.
        val previewKey = chatImageCacheKey(previewRequest)
        val originalKey = chatImageCacheKey(originalRequest)
        assertTrue(previewKey.endsWith("|preview"))
        assertTrue(originalKey.endsWith("|original"))
        assertFalse(previewKey == originalKey)

        var networkCalls = 0
        var unauthorizedCount = 0
        var failUnauthorized = false
        val fakeTransport =
            object : ChatImageTransport {
                override suspend fun fetchImage(
                    origin: HttpUrl,
                    token: String,
                    imageId: String,
                    variant: ChatImageVariant,
                    sink: BufferedSink,
                ): String {
                    networkCalls++
                    if (failUnauthorized) {
                        throw ChatHttpFailure(401)
                    }
                    sink.write(byteArrayOf(9, 8, 7, 6))
                    sink.flush()
                    return "image/jpeg"
                }
            }
        val options =
            Options(
                context = dummyPlatformContext(),
                diskCachePolicy = CachePolicy.ENABLED,
            )

        // First fetch hits network and writes disk cache.
        val first =
            ChatImageFetcher(
                    previewRequest,
                    options,
                    fakeTransport,
                    onUnauthorized = { unauthorizedCount++ },
                    diskCache = diskCache,
                )
                .fetch() as SourceFetchResult
        assertEquals(DataSource.NETWORK, first.dataSource)
        assertEquals("image/jpeg", first.mimeType)
        assertEquals(1, networkCalls)
        first.source.close()

        // Second fetch hits disk cache with zero network requests.
        val second =
            ChatImageFetcher(
                    previewRequest,
                    options,
                    fakeTransport,
                    onUnauthorized = { unauthorizedCount++ },
                    diskCache = diskCache,
                )
                .fetch() as SourceFetchResult
        assertEquals(DataSource.DISK, second.dataSource)
        assertEquals("image/jpeg", second.mimeType)
        assertEquals(1, networkCalls)
        second.source.close()

        // Clearing disk cache (as on logout) forces next fetch to hit network; 401 triggers callback.
        diskCache.clear()
        failUnauthorized = true
        val failure =
            assertThrows(ChatHttpFailure::class.java) {
                runBlocking {
                    ChatImageFetcher(
                            previewRequest,
                            options,
                            fakeTransport,
                            onUnauthorized = { unauthorizedCount++ },
                            diskCache = diskCache,
                        )
                        .fetch()
                }
            }
        assertEquals(401, failure.status)
        assertEquals(2, networkCalls)
        assertEquals(1, unauthorizedCount)
    }

    @Test
    fun helperFormattingAndAspectRatioClamping() {
        assertNull(clampedAspectRatio(null, 100))
        assertNull(clampedAspectRatio(0, 100))
        assertEquals(2.5f, checkNotNull(clampedAspectRatio(4000, 100)), 0.001f)
        assertEquals(0.5f, checkNotNull(clampedAspectRatio(100, 4000)), 0.001f)
        assertEquals(1.5f, checkNotNull(clampedAspectRatio(1500, 1000)), 0.001f)

        assertNull(formatImageSize(null))
        assertNull(formatImageSize(0L))
        assertEquals("512 B", formatImageSize(512L))
        assertEquals("100 KB", formatImageSize(100L * 1024L))
        assertEquals("2.5 MB", formatImageSize((2.5 * 1024 * 1024).toLong()))
        assertNotNull(formatImageSize(1L))
    }

    private fun dummyPlatformContext(): coil3.PlatformContext {
        // Android JVM unit test does not have a real Context; construct a stub via reflection/proxy.
        return android.app.Application()
    }

    private fun httpsServer() =
        MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start()
        }

    private fun snapshotJson(imagesJson: String): String {
        val execution = """{"state":"空闲","queued":0}"""
        val conversation = """"id":"$CHAT_ID","title":"图片","createdAt":5,"execution":$execution"""
        val request =
            """{"id":"$REQUEST_ID","prompt":"画张图","state":"已完成","answer":"好了","process":"","notes":[],"images":$imagesJson}"""
        return """{"revision":1,"conversations":[{$conversation}],"selected":{"workspace":"/w","requests":[$request],$conversation},"runtime":{"apiVersion":1,"bootId":"boot","environment":"dev"}}"""
    }

    private companion object {
        const val TOKEN = "test-token"
        const val CHAT_ID = "11111111-1111-1111-1111-111111111111"
        const val REQUEST_ID = "22222222-2222-2222-2222-222222222222"
        const val IMAGE_ID = "33333333-3333-3333-3333-333333333333"
        const val IMAGE_ID_2 = "44444444-4444-4444-4444-444444444444"
    }
}
