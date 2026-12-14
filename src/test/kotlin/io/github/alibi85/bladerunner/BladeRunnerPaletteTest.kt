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
    fun shadowColorsCompensateEveryGlowingAccentAndPreserveUnmapped() {
        val expectedShadows = listOf(
            0x72E7CC to 0x65FFBC,
            0x34BA9A to 0x2CFFA2,
            0x1DB6BD to 0x1AFFE8,
            0x20C8B0 to 0x1AFFB5,
            0xFF83A8 to 0xFF627B,
            0xFF876D to 0xFF664A,
            0xFF5266 to 0xFF3745,
            0xEB4614 to 0xFF3123,
            0xFF0040 to 0xFF1530,
            0xFF2870 to 0xFF1F4C,
            0xF2245C to 0xFF1D40,
            0xFFD088 to 0xFFB85F,
            0xF0B040 to 0xFF9D31,
            0xFEF998 to 0xFFEB6D,
            0x55A2FF to 0x4299FF,
        )
        for ((core, shadow) in expectedShadows) {
            assertEquals(shadow, BladeRunnerPalette.shadowRgbFor(core))
            assertEquals(shadow, BladeRunnerPalette.shadowRgbFor((0xFF shl 24) or core))
        }
        // Unmapped non-glowing colors return unchanged 24-bit RGB
        assertEquals(0xE8EEF5, BladeRunnerPalette.shadowRgbFor(0xFFE8EEF5.toInt()))
        assertEquals(0x123456, BladeRunnerPalette.shadowRgbFor(0x80123456.toInt()))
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

    @Test
    fun glowTiersStayWithinPeakMatchedReadabilityCeilings() {
        val ceilings = mapOf(
            GlowTier.WIDEST to Triple(0.350f, 1.08f, 2.00f),
            GlowTier.STRONG to Triple(0.340f, 0.78f, 2.40f),
            GlowTier.BALANCED to Triple(0.300f, 0.62f, 2.50f),
            GlowTier.SUBTLE to Triple(0.260f, 0.46f, 2.40f),
            GlowTier.SHIMMER to Triple(0.200f, 0.32f, 1.70f),
        )
        for ((tier, limits) in ceilings) {
            val (maxOuterR, maxOuterGain, minMoatK) = limits
            assertTrue("$tier outerR=${tier.outerR} exceeds $maxOuterR", tier.outerR <= maxOuterR)
            assertTrue("$tier outerGain=${tier.outerGain} exceeds peak-matched ceiling $maxOuterGain", tier.outerGain <= maxOuterGain)
            assertTrue("$tier moatK=${tier.moatK} fell below sharpening floor $minMoatK", tier.moatK >= minMoatK)
        }
    }
}
