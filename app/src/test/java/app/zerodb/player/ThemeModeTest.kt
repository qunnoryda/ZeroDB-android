package app.zerodb.player

import org.junit.Assert.*
import org.junit.Test

class ThemeModeTest {
    @Test fun followsSystemOnlyInAutomaticMode() {
        for (dark in listOf(true, false)) {
            assertEquals(dark, ThemeMode.System.isDark(dark))
            assertTrue(ThemeMode.Dark.isDark(dark))
            assertFalse(ThemeMode.Light.isDark(dark))
        }
    }

    @Test fun restoresChoiceOrUsesSystem() {
        for (mode in ThemeMode.entries) assertEquals(mode, ThemeMode.restore(mode.name))
        assertEquals(ThemeMode.System, ThemeMode.restore(null))
        assertEquals(ThemeMode.System, ThemeMode.restore("unknown"))
    }
}
