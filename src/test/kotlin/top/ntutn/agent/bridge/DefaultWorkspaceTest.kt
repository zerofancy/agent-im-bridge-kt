package top.ntutn.agent.bridge

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.storage.SessionKey
import top.ntutn.agent.bridge.storage.SessionStore

class DefaultWorkspaceTest {
    @TempDir lateinit var temp: Path

    private fun key(chat: String, workspace: Path, topicId: String? = null) =
        SessionKey(
            "cli_test",
            chat,
            workspace.toRealPath().toString(),
            temp.resolve("codex").toString(),
            topicId = topicId,
        )

    private fun reply(replies: List<Pair<ReplyRoute, String>>, messageId: String): String =
        replies.filter { it.first.messageId == messageId }.joinToString("\n") { it.second }

    @Test
    fun `default workspace persists and affects only unbound conversations and new topics`(): Unit =
        runBlocking {
            val defaultA = Files.createDirectory(temp.resolve("default-a")).toRealPath()
            val defaultB = Files.createDirectory(temp.resolve("default-b")).toRealPath()
            val explicit = Files.createDirectory(temp.resolve("explicit")).toRealPath()
            val rejected = Files.createDirectory(temp.resolve("rejected")).toRealPath()
            val file = temp.resolve("sessions.json")
            val validator = { path: Path ->
                if (path == rejected) {
                    throw IllegalArgumentException("rejected")
                }
            }
            val store = SessionStore(file, validator)
            val unbound = key("unbound", defaultA)
            val explicitChat = key("explicit", defaultA)
            val topicA = key("topic-group", defaultA, "omt-a")
            val explicitId = UUID.randomUUID().toString()
            store.set(unbound, UUID.randomUUID().toString())
            store.set(explicitChat, explicitId)
            store.changeWorkspace(explicitChat, explicit)
            store.set(explicitChat.copy(workspace = explicit.toString()), explicitId)
            store.set(topicA, UUID.randomUUID().toString())
            assertEquals(defaultA, store.workspace(key("topic-group", defaultA, "omt-b")))

            store.changeDefaultWorkspace(defaultB)

            assertEquals(defaultB, store.defaultWorkspace(defaultA.toString()))
            assertEquals(defaultB, store.workspace(unbound))
            assertEquals(explicit, store.workspace(explicitChat))
            assertEquals(defaultA, store.workspace(topicA))
            assertEquals(defaultB, store.workspace(key("topic-group", defaultA, "omt-new")))
            assertFailsWith<IllegalArgumentException> { store.changeDefaultWorkspace(rejected) }
            assertEquals(defaultB, store.defaultWorkspace(defaultA.toString()))
            val restored = SessionStore(file, validator)
            assertEquals(defaultB, restored.defaultWorkspace(defaultA.toString()))
            assertEquals(defaultB, restored.workspace(unbound))
            assertEquals(explicit, restored.workspace(explicitChat))
            assertEquals(defaultA, restored.workspace(topicA))
            restored.changeWorkspace(topicA, explicit)
            assertEquals(explicit, restored.workspace(key("topic-group", defaultA, "omt-later")))
        }

    @Test
    fun `default command shows and changes default workspace without entering model queue`(): Unit =
        runBlocking {
            val configured = Files.createDirectory(temp.resolve("configured")).toRealPath()
            val target = Files.createDirectory(temp.resolve("target")).toRealPath()
            val explicit = Files.createDirectory(temp.resolve("explicit")).toRealPath()
            val store = SessionStore(temp.resolve("sessions.json"))
            val calls = mutableListOf<Pair<String, Path>>()
            val replies = mutableListOf<Pair<ReplyRoute, String>>()
            val runner =
                object : AgentRunner {
                    override suspend fun run(
                        prompt: String,
                        sessionId: String?,
                        workspace: Path,
                        sandboxMode: SandboxMode,
                        onSession: suspend (String) -> Unit,
                    ): AgentResult {
                        calls += prompt to workspace
                        return AgentResult.Success("ok")
                    }

                    override fun close() {}
                }
            val sender = ReplySender { route, text ->
                replies += route to text
                CompletableFuture.completedFuture(Unit)
            }
            ChatService(
                    runner,
                    store,
                    { chatId, topicId ->
                        SessionKey(
                            "cli_test",
                            chatId,
                            configured.toString(),
                            temp.resolve("codex").toString(),
                            topicId = topicId,
                        )
                    },
                    sender = sender,
                )
                .use { svc ->
                    svc.accept(ReplyRoute("a", "show"), "/default").get(5, TimeUnit.SECONDS)
                    assertTrue(reply(replies, "show").contains("默认工作目录：$configured"))
                    assertTrue(calls.isEmpty())
                    svc.accept(ReplyRoute("a", "set"), "/default $target").get(5, TimeUnit.SECONDS)
                    assertTrue(reply(replies, "set").contains("默认工作目录已修改"))
                    assertTrue(reply(replies, "set").contains(target.toString()))
                    assertTrue(calls.isEmpty())
                    svc.accept(ReplyRoute("a", "bad"), "/default missing").get(5, TimeUnit.SECONDS)
                    assertTrue(reply(replies, "bad").contains("路径无效"))
                    assertEquals(target, store.defaultWorkspace(configured.toString()))
                    svc.accept(ReplyRoute("a", "first"), "hello").get(5, TimeUnit.SECONDS)
                    assertEquals(target, calls.single().second)
                    svc.accept(ReplyRoute("b", "cd"), "/cd $explicit").get(5, TimeUnit.SECONDS)
                    svc.accept(ReplyRoute("a", "reset"), "/default $configured")
                        .get(5, TimeUnit.SECONDS)
                    svc.accept(ReplyRoute("b", "second"), "hello").get(5, TimeUnit.SECONDS)
                    assertEquals(explicit, calls.last().second)
                }
        }

    @Test
    fun `default workspace cannot overlap environment state peer environment or releases`() {
        val env = RuntimeEnvironment(temp, "dev", "r-test")
        val ownWork = Files.createDirectory(temp.resolve("own-work"))
        val peerWork = Files.createDirectory(temp.resolve("peer-work"))
        val safe = Files.createDirectory(temp.resolve("safe"))
        JsonFiles.write(
            env.directory.resolve("runtime.json"),
            json("workspace" to ownWork.toString()),
        )
        JsonFiles.write(
            temp.resolve("environments/prod/runtime.json"),
            json("workspace" to peerWork.toString()),
        )
        env.validateDefaultWorkspace(ownWork)
        env.validateDefaultWorkspace(safe)
        for (bad in
            listOf(
                peerWork,
                temp.resolve("environments/prod"),
                env.directory.resolve("backend/codex"),
                env.directory.resolve("attachments"),
                env.root.resolve("releases/r-test/lib"),
            )) {
            assertFailsWith<IllegalArgumentException> { env.validateDefaultWorkspace(bad) }
        }
    }
}
