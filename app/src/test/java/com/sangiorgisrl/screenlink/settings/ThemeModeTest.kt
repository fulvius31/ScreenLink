package com.sangiorgisrl.screenlink.settings

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The appearance choice is a preference, not a guess: System must follow the
 * phone, and the pinned modes must ignore it. A wrong answer here is visible on
 * every screen, so the mapping is pinned separately from the UI.
 */
class ThemeModeTest {

    @Test
    fun `system follows the phone`() {
        assertTrue(ThemeMode.SYSTEM.isDark(systemDark = true))
        assertFalse(ThemeMode.SYSTEM.isDark(systemDark = false))
    }

    @Test
    fun `pinned modes ignore the phone`() {
        assertFalse(ThemeMode.LIGHT.isDark(systemDark = true))
        assertFalse(ThemeMode.LIGHT.isDark(systemDark = false))
        assertTrue(ThemeMode.DARK.isDark(systemDark = true))
        assertTrue(ThemeMode.DARK.isDark(systemDark = false))
    }
}
