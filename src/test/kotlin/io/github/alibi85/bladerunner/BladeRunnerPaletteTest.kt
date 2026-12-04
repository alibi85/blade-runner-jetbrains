package io.github.alibi85.bladerunner

import io.github.alibi85.bladerunner.BladeRunnerPalette.GlowTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BladeRunnerPaletteTest {

    @Test
    fun glowingAccentTiersMatchCalibration() {
        assertEquals(GlowTier.WIDEST, BladeRunnerPalette.tierFor(0x72E7CC))
        assertEquals(GlowTier.WIDEST, BladeRunnerPalette.tierFor(0xFF72E7CC.toInt()))
        assertEquals(GlowTier.STRONG, BladeRunnerPalette.tierFor(0xFF83A8))
        assertEquals(GlowTier.STRONG, BladeRunnerPalette.tierFor(0xFF876D))
        assertEquals(GlowTier.STRONG, BladeRunnerPalette.tierFor(0xFF5266))
        assertEquals(GlowTier.BALANCED, BladeRunnerPalette.tierFor(0xFFD088))
        assertEquals(GlowTier.BALANCED, BladeRunnerPalette.tierFor(0xF0B040))
        assertEquals(GlowTier.STRONG, BladeRunnerPalette.tierFor(0xFEF998))
        assertEquals(GlowTier.STRONG, BladeRunnerPalette.tierFor(0xFEF998, isItalic = false))
        assertEquals(GlowTier.SUBTLE, BladeRunnerPalette.tierFor(0xFEF998, isItalic = true))
        assertEquals(GlowTier.WIDEST, BladeRunnerPalette.tierFor(0x20C8B0, isItalic = true))
        assertEquals(GlowTier.SHIMMER, BladeRunnerPalette.tierFor(0x55A2FF))
    }

    @Test
    fun nonAccentTokensStayCrisp() {
        val crisp = intArrayOf(
            0xE8EEF5, // foreground / identifiers / variables
            0xAEE6FC, // properties / struct fields
            0xFCEEA8, // strings
            0x606870, // comments
            0x8090A0, // delimiters / muted
            0x404850, // inactive line numbers
            0xFF6090, // link text (intentionally crisp, matching Ghostty shader)
            0xFFFFFF, // bright white
            0x141A28, // editor background
        )
        for (rgb in crisp) {
            assertNull("Expected 0x${rgb.toString(16)} to remain crisp", BladeRunnerPalette.tierFor(rgb))
        }
    }

    @Test
    fun schemeNameDetectionHandlesUserCustomizedCopy() {
        assertTrue(BladeRunnerPalette.isBladeRunnerScheme("Blade Runner"))
        assertTrue(BladeRunnerPalette.isBladeRunnerScheme("_@user_Blade Runner"))
        assertTrue(BladeRunnerPalette.isBladeRunnerScheme("Blade Runner copy"))
        assertFalse(BladeRunnerPalette.isBladeRunnerScheme("Darcula"))
        assertFalse(BladeRunnerPalette.isBladeRunnerScheme("Islands Dark"))
        assertFalse(BladeRunnerPalette.isBladeRunnerScheme(null))
    }
}
