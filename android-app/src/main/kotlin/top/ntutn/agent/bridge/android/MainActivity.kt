package top.ntutn.agent.bridge.android

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

class MainActivity : ComponentActivity() {
    private val model by viewModels<AuthViewModel>()
    private val updates by viewModels<AppUpdateViewModel>()
    private val themeSettings by viewModels<ThemeSettingsViewModel>()
    private var resumed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by model.state.collectAsState()
            val imageSession by model.imageSession.collectAsState()
            val themeMode by themeSettings.mode.collectAsState()
            val darkTheme = resolveDarkTheme(themeMode, isSystemInDarkTheme())
            val themeController =
                remember(themeMode, themeSettings) {
                    ThemeModeController(themeMode, themeSettings::select)
                }
            DisposableEffect(darkTheme) {
                val barStyle =
                    if (darkTheme) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
                onDispose {}
            }
            CompositionLocalProvider(
                LocalAppUpdates provides updates.controller,
                LocalBridgeImageLoader provides model.imageLoader,
                LocalChatImageSession provides imageSession,
                LocalThemeMode provides themeController,
            ) {
                BridgeTheme(themeMode = themeMode) {
                    if (state.session == null) {
                        AuthScreen(state, model::signIn, model::refreshSession, model::signOut)
                    } else {
                        val chat by model.chat.state.collectAsState()
                        ChatScreen(state, chat, model.chat, model::refreshSession, model::signOut)
                    }
                    AppUpdateHost(updates.controller, this@MainActivity, resumed)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updates.checkOnStart()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        model.setForeground(true)
    }

    override fun onStop() {
        model.setForeground(false)
        super.onStop()
    }
}
