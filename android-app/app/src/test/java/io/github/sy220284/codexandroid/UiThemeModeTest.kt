package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class UiThemeModeTest {
    @Test fun existingChoiceIsMigratedAndNewInstallFollowsSystem() {
        assertEquals(UiThemeMode.Dark, UiThemeMode.restore(null, true))
        assertEquals(UiThemeMode.Light, UiThemeMode.restore(null, false))
        assertEquals(UiThemeMode.System, UiThemeMode.restore(null, null))
        assertEquals(UiThemeMode.System, UiThemeMode.restore("System", true))
    }

    @Test fun onlySystemChoiceChangesWithDevice() {
        for (system in listOf(false, true)) {
            assertEquals(system, UiThemeMode.System.isDark(system))
            assertFalse(UiThemeMode.Light.isDark(system))
            assertTrue(UiThemeMode.Dark.isDark(system))
        }
        val original = UiPreferences.themeMode.value
        try {
            for (dark in listOf(false, true)) {
                val preview = themePreviewPalette(dark)
                UiPreferences.setThemeMode(if (dark) UiThemeMode.Dark else UiThemeMode.Light)
                assertEquals(Ink.canvas, preview.background)
                assertEquals(Ink.parchment, preview.foreground)
                assertEquals(Ink.coral, preview.accent)
            }
        } finally { UiPreferences.setThemeMode(original) }
    }
}
