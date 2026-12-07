package io.github.alibi85.bladerunner.render

import io.github.alibi85.bladerunner.BladeRunnerPalette.GlowTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Font
import java.awt.font.FontRenderContext
import java.awt.geom.AffineTransform

class GaussianBlurAndMaskTest {

    @Test
    fun gaussianKernelIsSymmetricAndNormalized() {
        val k = GaussianBlur.kernel(4.0f)
        assertTrue("Kernel should have odd length", k.size % 2 == 1)
        val sum = k.sum()
        assertEquals(1.0f, sum, 1e-4f)
        for (i in 0 until k.size / 2) {
            assertEquals(k[i], k[k.size - 1 - i], 1e-6f)
        }
    }

    @Test
    fun renderProducesOuterHaloWithInnerMoatAndScalesAt2x() {
        val font = Font(Font.MONOSPACED, Font.PLAIN, 14)
        val frc = FontRenderContext(AffineTransform(), true, true)
        val gv = font.createGlyphVector(frc, "M")
        val outline = gv.getGlyphOutline(0)

        val mask1x = GlowMaskRenderer.render(
            outline = outline,
            ppemDevicePx = 14f,
            tier = GlowTier.WIDEST,
            argb = 0x72E7CC,
            sysScale = 1f,
        )
        val mask2x = GlowMaskRenderer.render(
            outline = outline,
            ppemDevicePx = 28f,
            tier = GlowTier.WIDEST,
            argb = 0x72E7CC,
            sysScale = 2f,
        )

        assertNotNull(mask1x)
        assertNotNull(mask2x)
        mask1x!!
        mask2x!!

        // 2x mask should be ~2x dimensions in device pixels
        assertTrue("2x width (${mask2x.width}) should be > 1.7x of 1x width (${mask1x.width})", mask2x.width > mask1x.width * 1.7)
        assertTrue("2x height (${mask2x.height}) should be > 1.7x of 1x height (${mask1x.height})", mask2x.height > mask1x.height * 1.7)

        // Verify non-zero translucent halo pixels exist in the mask
        var haloPixels = 0
        var maxAlpha = 0
        for (y in 0 until mask2x.height) {
            for (x in 0 until mask2x.width) {
                val a = (mask2x.image.getRGB(x, y) ushr 24) and 0xFF
                if (a > 0) haloPixels++
                if (a > maxAlpha) maxAlpha = a
            }
        }
        assertTrue("Expected substantial halo pixel coverage, got $haloPixels", haloPixels > 200)
        assertTrue("Expected visible peak halo alpha, got $maxAlpha", maxAlpha in 20..240)
    }

    @Test
    fun atlasCachesAndEvictsCleanly() {
        val atlas = GlyphGlowAtlas(maxEntries = 2)
        val font = Font(Font.MONOSPACED, Font.PLAIN, 14)
        val frc = FontRenderContext(AffineTransform(), true, true)

        for (ch in listOf("A", "B", "A", "C")) {
            val gv = font.createGlyphVector(frc, ch)
            atlas.getOrRender(
                glyphCode = gv.getGlyphCode(0),
                font = font,
                rgb = 0x72E7CC,
                tier = GlowTier.WIDEST,
                sysScale = 2f,
                intensityPercent = 100,
                spreadPercent = 100,
                glyphTransform = null,
            ) { gv.getGlyphOutline(0) }
        }

        assertEquals(1L, atlas.hits)
        assertEquals(3L, atlas.misses)
        assertEquals(2, atlas.size)
        atlas.clear()
        assertEquals(0, atlas.size)
        assertEquals(0L, atlas.bytes)
    }

    @Test
    fun atlasIsolatesTransformedFontAndCachesEmptyGlyphOutlines() {
        val atlas = GlyphGlowAtlas(maxEntries = 16)
        val plain = Font(Font.MONOSPACED, Font.PLAIN, 14)
        val sheared = plain.deriveFont(AffineTransform.getShearInstance(-0.22, 0.0))
        val frc = FontRenderContext(AffineTransform(), true, true)

        val gvPlain = plain.createGlyphVector(frc, "A")
        val gvSheared = sheared.createGlyphVector(frc, "A")
        val maskPlain = atlas.getOrRender(gvPlain.getGlyphCode(0), plain, 0x65FFBC, GlowTier.WIDEST, 2f, 100, 100, null) {
            gvPlain.getGlyphOutline(0)
        }
        val maskSheared = atlas.getOrRender(gvSheared.getGlyphCode(0), sheared, 0x65FFBC, GlowTier.WIDEST, 2f, 100, 100, null) {
            gvSheared.getGlyphOutline(0)
        }
        assertNotNull(maskPlain)
        assertNotNull(maskSheared)
        assertTrue("Sheared font must not collide with plain font in GlyphGlowAtlas", maskPlain !== maskSheared)

        // Space glyph has empty outline -> returns null and caches null sentinel (subsequent lookup is a hit)
        val gvSpace = plain.createGlyphVector(frc, " ")
        val firstSpace = atlas.getOrRender(gvSpace.getGlyphCode(0), plain, 0x65FFBC, GlowTier.WIDEST, 2f, 100, 100, null) {
            gvSpace.getGlyphOutline(0)
        }
        val hitsBefore = atlas.hits
        val secondSpace = atlas.getOrRender(gvSpace.getGlyphCode(0), plain, 0x65FFBC, GlowTier.WIDEST, 2f, 100, 100, null) {
            gvSpace.getGlyphOutline(0)
        }
        assertEquals(null, firstSpace)
        assertEquals(null, secondSpace)
        assertEquals(hitsBefore + 1, atlas.hits)
    }
}
