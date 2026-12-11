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
    fun renderPaintsObsidianMoatUnderHaloForDiffReadability() {
        val font = Font(Font.MONOSPACED, Font.PLAIN, 14)
        val frc = FontRenderContext(AffineTransform(), true, true)
        val gv = font.createGlyphVector(frc, "M")
        val outline = gv.getGlyphOutline(0)

        val mask = GlowMaskRenderer.render(
            outline = outline,
            ppemDevicePx = 28f,
            tier = GlowTier.WIDEST,
            argb = 0x65FFBC,
            sysScale = 2f,
        )
        assertNotNull(mask)
        mask!!

        // At least some pixels inside the moat zone must carry dark obsidian (#141A28) premultiplied RGB
        // with high alpha (~0.85..0.92), carving stroke separation on tinted diff backgrounds while
        // remaining an exact identity over #141A28.
        var obsidianMoatPixels = 0
        for (y in 0 until mask.height) {
            for (x in 0 until mask.width) {
                val argb = mask.image.getRGB(x, y)
                val a = (argb ushr 24) and 0xFF
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                if (a >= 200 && r <= 30 && g <= 40 && b <= 55) {
                    obsidianMoatPixels++
                }
            }
        }
        assertTrue(
            "Expected painted obsidian (#141A28) moat pixels inside glyph stroke zone, got $obsidianMoatPixels",
            obsidianMoatPixels > 20,
        )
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

    @Test
    fun atlasEvictionStressAndRunCacheTooLargeSentinelStayConsistent() {
        val atlas = GlyphGlowAtlas(maxEntries = 8)
        val font = Font(Font.MONOSPACED, Font.PLAIN, 14)
        val frc = FontRenderContext(AffineTransform(), true, true)
        val gv = font.createGlyphVector(frc, "ABCDEFGH")
        val rotated = AffineTransform.getRotateInstance(0.15)

        // Stress fast-path Clock eviction + Knuth backward-shift probe chains + slow-cache transformed glyphs
        var maxMaskBytes = 0L
        for (i in 0 until 200) {
            val gIdx = i % gv.numGlyphs
            val rgb = 0x100000 + (i * 7919 and 0x0FFFFF)
            val tx = if (i % 11 == 0) rotated else null
            val mask = atlas.getOrRender(gv.getGlyphCode(gIdx), font, rgb, GlowTier.WIDEST, 1f, 100, 100, tx) {
                gv.getGlyphOutline(gIdx)
            }
            assertNotNull(mask)
            if (mask!!.bytes > maxMaskBytes) maxMaskBytes = mask.bytes.toLong()
            assertTrue("size ${atlas.size} exceeded maxEntries 8", atlas.size <= 8)
            assertTrue("bytes ${atlas.bytes} went negative", atlas.bytes >= 0L)
            assertTrue(
                "bytes ${atlas.bytes} drifted above size(${atlas.size}) * maxMaskBytes($maxMaskBytes)",
                atlas.bytes <= atlas.size * maxMaskBytes,
            )
        }
        atlas.clear()
        assertEquals(0, atlas.size)
        assertEquals(0L, atlas.bytes)

        // getOrRenderRun hit + miss accounting
        val runAtlas = GlyphGlowAtlas(maxEntries = 64)
        val word = font.createGlyphVector(frc, "const")
        val codes = IntArray(word.numGlyphs)
        val pos = FloatArray(word.numGlyphs * 2)
        word.getGlyphCodes(0, word.numGlyphs, codes)
        word.getGlyphPositions(0, word.numGlyphs, pos)

        val run1 = runAtlas.getOrRenderRun(word, word.numGlyphs, codes, pos, font, 0x55A2FF, GlowTier.WIDEST, 1f)
        assertNotNull(run1)
        assertTrue(run1 !== GlyphGlowAtlas.RUN_TOO_LARGE)
        val bytesAfterRun = runAtlas.bytes
        val missesAfterRun = runAtlas.misses
        val run2 = runAtlas.getOrRenderRun(word, word.numGlyphs, codes, pos, font, 0x55A2FF, GlowTier.WIDEST, 1f)
        assertTrue("Second getOrRenderRun should return cached instance", run1 === run2)
        assertEquals(missesAfterRun, runAtlas.misses)
        assertEquals(bytesAfterRun, runAtlas.bytes)

        // Long run (30 glyphs @ 3x) exceeds MAX_RUN_WIDTH -> returns RUN_TOO_LARGE without inflating bytes
        val longWord = font.createGlyphVector(frc, "registerHighlightingPassFactor")
        val lCodes = IntArray(longWord.numGlyphs)
        val lPos = FloatArray(longWord.numGlyphs * 2)
        longWord.getGlyphCodes(0, longWord.numGlyphs, lCodes)
        longWord.getGlyphPositions(0, longWord.numGlyphs, lPos)
        val tooWide1 = runAtlas.getOrRenderRun(longWord, longWord.numGlyphs, lCodes, lPos, font, 0x72E7CC, GlowTier.WIDEST, 3f)
        assertTrue(tooWide1 === GlyphGlowAtlas.RUN_TOO_LARGE)
        val bytesAfterWide = runAtlas.bytes
        val missesAfterWide = runAtlas.misses
        val tooWide2 = runAtlas.getOrRenderRun(longWord, longWord.numGlyphs, lCodes, lPos, font, 0x72E7CC, GlowTier.WIDEST, 3f)
        assertTrue(tooWide2 === GlyphGlowAtlas.RUN_TOO_LARGE)
        assertEquals(bytesAfterWide, runAtlas.bytes)
        assertEquals(missesAfterWide, runAtlas.misses)

        // Post-render RUN_TOO_LARGE path: pick longest string of 'M' whose baseline span <= 576 at 3x so halo padding pushes rw > 576.
        var paddedWord = "M"
        var paddedSpan = 0
        for (len in 2..30) {
            val candidate = "M".repeat(len)
            val cg = font.createGlyphVector(frc, candidate)
            val cp = FloatArray(cg.numGlyphs * 2)
            cg.getGlyphPositions(0, cg.numGlyphs, cp)
            var minDx = 0
            var maxDx = 0
            val p0x = cp[0]
            for (k in 0 until cg.numGlyphs) {
                val dx = kotlin.math.round((cp[k * 2] - p0x) * 3f).toInt()
                if (dx < minDx) minDx = dx else if (dx > maxDx) maxDx = dx
            }
            if (maxDx - minDx <= 576) {
                paddedWord = candidate
                paddedSpan = maxDx - minDx
            } else {
                break
            }
        }
        assertTrue("Expected baseline span near 576, got $paddedSpan for len=${paddedWord.length}", paddedSpan in 480..576)
        val pGv = font.createGlyphVector(frc, paddedWord)
        val pCodes = IntArray(pGv.numGlyphs)
        val pPos = FloatArray(pGv.numGlyphs * 2)
        pGv.getGlyphCodes(0, pGv.numGlyphs, pCodes)
        pGv.getGlyphPositions(0, pGv.numGlyphs, pPos)
        val paddedTooWide1 = runAtlas.getOrRenderRun(pGv, pGv.numGlyphs, pCodes, pPos, font, 0xFF83A8, GlowTier.WIDEST, 3f)
        assertTrue("Expected post-render RUN_TOO_LARGE for span=$paddedSpan", paddedTooWide1 === GlyphGlowAtlas.RUN_TOO_LARGE)
        val bytesAfterPadded = runAtlas.bytes
        val missesAfterPadded = runAtlas.misses
        val paddedTooWide2 = runAtlas.getOrRenderRun(pGv, pGv.numGlyphs, pCodes, pPos, font, 0xFF83A8, GlowTier.WIDEST, 3f)
        assertTrue(paddedTooWide2 === GlyphGlowAtlas.RUN_TOO_LARGE)
        assertEquals("Cached RUN_TOO_LARGE sentinel must not inflate bytes", bytesAfterPadded, runAtlas.bytes)
        assertEquals("Cached RUN_TOO_LARGE sentinel must hit without re-rendering", missesAfterPadded, runAtlas.misses)

        runAtlas.clear()
        assertEquals(0, runAtlas.size)
        assertEquals(0L, runAtlas.bytes)
    }

    @Test
    fun concurrentAlternatingSigmaBlurDoesNotTearKernelCache() {
        val w = 48
        val h = 48
        val src = FloatArray(w * h)
        src[(h / 2) * w + (w / 2)] = 1f
        val sigmas = floatArrayOf(5.95f, 0.98f, 11.9f, 1.4f)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads = (0 until 4).map { t ->
            Thread {
                val dst = FloatArray(w * h)
                val scratch = FloatArray(w * h)
                try {
                    for (i in 0 until 400) {
                        val s = sigmas[(i + t) and 3]
                        GaussianBlur.separableBounded(src, dst, scratch, w, h, s, 23, 25, 23, 25, zeroOutside = false)
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(15_000) }
        assertTrue("Concurrent blur errors: $errors", errors.isEmpty())
    }

    @Test
    fun glowMaskThreadWorkspaceUsesOnlyBootstrapClassLoaderAndClears() {
        val font = Font(Font.MONOSPACED, Font.PLAIN, 14)
        val frc = FontRenderContext(AffineTransform(), true, true)
        val gv = font.createGlyphVector(frc, "M")
        assertNotNull(GlowMaskRenderer.render(gv.getGlyphOutline(0), 14f, GlowTier.WIDEST, 0x72E7CC, 1f))

        val field = GlowMaskRenderer::class.java.getDeclaredField("threadWorkspace")
        field.isAccessible = true
        val tl = field.get(GlowMaskRenderer) as ThreadLocal<*>
        val stored = tl.get()
        assertNotNull(stored)
        assertEquals("ThreadLocal container must be JDK-loaded", null, stored!!.javaClass.classLoader)
        for (slot in (stored as Array<*>)) {
            if (slot != null) {
                assertEquals("Workspace slot ${slot.javaClass} must be JDK-loaded", null, slot.javaClass.classLoader)
            }
        }
        GlowMaskRenderer.clearThreadWorkspace()
        assertEquals(null, tl.get())
    }

    @Test
    fun separableBoundedMatchesNaive2DGaussianAndHandlesEdgeDimensionsAndSigmas() {
        fun naive2D(src: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
            val r = GaussianBlur.radius(sigma)
            if (r == 0) return src.copyOf()
            val k = GaussianBlur.kernel(sigma)
            val out = FloatArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    var sum = 0.0
                    for (dy in -r..r) {
                        val sy = y + dy
                        if (sy < 0 || sy >= h) continue
                        val wy = k[r + dy].toDouble()
                        for (dx in -r..r) {
                            val sx = x + dx
                            if (sx < 0 || sx >= w) continue
                            sum += src[sy * w + sx].toDouble() * wy * k[r + dx].toDouble()
                        }
                    }
                    out[y * w + x] = sum.toFloat()
                }
            }
            return out
        }

        val cases = listOf(
            Triple(1, 1, 1.5f),
            Triple(2, 2, 0.8f),
            Triple(3, 7, 2.2f),
            Triple(19, 13, 4.1f),
            Triple(8, 6, 20.0f), // radius > image dimensions
        )
        for ((w, h, sigma) in cases) {
            val src = FloatArray(w * h)
            src[0] = 1f
            src[(h - 1) * w + (w - 1)] = 0.7f
            src[(h / 2) * w + (w / 2)] = 0.5f
            val dst = FloatArray(w * h) { 99f }
            val scratch = FloatArray(w * h) { 99f }
            GaussianBlur.separableBounded(src, dst, scratch, w, h, sigma, 0, w, 0, h, zeroOutside = true)
            val ref = naive2D(src, w, h, sigma)
            for (i in ref.indices) {
                assertEquals("Mismatch at ${w}x$h sigma=$sigma idx=$i", ref[i], dst[i], 1e-5f)
            }
        }

        // Degenerate sigmas: 0, negative, NaN, +Infinity must copy without crashing
        for (bad in floatArrayOf(0f, -2f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val src = floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f)
            val dst = FloatArray(4)
            val scratch = FloatArray(4)
            GaussianBlur.separableBounded(src, dst, scratch, 2, 2, bad, 0, 2, 0, 2, zeroOutside = true)
            for (i in 0 until 4) assertEquals(src[i], dst[i], 0f)
        }
    }

    @Test
    fun longScrollSoakKeepsAtlasAndFontCachesBounded() {
        val maxEntries = 64
        val atlas = GlyphGlowAtlas(maxEntries = maxEntries)
        val frc = FontRenderContext(AffineTransform(), true, true)
        val fonts = (0 until 12).map { i ->
            Font(Font.MONOSPACED, if (i % 2 == 0) Font.PLAIN else Font.ITALIC, 11 + (i % 6))
        }
        val words = listOf("const", "export", "return", "public", "static", "readonly", "function", "true", "null", "false")
        val colors = intArrayOf(0xFF83A8, 0x55A2FF, 0x72E7CC, 0xFEF998, 0xFF876D, 0xFFC782)
        var maxRunBytes = 0L
        for (step in 0 until 1200) {
            val font = fonts[step % fonts.size]
            val word = words[step % words.size]
            val rgb = colors[step % colors.size] + (step / 20)
            val gv = font.createGlyphVector(frc, word)
            val codes = IntArray(gv.numGlyphs)
            val pos = FloatArray(gv.numGlyphs * 2)
            gv.getGlyphCodes(0, gv.numGlyphs, codes)
            gv.getGlyphPositions(0, gv.numGlyphs, pos)
            val run = atlas.getOrRenderRun(gv, gv.numGlyphs, codes, pos, font, rgb, GlowTier.WIDEST, 1f)
            if (run != null && run !== GlyphGlowAtlas.RUN_TOO_LARGE && run.bytes > maxRunBytes) {
                maxRunBytes = run.bytes.toLong()
            }
            assertTrue("size=${atlas.size} exceeded $maxEntries", atlas.size <= maxEntries)
            assertTrue("bytes=${atlas.bytes} went negative", atlas.bytes >= 0L)
        }
        // Bound total bytes by glyph cache cap + runCache cap (512) using observed maxRunBytes (each glyph < longest run).
        val upperBound = (maxEntries + 512L) * maxRunBytes
        assertTrue("bytes=${atlas.bytes} drifted above upper bound $upperBound", atlas.bytes in 1L..upperBound)
        atlas.clear()
        assertEquals(0, atlas.size)
        assertEquals(0L, atlas.bytes)
    }

    @Test
    fun slowCacheDoesNotStarveFastCacheAndZeroMaxEntriesClampsToOne() {
        val atlas = GlyphGlowAtlas(maxEntries = 8)
        val font = Font(Font.MONOSPACED, Font.PLAIN, 14)
        val frc = FontRenderContext(AffineTransform(), true, true)
        val gv = font.createGlyphVector(frc, "ABCDEFGH")
        val rotated = AffineTransform.getRotateInstance(0.2)

        // Fill atlas completely with transformed (slow-cache) glyphs.
        for (i in 0 until 12) {
            atlas.getOrRender(gv.getGlyphCode(i % 8), font, 0x200000 + i, GlowTier.WIDEST, 1f, 100, 100, rotated) {
                gv.getGlyphOutline(i % 8)
            }
        }
        assertEquals(8, atlas.size)

        // Insert 8 untransformed (fast-cache) glyphs; fast cache must reclaim at least cap / 2 = 4 slots.
        for (i in 0 until 8) {
            atlas.getOrRender(gv.getGlyphCode(i), font, 0x300000 + i, GlowTier.WIDEST, 1f, 100, 100, null) {
                gv.getGlyphOutline(i)
            }
        }
        assertEquals(8, atlas.size)

        val missesBefore = atlas.misses
        for (i in 4 until 8) {
            atlas.getOrRender(gv.getGlyphCode(i), font, 0x300000 + i, GlowTier.WIDEST, 1f, 100, 100, null) {
                gv.getGlyphOutline(i)
            }
        }
        assertEquals("Last 4 fast glyphs must remain cached without slowCache starvation", missesBefore, atlas.misses)

        // maxEntries = 0 clamps to cap = 1 consistently for both fast and slow paths.
        val tiny = GlyphGlowAtlas(maxEntries = 0)
        tiny.getOrRender(gv.getGlyphCode(0), font, 0x400001, GlowTier.WIDEST, 1f, 100, 100, null) { gv.getGlyphOutline(0) }
        assertEquals(1, tiny.size)
        val tinyMissFast = tiny.misses
        tiny.getOrRender(gv.getGlyphCode(0), font, 0x400001, GlowTier.WIDEST, 1f, 100, 100, null) { gv.getGlyphOutline(0) }
        assertEquals(tinyMissFast, tiny.misses)

        tiny.getOrRender(gv.getGlyphCode(1), font, 0x400002, GlowTier.WIDEST, 1f, 100, 100, rotated) { gv.getGlyphOutline(1) }
        assertEquals(1, tiny.size)
        val tinyMissSlow = tiny.misses
        tiny.getOrRender(gv.getGlyphCode(1), font, 0x400002, GlowTier.WIDEST, 1f, 100, 100, rotated) { gv.getGlyphOutline(1) }
        assertEquals(tinyMissSlow, tiny.misses)
    }
}
