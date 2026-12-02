package com.eddyizm.tempus.homemusic

import com.eddyizm.tempus.helper.ThemeHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeDefaultsTest {
    @Test
    fun hubAccentUsesNoMuteViolet() {
        assertEquals("HEX:#BD93F9", HomeDefaults.HUB_ACCENT)
    }

    @Test
    fun legacyGreenAccentMigratesOnlyWhenNotCustomized() {
        assertTrue(HomeDefaults.shouldMigrateLegacyAccent(dynamicColorAccent = false, currentAccent = "HEX:#1ED760"))
        assertTrue(HomeDefaults.shouldMigrateLegacyAccent(dynamicColorAccent = false, currentAccent = "hex:#1ed760"))

        // Manual choices must remain untouched
        assertFalse(HomeDefaults.shouldMigrateLegacyAccent(dynamicColorAccent = true, currentAccent = "HEX:#1ED760"))
        assertFalse(HomeDefaults.shouldMigrateLegacyAccent(dynamicColorAccent = false, currentAccent = "HEX:#1976D2"))
        assertFalse(HomeDefaults.shouldMigrateLegacyAccent(dynamicColorAccent = false, currentAccent = HomeDefaults.HUB_ACCENT))
        assertFalse(HomeDefaults.shouldMigrateLegacyAccent(dynamicColorAccent = false, currentAccent = null))
    }

    @Test
    fun curatedAuroraPaletteAppliesOnlyForNoMuteDefaultAccent() {
        assertTrue(ThemeHelper.usesNoMuteAuroraPalette(hubEnabled = true, dynamicAccent = false, colorAccent = HomeDefaults.HUB_ACCENT))
        assertTrue(ThemeHelper.usesNoMuteAuroraPalette(hubEnabled = true, dynamicAccent = false, colorAccent = "hex:#bd93f9"))

        assertFalse(ThemeHelper.usesNoMuteAuroraPalette(hubEnabled = false, dynamicAccent = false, colorAccent = HomeDefaults.HUB_ACCENT))
        assertFalse(ThemeHelper.usesNoMuteAuroraPalette(hubEnabled = true, dynamicAccent = true, colorAccent = HomeDefaults.HUB_ACCENT))
        assertFalse(ThemeHelper.usesNoMuteAuroraPalette(hubEnabled = true, dynamicAccent = false, colorAccent = "HEX:#FF5722"))
    }
}
