package top.ntutn.agent.bridge.android

import android.app.Application
import android.content.Context
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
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

class ThemeModeUiTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun switchesBetweenDarkLightAndSystemThemesInSettingsDialog() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val controller = ChatController(scope, directory.root, EmptyTransport())
        val auth =
            AuthUiState(DEFAULT_ADDRESS, SessionInfo("dev", Instant.parse("2026-11-10T00:00:00Z")))
        var mode by mutableStateOf(ThemeMode.SYSTEM)
        var observedScheme: ColorScheme? = null

        try {
            compose.setContent {
                CompositionLocalProvider(
                    LocalThemeMode provides ThemeModeController(mode) { mode = it }
                ) {
                    BridgeTheme(themeMode = mode) {
                        observedScheme = MaterialTheme.colorScheme
                        ChatScreen(auth, ChatUiState(environment = "dev"), controller, {}, {})
                    }
                }
            }

            compose.onNodeWithTag("bridge_chat_account").performClick()
            compose.onNodeWithTag(ThemeMode.SYSTEM.testTag).assertIsSelected()

            compose.onNodeWithTag(ThemeMode.DARK.testTag).performClick()
            compose.onNodeWithTag(ThemeMode.DARK.testTag).assertIsSelected()
            compose.runOnIdle {
                assertEquals(ThemeMode.DARK, mode)
                assertEquals(BridgeDarkColorScheme, observedScheme)
            }

            compose.onNodeWithTag(ThemeMode.LIGHT.testTag).performClick()
            compose.onNodeWithTag(ThemeMode.LIGHT.testTag).assertIsSelected()
            compose.runOnIdle {
                assertEquals(ThemeMode.LIGHT, mode)
                assertEquals(BridgeLightColorScheme, observedScheme)
            }

            compose.onNodeWithTag(ThemeMode.SYSTEM.testTag).performClick()
            compose.onNodeWithTag(ThemeMode.SYSTEM.testTag).assertIsSelected()
            compose.runOnIdle { assertEquals(ThemeMode.SYSTEM, mode) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun themeSettingsViewModelPersistsSelection() {
        val application =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as Application
        val preferences =
            application.getSharedPreferences(
                ThemeSettingsViewModel.PREFERENCES_NAME,
                Context.MODE_PRIVATE,
            )
        val previous = preferences.getString(ThemeSettingsViewModel.KEY_THEME_MODE, null)
        try {
            preferences.edit().remove(ThemeSettingsViewModel.KEY_THEME_MODE).commit()
            val first = ThemeSettingsViewModel(application)
            assertEquals(ThemeMode.SYSTEM, first.mode.value)

            first.select(ThemeMode.DARK)
            assertEquals(ThemeMode.DARK, first.mode.value)

            val restored = ThemeSettingsViewModel(application)
            assertEquals(ThemeMode.DARK, restored.mode.value)

            restored.select(ThemeMode.LIGHT)
            val restoredLight = ThemeSettingsViewModel(application)
            assertEquals(ThemeMode.LIGHT, restoredLight.mode.value)
        } finally {
            val editor = preferences.edit()
            if (previous == null) {
                editor.remove(ThemeSettingsViewModel.KEY_THEME_MODE)
            } else {
                editor.putString(ThemeSettingsViewModel.KEY_THEME_MODE, previous)
            }
            editor.commit()
        }
    }

    private class EmptyTransport : ChatTransport {
        override suspend fun snapshot(origin: HttpUrl, token: String, conversationId: String?) =
            ChatSnapshot(1L, "fixture", "dev", emptyList(), null)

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
        ) = error("Unexpected send")
    }
}
