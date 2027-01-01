package top.ntutn.agent.bridge.android

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ThemeMode(
    val storageValue: String,
    val label: String,
    val description: String,
    val testTag: String,
) {
    SYSTEM("system", "系统", "跟随系统主题", "bridge_theme_system"),
    LIGHT("light", "浅色", "浅色主题", "bridge_theme_light"),
    DARK("dark", "深色", "深色主题", "bridge_theme_dark");

    companion object {
        fun fromStorageValue(value: String?): ThemeMode =
            entries.firstOrNull { it.storageValue == value } ?: SYSTEM
    }
}

internal fun resolveDarkTheme(mode: ThemeMode, systemDarkTheme: Boolean): Boolean =
    when (mode) {
        ThemeMode.SYSTEM -> {
            systemDarkTheme
        }
        ThemeMode.LIGHT -> {
            false
        }
        ThemeMode.DARK -> {
            true
        }
    }

internal class ThemeModeController(val mode: ThemeMode, val select: (ThemeMode) -> Unit)

internal val LocalThemeMode = staticCompositionLocalOf { ThemeModeController(ThemeMode.SYSTEM) {} }

internal class ThemeSettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences =
        application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val mutableMode =
        MutableStateFlow(ThemeMode.fromStorageValue(preferences.getString(KEY_THEME_MODE, null)))
    val mode = mutableMode.asStateFlow()

    fun select(mode: ThemeMode) {
        if (mutableMode.value != mode) {
            preferences.edit().putString(KEY_THEME_MODE, mode.storageValue).apply()
            mutableMode.value = mode
        }
    }

    internal companion object {
        const val PREFERENCES_NAME = "appearance"
        const val KEY_THEME_MODE = "theme_mode"
    }
}

@Composable
internal fun ThemeModeSelector(
    modifier: Modifier = Modifier,
    mode: ThemeMode = LocalThemeMode.current.mode,
    onSelect: (ThemeMode) -> Unit = LocalThemeMode.current.select,
) {
    val options = ThemeMode.entries
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "外观主题",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            options.forEachIndexed { index, option ->
                SegmentedButton(
                    selected = mode == option,
                    onClick = { onSelect(option) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                    modifier =
                        Modifier.testTag(option.testTag).semantics {
                            contentDescription = option.description
                        },
                ) {
                    Text(option.label, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}
