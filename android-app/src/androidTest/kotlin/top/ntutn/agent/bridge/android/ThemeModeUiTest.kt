package top.ntutn.agent.bridge.android

import android.app.Application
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
import androidx.datastore.preferences.core.edit
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
    fun themeSettingsViewModelPersistsSelection() = runBlocking {
        val application =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as Application
        val dataStore = application.appPreferencesDataStore
        val previous = dataStore.data.first()[AppPreferencesStore.KEY_THEME_MODE]
        try {
            dataStore.edit { it.remove(AppPreferencesStore.KEY_THEME_MODE) }
            val first = ThemeSettingsViewModel(application)
            assertEquals(ThemeMode.SYSTEM, withTimeout(5_000) { first.mode.first { it == ThemeMode.SYSTEM } })

            first.select(ThemeMode.DARK)
            assertEquals(ThemeMode.DARK, withTimeout(5_000) { first.mode.first { it == ThemeMode.DARK } })

            val restored = ThemeSettingsViewModel(application)
            assertEquals(ThemeMode.DARK, withTimeout(5_000) { restored.mode.first { it == ThemeMode.DARK } })

            restored.select(ThemeMode.LIGHT)
            val restoredLight = ThemeSettingsViewModel(application)
            assertEquals(
                ThemeMode.LIGHT,
                withTimeout(5_000) { restoredLight.mode.first { it == ThemeMode.LIGHT } },
            )
        } finally {
            dataStore.edit { preferences ->
                if (previous == null) {
                    preferences.remove(AppPreferencesStore.KEY_THEME_MODE)
                } else {
                    preferences[AppPreferencesStore.KEY_THEME_MODE] = previous
                }
            }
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
