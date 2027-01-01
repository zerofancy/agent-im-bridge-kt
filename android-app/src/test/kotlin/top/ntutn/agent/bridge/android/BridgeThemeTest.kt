package top.ntutn.agent.bridge.android

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeThemeTest {
    @Test
    fun selectsDistinctLightAndDarkMaterial3BrandSchemes() {
        val light = bridgeColorScheme(darkTheme = false)
        val dark = bridgeColorScheme(darkTheme = true)

        assertEquals(Color(0xFF247565), light.primary)
        assertEquals(Color(0xFFF9FAF7), light.background)
        assertEquals(Color(0xFF203330), light.onSurface)
        assertEquals(Color(0xFF101513), dark.background)
        assertNotEquals(light.primary, dark.primary)
        assertNotEquals(light.surface, dark.surface)
        assertNotEquals(light.primaryContainer, dark.primaryContainer)
    }

    @Test
    fun parsesThemeModeStorageValuesWithSystemFallback() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorageValue("system"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromStorageValue("light"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromStorageValue("dark"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorageValue(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorageValue("unknown"))
    }

    @Test
    fun resolvesDarkThemeAccordingToModeAndSystemPreference() {
        assertFalse(resolveDarkTheme(ThemeMode.SYSTEM, systemDarkTheme = false))
        assertTrue(resolveDarkTheme(ThemeMode.SYSTEM, systemDarkTheme = true))
        assertFalse(resolveDarkTheme(ThemeMode.LIGHT, systemDarkTheme = false))
        assertFalse(resolveDarkTheme(ThemeMode.LIGHT, systemDarkTheme = true))
        assertTrue(resolveDarkTheme(ThemeMode.DARK, systemDarkTheme = false))
        assertTrue(resolveDarkTheme(ThemeMode.DARK, systemDarkTheme = true))
    }
}
