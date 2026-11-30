package top.ntutn.agent.bridge.backend

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*

/** Explicit opt-in: validates the installed CLI with the current account, never a Feishu bot. */
@EnabledIfEnvironmentVariable(named = "DOUBAO_ACP_LIVE_TEST", matches = "1")
class DoubaoAcpLiveTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `real ACP keeps context across idle rotation and exposes structured tools`(): Unit =
        runBlocking {
            val mode = SandboxMode.FULL_ACCESS
            val root = temp.resolve("runtime")
            val workspace = Files.createDirectory(temp.resolve("workspace"))
            val events = CopyOnWriteArrayList<AgentRunEvent>()
            DoubaoAcpRunner(
                    BackendSpec(
                        BackendId.DOUBAO,
                        System.getenv("DOUBAO_BINARY")?.takeIf { it.isNotBlank() } ?: "doubao",
                        root,
                    ),
                    mode,
                    1,
                )
                .use { runner ->
                    runner.checkAvailable()
                    val first =
                        assertIs<AgentResult.Success>(
                            runner.runControlled(
                                AgentRunHandle().apply { onRunEvent = { events += it } },
                                "这是 ACP 验证。记住校验词 ACP_LIVE_2716。不要调用工具，只回复 READY。",
                                null,
                                workspace,
                                mode,
                            ) {}
                        )
                    val second =
                        assertIs<AgentResult.Success>(
                            runner.runControlled(
                                AgentRunHandle().apply { onRunEvent = { events += it } },
                                "不要调用工具，只回复上一轮要求记住的校验词。",
                                first.sessionId,
                                workspace,
                                mode,
                            ) {}
                        )
                    assertTrue(second.text.contains("ACP_LIVE_2716"))
                    val third =
                        assertIs<AgentResult.Success>(
                            runner.runControlled(
                                AgentRunHandle().apply { onRunEvent = { events += it } },
                                "请用 Bash 执行 printf ACP_LIVE_TOOL，不要写文件和联网。执行完只回复 TOOL_DONE。",
                                first.sessionId,
                                workspace,
                                mode,
                            ) {}
                        )
                    assertTrue(third.text.contains("TOOL_DONE"))
                    assertTrue(events.any { it.kind == AgentRunEvent.Kind.TOOL_START })
                    assertTrue(events.any { it.kind == AgentRunEvent.Kind.TOOL_END })
                    assertTrue(events.any { it.kind == AgentRunEvent.Kind.START })
                }
        }
}
