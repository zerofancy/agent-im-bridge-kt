package top.ntutn.agent.bridge.android

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Brand palette derived from the Agent Bridge teal icon (#247565) and desktop workbench surfaces.
internal val BridgeLightColorScheme =
    lightColorScheme(
        primary = Color(0xFF247565),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFC2EDE1),
        onPrimaryContainer = Color(0xFF052620),
        secondary = Color(0xFF4A635C),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFCDE8DF),
        onSecondaryContainer = Color(0xFF06201A),
        tertiary = Color(0xFF426278),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFC7E7FF),
        onTertiaryContainer = Color(0xFF001E2E),
        error = Color(0xFFBA1A1A),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFDAD6),
        onErrorContainer = Color(0xFF410002),
        background = Color(0xFFF9FAF7),
        onBackground = Color(0xFF203330),
        surface = Color(0xFFF9FAF7),
        onSurface = Color(0xFF203330),
        surfaceVariant = Color(0xFFDDE5E0),
        onSurfaceVariant = Color(0xFF485751),
        outline = Color(0xFF717F79),
        outlineVariant = Color(0xFFC1CBC6),
        scrim = Color(0xFF000000),
        inverseSurface = Color(0xFF2C3633),
        inverseOnSurface = Color(0xFFEDF2EE),
        inversePrimary = Color(0xFF8AD6C3),
        surfaceTint = Color(0xFF247565),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF3F6F2),
        surfaceContainer = Color(0xFFEDF1EB),
        surfaceContainerHigh = Color(0xFFE7ECE6),
        surfaceContainerHighest = Color(0xFFE1E6E0),
    )

internal val BridgeDarkColorScheme =
    darkColorScheme(
        primary = Color(0xFF8AD6C3),
        onPrimary = Color(0xFF00382E),
        primaryContainer = Color(0xFF005144),
        onPrimaryContainer = Color(0xFFB3EDE0),
        secondary = Color(0xFFB1CCC3),
        onSecondary = Color(0xFF1D352E),
        secondaryContainer = Color(0xFF334B44),
        onSecondaryContainer = Color(0xFFCDE8DF),
        tertiary = Color(0xFFAACBE3),
        onTertiary = Color(0xFF103447),
        tertiaryContainer = Color(0xFF2A4A5F),
        onTertiaryContainer = Color(0xFFC7E7FF),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF93000A),
        onErrorContainer = Color(0xFFFFDAD6),
        background = Color(0xFF101513),
        onBackground = Color(0xFFE1E6E2),
        surface = Color(0xFF101513),
        onSurface = Color(0xFFE1E6E2),
        surfaceVariant = Color(0xFF3F4945),
        onSurfaceVariant = Color(0xFFBFC9C4),
        outline = Color(0xFF89938E),
        outlineVariant = Color(0xFF3F4945),
        scrim = Color(0xFF000000),
        inverseSurface = Color(0xFFE1E6E2),
        inverseOnSurface = Color(0xFF2C322F),
        inversePrimary = Color(0xFF247565),
        surfaceTint = Color(0xFF8AD6C3),
        surfaceContainerLowest = Color(0xFF0B0F0E),
        surfaceContainerLow = Color(0xFF181D1B),
        surfaceContainer = Color(0xFF1C211F),
        surfaceContainerHigh = Color(0xFF262B29),
        surfaceContainerHighest = Color(0xFF313634),
    )

internal fun bridgeColorScheme(darkTheme: Boolean): ColorScheme =
    if (darkTheme) {
        BridgeDarkColorScheme
    } else {
        BridgeLightColorScheme
    }

@Composable
internal fun BridgeTheme(
    themeMode: ThemeMode = LocalThemeMode.current.mode,
    content: @Composable () -> Unit,
) {
    val darkTheme = resolveDarkTheme(themeMode, isSystemInDarkTheme())
    MaterialTheme(colorScheme = bridgeColorScheme(darkTheme), content = content)
}
