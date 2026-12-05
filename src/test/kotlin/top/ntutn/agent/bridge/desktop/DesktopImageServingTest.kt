package top.ntutn.agent.bridge.desktop

import com.google.gson.JsonArray
import com.google.gson.JsonParser
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*
import top.ntutn.agent.bridge.remote.REMOTE_FIXTURE_CODE
import top.ntutn.agent.bridge.remote.REMOTE_FIXTURE_PASSWORD
import top.ntutn.agent.bridge.remote.REMOTE_FIXTURE_TIME
import top.ntutn.agent.bridge.remote.RemoteAccessStore
import top.ntutn.agent.bridge.remote.RemoteAuth
import top.ntutn.agent.bridge.remote.RemoteClientServer
import top.ntutn.agent.bridge.remote.writeRemoteAuthFixture
import top.ntutn.agent.bridge.storage.SessionKey
import top.ntutn.agent.bridge.storage.SessionStore

class DesktopImageServingTest {
    @TempDir lateinit var root: Path

    @Test
    fun `remote image endpoint serves previews originals redacts paths and blocks bad access`():
        Unit = runBlocking {
        val environment = RuntimeEnvironment(root, "dev", "test")
        val lifecycle = RuntimeLifecycle(environment)
        val historyPath = environment.directory.resolve("desktop/history.json")
        val history = DesktopHistory(historyPath)
        val chat = UUID.randomUUID().toString()
        val requestId = UUID.randomUUID().toString()
        history.create(chat)
        history.enqueue(chat, requestId, "show images")

        val smallImage = agentPng("small", 120, 80, transparent = false)
        val largeImage = agentPng("large", 2160, 1080, transparent = true)
        val prepared = history.outgoingImages.prepare(listOf(smallImage, largeImage))
        try {
            assertEquals(2, prepared.images.size)
            for (item in prepared.images) {
                assertEquals(
                    ImageSendResult.SENT,
                    history.outgoingImages.send(
                        ReplyRoute("desktop:$chat", requestId, origin = ReplyOrigin.DESKTOP),
                        item,
                    ),
                )
            }
        } finally {
            prepared.release()
        }

        // Write a stale preview temp file to verify startup cleanup.
        val previewsDir = history.imageDirectory.resolve("previews")
        Files.createDirectories(previewsDir)
        val staleTmp = previewsDir.resolve("preview-stale.tmp")
        Files.writeString(staleTmp, "stale")

        val service = createService(environment, history)
        val metadata = json("apiVersion" to 1, "bootId" to lifecycle.bootId, "environment" to "dev")
        service.use {
            DesktopApi(history, service, metadata).use { desktop ->
                assertFalse(Files.exists(staleTmp))
                val now = { REMOTE_FIXTURE_TIME }
                writeRemoteAuthFixture(environment.directory)
                val auth =
                    RemoteAuth(checkNotNull(RemoteAccessStore.load(environment.directory)), now)
                RemoteClientServer(0, "dev", auth, desktop, now).use { remote ->
                    RuntimeControl(lifecycle, service, desktop, onActivate = remote::activate).use {
                        control ->
                        val endpoint =
                            checkNotNull(
                                JsonFiles.read(environment.directory.resolve("control/endpoint.json"))
                            )
                        val localPort = endpoint["port"].asInt
                        val localToken = endpoint["token"].asString
                        val remotePort = remote.port

                        control.connected(true)
                        assertEquals(200, sendText(localPort, "/activate", localToken, "").statusCode())

                        val loginBody =
                            json(
                                    "username" to "zero",
                                    "password" to REMOTE_FIXTURE_PASSWORD,
                                    "totp" to REMOTE_FIXTURE_CODE,
                                )
                                .toString()
                        val login = sendText(remotePort, "/api/v1/auth/login", body = loginBody)
                        assertEquals(200, login.statusCode())
                        val remoteToken =
                            JsonParser.parseString(login.body()).asJsonObject["token"].asString

                        // Local snapshot keeps host path; remote snapshot redacts host path.
                        val localSnapshot =
                            JsonParser.parseString(
                                    sendText(
                                            localPort,
                                            "/desktop/snapshot?conversationId=$chat",
                                            localToken,
                                        )
                                        .body()
                                )
                                .asJsonObject
                        val localImages =
                            localSnapshot["selected"]
                                .asJsonObject["requests"]
                                .asJsonArray[0]
                                .asJsonObject["images"]
                                .asJsonArray
                        assertEquals(2, localImages.size())
                        assertNotNull(localImages[0].asJsonObject.string("path"))

                        val remoteSnapshot =
                            JsonParser.parseString(
                                    sendText(
                                            remotePort,
                                            "/desktop/snapshot?conversationId=$chat",
                                            remoteToken,
                                        )
                                        .body()
                                )
                                .asJsonObject
                        val remoteImages =
                            remoteSnapshot["selected"]
                                .asJsonObject["requests"]
                                .asJsonArray[0]
                                .asJsonObject["images"]
                                .asJsonArray
                        assertEquals(2, remoteImages.size())
                        val smallMeta = remoteImages[0].asJsonObject
                        val largeMeta = remoteImages[1].asJsonObject
                        assertNull(smallMeta["path"])
                        assertNull(largeMeta["path"])
                        val smallId = checkNotNull(smallMeta.string("id"))
                        val largeId = checkNotNull(largeMeta.string("id"))
                        assertEquals(120, smallMeta["width"].asInt)
                        assertEquals(80, smallMeta["height"].asInt)
                        assertEquals(2160, largeMeta["width"].asInt)
                        assertEquals(1080, largeMeta["height"].asInt)
                        assertTrue(largeMeta["size"].asLong > 0L)

                        // Auth and validation checks.
                        assertEquals(
                            401,
                            sendBytes(remotePort, "/desktop/images/$largeId?variant=preview")
                                .statusCode(),
                        )
                        assertEquals(
                            404,
                            sendBytes(
                                    remotePort,
                                    "/desktop/images/${UUID.randomUUID()}?variant=preview",
                                    remoteToken,
                                )
                                .statusCode(),
                        )
                        assertEquals(
                            404,
                            sendBytes(remotePort, "/desktop/images/../secret.png", remoteToken)
                                .statusCode(),
                        )
                        assertEquals(
                            400,
                            sendBytes(
                                    remotePort,
                                    "/desktop/images/$largeId?variant=huge",
                                    remoteToken,
                                )
                                .statusCode(),
                        )
                        assertEquals(
                            400,
                            sendBytes(
                                    remotePort,
                                    "/desktop/images/$largeId?variant=preview&extra=1",
                                    remoteToken,
                                )
                                .statusCode(),
                        )

                        // Small PNG uses fast path (direct PNG, no preview file generated).
                        val smallPreview =
                            sendBytes(
                                remotePort,
                                "/desktop/images/$smallId?variant=preview",
                                remoteToken,
                            )
                        assertEquals(200, smallPreview.statusCode())
                        assertEquals(
                            "image/png",
                            smallPreview.headers().firstValue("Content-Type").orElseThrow(),
                        )
                        assertEquals(
                            "no-store",
                            smallPreview.headers().firstValue("Cache-Control").orElseThrow(),
                        )
                        assertFalse(Files.exists(previewsDir.resolve("$smallId.jpg")))

                        // Concurrent preview requests for large PNG coalesce and produce scaled JPEG.
                        val concurrent =
                            (1..4)
                                .map {
                                    async {
                                        sendBytes(
                                            remotePort,
                                            "/desktop/images/$largeId?variant=preview",
                                            remoteToken,
                                        )
                                    }
                                }
                                .awaitAll()
                        for (response in concurrent) {
                            assertEquals(200, response.statusCode())
                            assertEquals(
                                "image/jpeg",
                                response.headers().firstValue("Content-Type").orElseThrow(),
                            )
                            val decoded = ImageIO.read(ByteArrayInputStream(response.body()))
                            assertNotNull(decoded)
                            assertEquals(1080, decoded.width)
                            assertEquals(540, decoded.height)
                            // Transparent pixels were flattened onto white background.
                            assertTrue(Color(decoded.getRGB(5, 5)).red > 240)
                        }
                        assertTrue(Files.exists(previewsDir.resolve("$largeId.jpg")))

                        // Original endpoint returns exact full-res PNG.
                        val original =
                            sendBytes(
                                remotePort,
                                "/desktop/images/$largeId?variant=original",
                                remoteToken,
                            )
                        assertEquals(200, original.statusCode())
                        assertEquals(
                            "image/png",
                            original.headers().firstValue("Content-Type").orElseThrow(),
                        )
                        val decodedOriginal = ImageIO.read(ByteArrayInputStream(original.body()))
                        assertNotNull(decodedOriginal)
                        assertEquals(2160, decodedOriginal.width)
                        assertEquals(1080, decodedOriginal.height)

                        // Symlinked file in image directory must be rejected.
                        val symlinkTarget = root.resolve("outside.png")
                        Files.write(symlinkTarget, original.body())
                        val sourcePath = history.imageDirectory.resolve("$smallId.png")
                        Files.delete(sourcePath)
                        Files.createSymbolicLink(sourcePath, symlinkTarget)
                        assertEquals(
                            404,
                            sendBytes(
                                    remotePort,
                                    "/desktop/images/$smallId?variant=original",
                                    remoteToken,
                                )
                                .statusCode(),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `legacy history without explicit image id derives id and serves original`(): Unit =
        runBlocking {
            val environment = RuntimeEnvironment(root, "dev", "test")
            val historyPath = environment.directory.resolve("desktop/history.json")
            val imagesDir = historyPath.parent.resolve("images")
            Files.createDirectories(imagesDir)
            val legacyId = UUID.randomUUID().toString().lowercase()
            val imageFile = imagesDir.resolve("$legacyId.png")
            Files.write(imageFile, pngBytes(64, 48, transparent = false))
            val chatId = UUID.randomUUID().toString()
            val requestId = UUID.randomUUID().toString()
            val legacyHistory =
                json(
                    "version" to 1,
                    "conversations" to
                        JsonArray().apply {
                            add(
                                json(
                                    "id" to chatId,
                                    "title" to "legacy",
                                    "createdAt" to 1L,
                                    "requests" to
                                        JsonArray().apply {
                                            add(
                                                json(
                                                    "id" to requestId,
                                                    "prompt" to "hi",
                                                    "createdAt" to 2L,
                                                    "state" to "已完成",
                                                    "answer" to "done",
                                                    "process" to "",
                                                    "notes" to JsonArray(),
                                                    "images" to
                                                        JsonArray().apply {
                                                            add(
                                                                json(
                                                                    "path" to imageFile.toString(),
                                                                    "mime" to "image/png",
                                                                )
                                                            )
                                                        },
                                                )
                                            )
                                        },
                                )
                            )
                        },
                )
            JsonFiles.write(historyPath, legacyHistory)

            val history = DesktopHistory(historyPath)
            assertEquals(imageFile, history.findImage(legacyId))
            val remoteSnapshot = history.snapshot(chatId, includeLocalImagePaths = false)
            val imageMeta =
                remoteSnapshot["selected"]
                    .asJsonObject["requests"]
                    .asJsonArray[0]
                    .asJsonObject["images"]
                    .asJsonArray[0]
                    .asJsonObject
            assertEquals(legacyId, imageMeta.string("id"))
            assertNull(imageMeta["path"])
        }

    private fun createService(environment: RuntimeEnvironment, history: DesktopHistory) =
        ChatService(
            object : AgentRunner {
                override suspend fun run(
                    prompt: String,
                    sessionId: String?,
                    workspace: Path,
                    sandboxMode: SandboxMode,
                    onSession: suspend (String) -> Unit,
                ): AgentResult = error("This test must not execute a model")

                override fun close() = Unit
            },
            SessionStore(environment.directory.resolve("sessions.json")),
            { chat, _ ->
                SessionKey(
                    "test-app",
                    chat,
                    root.toString(),
                    root.resolve("model").toString(),
                )
            },
            localReplies = history,
            sender = ReplySender { _, _ -> error("Unexpected IM send") },
        )

    private fun agentPng(sourceId: String, width: Int, height: Int, transparent: Boolean) =
        AgentImage(
            sourceId = sourceId,
            backend = "test",
            requestId = "req",
            base64 = Base64.getEncoder().encodeToString(pngBytes(width, height, transparent)),
        )

    private fun pngBytes(width: Int, height: Int, transparent: Boolean): ByteArray {
        val type =
            if (transparent) {
                BufferedImage.TYPE_INT_ARGB
            } else {
                BufferedImage.TYPE_INT_RGB
            }
        val image = BufferedImage(width, height, type)
        val graphics = image.createGraphics()
        try {
            if (!transparent) {
                graphics.color = Color(40, 120, 200)
                graphics.fillRect(0, 0, width, height)
            } else {
                // Leave corners transparent, draw opaque gradient in center.
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        if (x >= 20 && y >= 20) {
                            image.setRGB(x, y, Color((x * 7) % 256, (y * 13) % 256, 180).rgb)
                        }
                    }
                }
            }
        } finally {
            graphics.dispose()
        }
        return ByteArrayOutputStream()
            .also { ImageIO.write(image, "png", it) }
            .toByteArray()
    }

    private suspend fun sendText(
        port: Int,
        path: String,
        token: String? = null,
        body: String? = null,
    ) =
        http
            .sendAsync(buildRequest(port, path, token, body), HttpResponse.BodyHandlers.ofString())
            .await()

    private suspend fun sendBytes(port: Int, path: String, token: String? = null) =
        http
            .sendAsync(buildRequest(port, path, token, null), HttpResponse.BodyHandlers.ofByteArray())
            .await()

    private fun buildRequest(
        port: Int,
        path: String,
        token: String?,
        body: String?,
    ): HttpRequest =
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(15))
            .apply {
                if (token != null) {
                    header("Authorization", "Bearer $token")
                }
                if (body != null) {
                    header("Content-Type", "application/json")
                    POST(HttpRequest.BodyPublishers.ofString(body))
                }
            }
            .build()

    companion object {
        private val http = HttpClient.newHttpClient()
    }
}
