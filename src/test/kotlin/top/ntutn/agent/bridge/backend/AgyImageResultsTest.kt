package top.ntutn.agent.bridge.backend

import com.google.gson.JsonArray
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import javax.imageio.ImageIO
import kotlin.test.*
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*
import top.ntutn.agent.bridge.desktop.DesktopHistory
import top.ntutn.agent.bridge.storage.SessionKey
import top.ntutn.agent.bridge.storage.SessionStore

class AgyImageResultsTest {
    @TempDir lateinit var temp: Path
    private val mode = SandboxMode.FULL_ACCESS

    private fun pngBytes(color: Int = 0x336699): ByteArray {
        val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, color)
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun writePng(path: Path, color: Int = 0x336699): Path {
        Files.createDirectories(path.parent)
        Files.write(path, pngBytes(color))
        return path
    }

    private fun runner(): AgyAcpRunner {
        val script = temp.resolve("agy.py")
        Files.writeString(script, javaClass.getResource("/fake-agy-acp.py")!!.readText())
        check(script.toFile().setExecutable(true))
        val (binary, args) = testScriptCommand(script)
        return AgyAcpRunner(
            BackendSpec(BackendId.AGY, binary, temp.resolve("runtime"), binaryArguments = args),
            mode,
        )
    }

    @Test
    fun `AgyUpdates extracts binary image mime and embedded images while stripping raw payloads`():
        Unit = runBlocking {
        val inbox = AgyUpdates(32_000)
        assertTrue(
            inbox.offer(
                json(
                    "sessionUpdate" to "tool_call_update",
                    "toolCallId" to "call-1",
                    "name" to "read_file",
                    "status" to "completed",
                    "rawOutput" to "Showing binary file of type image/jpeg",
                    "content" to
                        JsonArray().apply {
                            add(
                                json(
                                    "type" to "content",
                                    "content" to
                                        json(
                                            "type" to "text",
                                            "text" to "Showing binary file of type image/jpeg",
                                        ),
                                )
                            )
                        },
                )
            )
        )
        val readUpdate = assertNotNull(inbox.poll())
        assertFalse(readUpdate.has("rawOutput"))
        assertFalse(readUpdate.has("content"))
        assertEquals("image/jpeg", readUpdate.string(AgyUpdates.BRIDGE_IMAGE_MIME))

        assertTrue(
            inbox.offer(
                json(
                    "sessionUpdate" to "tool_call_update",
                    "toolCallId" to "call-2",
                    "name" to "run_command",
                    "status" to "completed",
                    AgyUpdates.BRIDGE_IMAGE_MIME to "image/png",
                    "rawOutput" to "normal text",
                )
            )
        )
        val spoofed = assertNotNull(inbox.poll())
        assertNull(spoofed.string(AgyUpdates.BRIDGE_IMAGE_MIME))

        val encoded = Base64.getEncoder().encodeToString(pngBytes())
        assertTrue(
            inbox.offer(
                json(
                    "sessionUpdate" to "tool_call_update",
                    "toolCallId" to "call-3",
                    "name" to "generate_image",
                    "status" to "completed",
                    "content" to
                        JsonArray().apply {
                            add(
                                json(
                                    "type" to "content",
                                    "content" to
                                        json(
                                            "type" to "image",
                                            "mimeType" to "image/png",
                                            "data" to encoded,
                                        ),
                                )
                            )
                        },
                )
            )
        )
        val embedded = assertNotNull(inbox.poll())
        assertFalse(embedded.has("content"))
        val array = assertNotNull(embedded[AgyUpdates.BRIDGE_IMAGES]?.arrayOrNull())
        assertEquals(1, array.size())
        assertEquals("image/png", array[0].asJsonObject.string("mimeType"))
        assertEquals(encoded, array[0].asJsonObject.string("data"))
        inbox.close()
    }

    @Test
    fun `AgyEvents handles read_file images pure image turns and ignores spoofed or failed calls`() {
        val workspace = Files.createDirectory(temp.resolve("workspace"))
        val file = writePng(workspace.resolve("pic.png"))
        val events = AgyEvents("session-1", AgentRunHandle(), listOf(workspace), mode)

        // Ignored: run_command claiming binary image output.
        events.accept(
            json(
                "sessionUpdate" to "tool_call_update",
                "toolCallId" to "cmd-1",
                "name" to "run_command",
                "status" to "completed",
                "rawInput" to json("Path" to file.toString()),
                AgyUpdates.BRIDGE_IMAGE_MIME to "image/png",
            )
        )
        // Ignored: failed read_file.
        events.accept(
            json(
                "sessionUpdate" to "tool_call_update",
                "toolCallId" to "read-fail",
                "name" to "read_file",
                "status" to "failed",
                "rawInput" to json("Path" to file.toString()),
                AgyUpdates.BRIDGE_IMAGE_MIME to "image/png",
            )
        )
        // Accepted: read_file split across tool_call + partial completed update + duplicate update.
        events.accept(
            json(
                "sessionUpdate" to "tool_call",
                "toolCallId" to "read-ok",
                "name" to "read_file",
                "status" to "in_progress",
                "rawInput" to json("Path" to file.toString()),
            )
        )
        repeat(2) {
            events.accept(
                json(
                    "sessionUpdate" to "tool_call_update",
                    "toolCallId" to "read-ok",
                    "status" to "completed",
                    AgyUpdates.BRIDGE_IMAGE_MIME to "image/png",
                )
            )
        }
        // Unknown tool with embedded image triggers UNKNOWN_OUTPUT without forwarding.
        events.accept(
            json(
                "sessionUpdate" to "tool_call_update",
                "toolCallId" to "mcp-1",
                "name" to "custom_mcp_tool",
                "status" to "completed",
                AgyUpdates.BRIDGE_IMAGES to
                    JsonArray().apply {
                        add(json("mimeType" to "image/png", "data" to "AA=="))
                    },
            )
        )

        val result = assertIs<AgentResult.Success>(events.result("end_turn"))
        assertEquals("", result.text)
        assertEquals(1, result.images.size)
        assertEquals(file, result.images.single().path)
        assertEquals("image/png", result.images.single().mime)
        assertEquals("agy", result.images.single().backend)
        assertEquals(listOf(ImageIssue.UNKNOWN_OUTPUT), result.deliveryIssues)
        assertEquals(
            AgentResult.Kind.STOPPED,
            assertIs<AgentResult.Failure>(events.result("cancelled")).kind,
        )
    }

    @Test
    fun `AgySubagentImages collects only new generate_image steps and skips read media`() {
        val runtime = temp.resolve("runtime")
        val parentId = UUID.randomUUID().toString()
        val subId = UUID.randomUUID().toString()
        val otherSubId = UUID.randomUUID().toString()
        val brain = AgySubagentImages.brainRoot(runtime)
        val subagentsDir = brain.resolve(parentId).resolve(".system_generated/subagents")
        Files.createDirectories(subagentsDir)
        Files.writeString(
            subagentsDir.resolve("$subId.json"),
            json(
                    "conversationId" to subId,
                    "subagentDescriptor" to json("typeName" to "image-generator", "role" to "Gen"),
                    "spawnStepIndex" to 2,
                )
                .toString(),
        )
        Files.writeString(
            subagentsDir.resolve("$otherSubId.json"),
            json(
                    "conversationId" to otherSubId,
                    "subagentDescriptor" to json("typeName" to "research", "role" to "Research"),
                    "spawnStepIndex" to 3,
                )
                .toString(),
        )
        val first = writePng(brain.resolve(parentId).resolve("first.png"), 0x111111)
        val second = writePng(brain.resolve(parentId).resolve("second.png"), 0x222222)
        val third = writePng(brain.resolve(parentId).resolve("third.png"), 0x333333)
        val readMedia =
            writePng(brain.resolve(parentId).resolve(".system_generated/logs/media/step_9.png"))

        val subTranscript = brain.resolve(subId).resolve(".system_generated/logs/transcript.jsonl")
        Files.createDirectories(subTranscript.parent)
        val turnOneLines =
            listOf(
                json(
                        "step_index" to 1,
                        "type" to "PLANNER_RESPONSE",
                        "status" to "DONE",
                        "tool_calls" to
                            JsonArray().apply { add(json("name" to "generate_image")) },
                    )
                    .toString(),
                json(
                        "step_index" to 2,
                        "type" to "GENERIC",
                        "status" to "DONE",
                        "media" to
                            JsonArray().apply {
                                add(
                                    json(
                                        "mime_type" to "image/png",
                                        "uri" to first.toUri().toString(),
                                    )
                                )
                            },
                    )
                    .toString(),
            )
        Files.write(subTranscript, turnOneLines)

        val baseline = AgySubagentImages.snapshot(runtime, parentId)
        assertTrue(AgySubagentImages.collectNew(runtime, parentId, baseline).isEmpty())

        val turnTwoLines =
            turnOneLines +
                listOf(
                    json(
                            "step_index" to 3,
                            "type" to "PLANNER_RESPONSE",
                            "status" to "DONE",
                            "tool_calls" to
                                JsonArray().apply {
                                    add(json("name" to "generate_image"))
                                    add(json("name" to "generate_image"))
                                },
                        )
                        .toString(),
                    json(
                            "step_index" to 4,
                            "type" to "GENERIC",
                            "status" to "DONE",
                            "media" to
                                JsonArray().apply {
                                    add(
                                        json(
                                            "mime_type" to "image/png",
                                            "uri" to second.toUri().toString(),
                                        )
                                    )
                                },
                        )
                        .toString(),
                    json(
                            "step_index" to 5,
                            "type" to "GENERIC",
                            "status" to "DONE",
                            "media" to
                                JsonArray().apply {
                                    add(
                                        json(
                                            "mime_type" to "image/png",
                                            "uri" to third.toUri().toString(),
                                        )
                                    )
                                    add(
                                        json(
                                            "mime_type" to "image/png",
                                            "uri" to readMedia.toUri().toString(),
                                        )
                                    )
                                },
                        )
                        .toString(),
                )
        Files.write(subTranscript, turnTwoLines)

        val found = AgySubagentImages.collectNew(runtime, parentId, baseline)
        assertEquals(listOf(second.toUri().toString(), third.toUri().toString()), found.map { it.uri })
    }

    @Test
    fun `AGY read_file and image-generator subagent deliver images to remote desktop history`():
        Unit = runBlocking {
        val workspace = Files.createDirectory(temp.resolve("workspace"))
        writePng(workspace.resolve("sample.png"))
        val history = DesktopHistory(temp.resolve("desktop/history.json"))
        val chatId = UUID.randomUUID().toString()
        history.create(chatId)

        runner().use { agent ->
            val service =
                ChatService(
                    agent,
                    SessionStore(temp.resolve("sessions.json")),
                    { chat, _ ->
                        SessionKey("test", chat, workspace.toString(), temp.resolve("runtime").toString())
                    },
                    sandboxMode = mode,
                    localReplies = history,
                    sender = ReplySender { _, _ -> CompletableFuture.completedFuture(Unit) },
                )
            service.use { svc ->
                for ((requestId, prompt) in
                    listOf(
                        UUID.randomUUID().toString() to "read-image",
                        UUID.randomUUID().toString() to "subagent-image",
                        UUID.randomUUID().toString() to "subagent-and-read-image",
                        UUID.randomUUID().toString() to "plain-follow-up",
                    )) {
                    history.enqueue(chatId, requestId, prompt)
                    withTimeout(10_000) {
                        svc.acceptLocal(
                                ReplyRoute("desktop:$chatId", requestId, origin = ReplyOrigin.DESKTOP),
                                prompt,
                                MessageInput("local", inputId = requestId, platformName = "桌面"),
                            )
                            .await()
                    }
                    history.settled(chatId, requestId)
                }
            }
        }

        val remoteSnapshot = history.snapshot(chatId, includeLocalImagePaths = false)
        val requests = remoteSnapshot.objectValue("selected")!!.getAsJsonArray("requests")
        assertEquals(4, requests.size())

        val readReq = requests[0].asJsonObject
        assertEquals("已完成", readReq.string("state"))
        assertEquals("generated image ready", readReq.string("imageAnswer"))
        val readImages = readReq.getAsJsonArray("images")
        assertEquals(1, readImages.size())
        assertNull(readImages[0].asJsonObject.string("path"))
        assertNotNull(readImages[0].asJsonObject.string("id"))
        assertEquals("image/png", readImages[0].asJsonObject.string("mime"))

        val subagentReq = requests[1].asJsonObject
        assertEquals("已完成", subagentReq.string("state"))
        assertEquals("snow image generated", subagentReq.string("imageAnswer"))
        val subagentImages = subagentReq.getAsJsonArray("images")
        assertEquals(1, subagentImages.size())
        assertNotNull(subagentImages[0].asJsonObject.string("id"))

        val combinedReq = requests[2].asJsonObject
        assertEquals("已完成", combinedReq.string("state"))
        assertEquals("snow image generated", combinedReq.string("imageAnswer"))
        val combinedImages = combinedReq.getAsJsonArray("images")
        assertEquals(1, combinedImages.size())
        assertNotNull(combinedImages[0].asJsonObject.string("id"))

        val followUpReq = requests[3].asJsonObject
        assertEquals("已完成", followUpReq.string("state"))
        assertEquals("final plain-follow-up", followUpReq.string("answer"))
        assertNull(followUpReq.getAsJsonArray("images"))
    }
}
