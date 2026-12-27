package top.ntutn.agent.bridge.android

import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DirectoryPickerUiTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun selectsServerDirectoryAndPreservesUnsentDraft() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val transport = FixtureTransport()
        val controller = ChatController(scope, directory.root, transport, transport)
        val auth =
            AuthUiState(DEFAULT_ADDRESS, SessionInfo("dev", Instant.parse("2026-11-10T00:00:00Z")))
        try {
            compose.setContent {
                val state by controller.state.collectAsState()
                MaterialTheme { ChatScreen(auth, state, controller, {}, {}) }
            }
            compose.runOnIdle {
                controller.openSession(
                    requireNotNull(parseServerAddress(DEFAULT_ADDRESS)),
                    "fixture",
                    "dev",
                ) {}
            }
            compose.waitUntil(5_000) { controller.state.value.conversations.isNotEmpty() }
            compose.onNodeWithTag("bridge_chat_row_$conversationId").performClick()
            compose.waitUntil(5_000) { controller.state.value.selected != null }

            compose.onNodeWithTag("bridge_chat_input").performTextInput("保留这段草稿")
            compose.onNodeWithTag("bridge_chat_change_dir").assertIsEnabled().performClick()
            compose.waitUntil(5_000) {
                !controller.directories.state.value.loading &&
                    controller.directories.state.value.currentPath == "/home/zero/Project"
            }

            compose.onNodeWithTag("bridge_dir_entry_agent-im-bridge-kt").performClick()
            compose.waitUntil(5_000) {
                !controller.directories.state.value.loading &&
                    controller.directories.state.value.currentPath ==
                        "/home/zero/Project/agent-im-bridge-kt"
            }
            compose.onNodeWithTag("bridge_dir_confirm").performClick()

            compose.waitUntil(5_000) { transport.sentPrompts.size == 1 }
            assertEquals(listOf("/cd /home/zero/Project/agent-im-bridge-kt"), transport.sentPrompts)
            compose.onNodeWithTag("bridge_chat_input").assertTextContains("保留这段草稿")
        } finally {
            scope.cancel()
        }
    }

    private class FixtureTransport : ChatTransport, DirectoryTransport {
        val sentPrompts = mutableListOf<String>()
        private val execution = ChatExecution("空闲", 0)
        private val summary = ConversationSummary(conversationId, "示例会话", 0L, execution)
        private val conversation =
            ChatConversation(
                conversationId,
                summary.title,
                "/home/zero/Project",
                execution,
                emptyList(),
            )

        override suspend fun snapshot(origin: HttpUrl, token: String, conversationId: String?) =
            ChatSnapshot(
                1L,
                "fixture",
                "dev",
                listOf(summary),
                conversation.takeIf { it.id == conversationId },
            )

        override fun events(origin: HttpUrl, token: String, conversationId: String) = flow {
            emit(snapshot(origin, token, conversationId))
            awaitCancellation()
        }

        override suspend fun create(origin: HttpUrl, token: String, id: String) =
            error("Unexpected creation")

        override suspend fun send(
            origin: HttpUrl,
            token: String,
            conversationId: String,
            requestId: String,
            prompt: String,
        ) {
            sentPrompts.add(prompt)
        }

        override suspend fun listDirectories(
            origin: HttpUrl,
            token: String,
            path: String?,
            showHidden: Boolean,
        ): DirectoryListing =
            when (path) {
                "/home/zero/Project/agent-im-bridge-kt" -> {
                    DirectoryListing(
                        path = "/home/zero/Project/agent-im-bridge-kt",
                        parent = "/home/zero/Project",
                        home = "/home/zero",
                        roots = listOf("/"),
                        separator = "/",
                        truncated = false,
                        entries = emptyList(),
                    )
                }
                else -> {
                    DirectoryListing(
                        path = "/home/zero/Project",
                        parent = "/home/zero",
                        home = "/home/zero",
                        roots = listOf("/"),
                        separator = "/",
                        truncated = false,
                        entries =
                            listOf(
                                DirectoryEntry(
                                    name = "agent-im-bridge-kt",
                                    path = "/home/zero/Project/agent-im-bridge-kt",
                                    readable = true,
                                    hidden = false,
                                )
                            ),
                    )
                }
            }
    }

    private companion object {
        const val conversationId = "d61e2f5f-675d-447a-b13d-3f7fb7bad744"
    }
}
