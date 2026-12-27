package top.ntutn.agent.bridge

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.future.await
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.desktop.DesktopHistory
import top.ntutn.agent.bridge.storage.BridgeConfig
import top.ntutn.agent.bridge.storage.ConfigStore
import top.ntutn.agent.bridge.storage.SessionKey
import top.ntutn.agent.bridge.storage.SessionStore

class CommentaryPublisherTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `throttled publisher sends substantive commentary immediately and coalesces during cooldown`() =
        runBlocking {
            val clock = AtomicLong(1_000L)
            val sent = Collections.synchronizedList(mutableListOf<String>())
            val firstSent = CompletableDeferred<Unit>()
            val secondSent = CompletableDeferred<Unit>()
            val publisher =
                CommentaryPublisher(
                    this,
                    CommentaryMode.THROTTLED,
                    canSend = { true },
                    send = { text ->
                        sent += text
                        if (sent.size == 1) {
                            firstSent.complete(Unit)
                        } else if (sent.size == 2) {
                            secondSent.complete(Unit)
                        }
                    },
                    minIntervalMs = 80L,
                    shortThresholdChars = 12,
                    shortHoldMs = 120L,
                    clockMillis = clock::get,
                )
            publisher.offer(
                AgentRunEvent(
                    AgentRunEvent.Kind.TEXT_END,
                    itemId = "thought-1",
                    text = "这是内部思考不应该发给用户",
                    thought = true,
                    commentary = true,
                )
            )
            publisher.offer(
                AgentRunEvent(
                    AgentRunEvent.Kind.TEXT_END,
                    itemId = "final-1",
                    text = "这是最终结案文本不应该走阶段外发",
                    commentary = false,
                )
            )
            publisher.offer(
                AgentRunEvent(
                    AgentRunEvent.Kind.TEXT_END,
                    itemId = "c1",
                    text = "我已定位到事件队列溢出的位置，正在修改合并策略。",
                    commentary = true,
                )
            )
            withTimeout(1_000) { firstSent.await() }
            assertEquals(listOf("我已定位到事件队列溢出的位置，正在修改合并策略。"), sent.toList())

            // Duplicate id is ignored; two messages within cooldown coalesce into one update.
            publisher.offer(
                AgentRunEvent(
                    AgentRunEvent.Kind.TEXT_END,
                    itemId = "c1",
                    text = "我已定位到事件队列溢出的位置，正在修改合并策略。",
                    commentary = true,
                )
            )
            publisher.offer(
                AgentRunEvent(
                    AgentRunEvent.Kind.TEXT_END,
                    itemId = "c2",
                    text = "队列合并逻辑已修改完成。",
                    commentary = true,
                )
            )
            publisher.offer(
                AgentRunEvent(
                    AgentRunEvent.Kind.TEXT_END,
                    itemId = "c3",
                    text = "接下来补充回归测试并运行全量构建。",
                    commentary = true,
                )
            )
            clock.addAndGet(100L)
            withTimeout(1_000) { secondSent.await() }
            assertEquals(
                "队列合并逻辑已修改完成。\n\n接下来补充回归测试并运行全量构建。",
                sent[1],
            )
            publisher.finishAndAwait()
        }

    @Test
    fun `short filler commentary is dropped when run finishes before hold expires`() = runBlocking {
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val publisher =
            CommentaryPublisher(
                this,
                CommentaryMode.THROTTLED,
                canSend = { true },
                send = { sent += it },
                minIntervalMs = 1_000L,
                shortThresholdChars = 12,
                shortHoldMs = 10_000L,
            )
        publisher.offer(
            AgentRunEvent(
                AgentRunEvent.Kind.TEXT_END,
                itemId = "short-1",
                text = "好的，我看看",
                commentary = true,
            )
        )
        delay(30)
        publisher.finishAndAwait()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `all mode sends every commentary immediately and tolerates send errors`() = runBlocking {
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val publisher =
            CommentaryPublisher(
                this,
                CommentaryMode.ALL,
                canSend = { true },
                send = { text ->
                    sent += text
                    if (sent.size == 1) {
                        throw IOException("temporary network error")
                    }
                },
            )
        publisher.offer(
            AgentRunEvent(
                AgentRunEvent.Kind.TEXT_END,
                itemId = "a1",
                text = "先看下",
                commentary = true,
            )
        )
        publisher.offer(
            AgentRunEvent(
                AgentRunEvent.Kind.TEXT_END,
                itemId = "a2",
                text = "接着跑测试",
                commentary = true,
            )
        )
        publisher.finishAndAwait()
        assertEquals(listOf("先看下", "接着跑测试"), sent.toList())
    }

    @Test
    fun `chat service delivers intermediate commentary before final card and skips document comments`() =
        runBlocking {
            val timeline = Collections.synchronizedList(mutableListOf<String>())
            val runner =
                object : AgentRunner {
                    override suspend fun run(
                        prompt: String,
                        sessionId: String?,
                        workspace: Path,
                        sandboxMode: SandboxMode,
                        onSession: suspend (String) -> Unit,
                    ): AgentResult = AgentResult.Success("unused")

                    override suspend fun runControlled(
                        handle: AgentRunHandle,
                        prompt: String,
                        sessionId: String?,
                        workspace: Path,
                        sandboxMode: SandboxMode,
                        onSession: suspend (String) -> Unit,
                    ): AgentResult {
                        handle.onRunEvent(
                            AgentRunEvent(
                                AgentRunEvent.Kind.START,
                                threadId = "t1",
                                turnId = "r1",
                            )
                        )
                        handle.onRunEvent(
                            AgentRunEvent(
                                AgentRunEvent.Kind.TEXT_END,
                                itemId = "c1",
                                text = "已找到根因在队列溢出，准备修复并验证。",
                                threadId = "t1",
                                turnId = "r1",
                                commentary = true,
                            )
                        )
                        delay(50)
                        return AgentResult.Success("最终结案结论")
                    }

                    override fun close() {}
                }
            val cards =
                object : CardReplies {
                    override suspend fun create(route: ReplyRoute) =
                        CardReference(route.messageId, "card-${route.messageId}", route.chatId)

                    override suspend fun progress(card: CardReference, progress: AgentProgress) {}

                    override suspend fun finish(
                        card: CardReference,
                        text: String,
                        process: String,
                        status: String,
                    ): Boolean {
                        timeline += "final:$text"
                        return true
                    }
                }
            val desktop = DesktopHistory(temp.resolve("desktop.json"))
            val desktopChatId = UUID.randomUUID().toString()
            val desktopRequestId = UUID.randomUUID().toString()
            desktop.create(desktopChatId)
            val service =
                ChatService(
                    runner,
                    SessionStore(temp.resolve("sessions.json")),
                    { chat, _ ->
                        SessionKey("app", chat, temp.toString(), temp.resolve("backend").toString())
                    },
                    cardReplies = cards,
                    localReplies = desktop,
                    commentaryMode = CommentaryMode.THROTTLED,
                    sender =
                        ReplySender { route, text ->
                            timeline +=
                                if (route.documentComment != null) {
                                    "comment:$text"
                                } else {
                                    "im:$text"
                                }
                            CompletableFuture.completedFuture(Unit)
                        },
                )
            service.use { svc ->
                withTimeout(5_000) { svc.accept(ReplyRoute("oc-1", "om-1"), "修一下").await() }
                assertEquals(
                    listOf("im:已找到根因在队列溢出，准备修复并验证。", "final:最终结案结论"),
                    timeline.toList(),
                )
                timeline.clear()

                val docRoute =
                    ReplyRoute(
                        "oc-1",
                        "doc-comment:file:c1:",
                        DocumentCommentTarget("docx", "file", "c1", null),
                    )
                withTimeout(5_000) { svc.accept(docRoute, "评论里修一下").await() }
                assertEquals(listOf("comment:最终结案结论"), timeline.toList())

                desktop.enqueue(desktopChatId, desktopRequestId, "桌面端测试")
                withTimeout(5_000) {
                    svc.acceptLocal(
                            ReplyRoute(
                                "desktop:$desktopChatId",
                                desktopRequestId,
                                origin = ReplyOrigin.DESKTOP,
                            ),
                            "桌面端测试",
                            MessageInput("local", inputId = desktopRequestId, platformName = "桌面"),
                        )
                        .await()
                }
                val selected = desktop.snapshot(desktopChatId).getAsJsonObject("selected")
                val request = selected.getAsJsonArray("requests").first().asJsonObject
                val notes = request.getAsJsonArray("notes").map { it.asString }
                assertEquals(listOf("已找到根因在队列溢出，准备修复并验证。"), notes)
                assertEquals("最终结案结论", request.string("answer"))
            }
        }

    @Test
    fun `config store defaults roundtrips and validates commentary mode`() {
        val store = ConfigStore(temp.resolve("config.json"))
        Files.writeString(
            store.path,
            """{"appId":"cli_test","appSecret":"secret","allowedUserId":"ou_user","tenant":"feishu"}""",
        )
        assertEquals("throttled", store.load()!!.commentaryMode)

        for (mode in listOf("throttled", "all", "off")) {
            store.save(
                BridgeConfig("cli_test", "secret", "ou_user", "feishu", commentaryMode = mode)
            )
            assertEquals(mode, store.load()!!.commentaryMode)
        }
        assertFailsWith<IllegalArgumentException> {
            store.save(
                BridgeConfig("cli_test", "secret", "ou_user", "feishu", commentaryMode = "invalid")
            )
        }
    }
}
