package io.github.alibi85.bladerunner.ui

import io.github.alibi85.bladerunner.BladeRunnerPalette
import io.github.alibi85.bladerunner.render.GlyphGlowAtlas
import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

class BladeRunnerGlowGraphics2DTest {

    private fun renderSample(
        text: String,
        rgb: Int,
        scale: Double,
        glowEnabled: Boolean,
        target: GlowTarget = GlowTarget.EDITOR,
    ): BufferedImage {
        val w = (220 * scale).toInt()
        val h = (72 * scale).toInt()
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val raw = img.createGraphics()
        try {
            raw.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            raw.scale(scale, scale)
            raw.color = Color(BladeRunnerPalette.BG_HEX)
            raw.fillRect(0, 0, 220, 72)

            val state = BladeRunnerSettings.State(enabled = glowEnabled)
            val g = BladeRunnerGlowGraphics2D(
                graphics = raw,
                atlas = GlyphGlowAtlas(),
                settings = { state },
                isActive = { glowEnabled },
                target = target,
                isWideGamut = { _, _ -> false },
            )
            g.font = Font(Font.MONOSPACED, Font.PLAIN, 14)
            g.color = Color(rgb)
            g.drawString(text, 24f, 42f)
        } finally {
            raw.dispose()
        }
        return img
    }

    private fun countDiffPixels(a: BufferedImage, b: BufferedImage): Pair<Int, Int> {
        var count = 0
        var maxChannelDiff = 0
        for (y in 0 until a.height) {
            for (x in 0 until a.width) {
                val pa = a.getRGB(x, y)
                val pb = b.getRGB(x, y)
                if (pa != pb) {
                    val dr = abs(((pa ushr 16) and 0xFF) - ((pb ushr 16) and 0xFF))
                    val dg = abs(((pa ushr 8) and 0xFF) - ((pb ushr 8) and 0xFF))
                    val db = abs((pa and 0xFF) - (pb and 0xFF))
                    val m = maxOf(dr, dg, db)
                    if (m > 0) {
                        count++
                        if (m > maxChannelDiff) maxChannelDiff = m
                    }
                }
            }
        }
        return count to maxChannelDiff
    }

    @Test
    fun selectiveGlowPaintsHaloForAccentsAndZeroDiffForCrispTokens() {
        for (scale in listOf(1.0, 2.0)) {
            // Glowing tokens: Widest teal, Strong pink/yellow, Balanced gold, Shimmer blue
            for ((name, rgb) in listOf(
                "teal" to 0x72E7CC,
                "pink" to 0xFF83A8,
                "gold" to 0xFFD088,
                "yellow" to 0xFEF998,
                "blue" to 0x55A2FF,
            )) {
                val plain = renderSample("evaluate()", rgb, scale, glowEnabled = false)
                val glow = renderSample("evaluate()", rgb, scale, glowEnabled = true)
                val (diffPx, maxDiff) = countDiffPixels(plain, glow)
                assertTrue("Expected halo for $name @ ${scale}x, got diffPx=$diffPx maxDiff=$maxDiff", diffPx > 80 && maxDiff >= 12)
            }

            // Crisp tokens: foreground, string, property, comment — must be pixel-identical (0 diff!)
            for ((name, rgb) in listOf(
                "foreground" to 0xE8EEF5,
                "string" to 0xFCEEA8,
                "property" to 0xAEE6FC,
                "comment" to 0x606870,
            )) {
                val plain = renderSample("subject.model", rgb, scale, glowEnabled = false)
                val glow = renderSample("subject.model", rgb, scale, glowEnabled = true)
                val (diffPx, maxDiff) = countDiffPixels(plain, glow)
                assertEquals("Expected zero halo diff for crisp $name @ ${scale}x", 0, diffPx)
                assertEquals("Expected zero channel diff for crisp $name @ ${scale}x", 0, maxDiff)
            }
        }
    }

    @Test
    fun uiTargetIsOffByDefaultAndRetargetingDoesNotDoubleWrap() {
        val plain = renderSample("Explorer", 0x72E7CC, 2.0, glowEnabled = false, target = GlowTarget.UI)
        val uiWithDefault = renderSample("Explorer", 0x72E7CC, 2.0, glowEnabled = true, target = GlowTarget.UI)
        assertEquals(0, countDiffPixels(plain, uiWithDefault).first)

        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        val raw = img.createGraphics()
        try {
            val atlas = GlyphGlowAtlas()
            val state = BladeRunnerSettings.State()
            val outer = BladeRunnerGlowGraphics2D.wrapOrRetarget(raw, atlas, { state }, { true }, GlowTarget.UI)
            val inner = BladeRunnerGlowGraphics2D.wrapOrRetarget(outer, atlas, { state }, { true }, GlowTarget.EDITOR)
            val innerSame = BladeRunnerGlowGraphics2D.wrapOrRetarget(inner, atlas, { state }, { true }, GlowTarget.EDITOR)

            assertSame(inner, innerSame)
            val found = BladeRunnerGlowGraphics2D.find(inner)
            assertEquals(GlowTarget.EDITOR, found?.target)
            assertSame("Retargeting must wrap the raw delegate directly, never double-wrap", raw, found?.delegate)
        } finally {
            raw.dispose()
        }
    }

    @Test
    fun optionalVisualPreviewExport() {
        val outPath = System.getProperty("bladerunner.renderPreviewPath") ?: return
        val scale = 2.0
        val w = 780
        val h = 340
        val img = BufferedImage((w * scale).toInt(), (h * scale).toInt(), BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.scale(scale, scale)

            // Outer frame & Islands panel chrome
            g.color = Color(0x0C1018)
            g.fillRect(0, 0, w, h)
            g.color = Color(BladeRunnerPalette.BG_HEX)
            g.fillRoundRect(10, 10, w - 20, h - 20, 12, 12)
            g.color = Color(0x242C38)
            g.drawRoundRect(10, 10, w - 20, h - 20, 12, 12)

            // Active line highlight on line 5
            g.color = Color(BladeRunnerPalette.BG_HIGHLIGHT_HEX)
            g.fillRect(11, 148, w - 22, 26)

            val atlas = GlyphGlowAtlas()
            val state = BladeRunnerSettings.State(enabled = true)
            val glow = BladeRunnerGlowGraphics2D(g, atlas, { state }, { true }, GlowTarget.EDITOR)

            val regular = Font("Menlo", Font.PLAIN, 14)
            val italic = Font("Menlo", Font.ITALIC, 14)

            val codeLines = listOf(
                listOf("// Blade Runner for JetBrains — native 5-tier selective optical glow" to (0x606870 to true)),
                listOf("package " to (0xFF83A8 to false), "voightkampff" to (0xFFD088 to false)),
                listOf(),
                listOf(
                    "data class " to (0xFF83A8 to false),
                    "Replicant" to (0xFFD088 to false),
                    "(" to (0x55A2FF to false),
                    "val " to (0xFF83A8 to false),
                    "model" to (0xAEE6FC to false),
                    ": " to (0x8090A0 to false),
                    "String" to (0xFF876D to false),
                    ", " to (0x8090A0 to false),
                    "val " to (0xFF83A8 to false),
                    "lifespan" to (0xAEE6FC to false),
                    ": " to (0x8090A0 to false),
                    "Int" to (0xFF876D to false),
                    " = " to (0x55A2FF to false),
                    "4" to (0xFF5266 to false),
                    ")" to (0x55A2FF to false),
                ),
                listOf(
                    "fun " to (0xFF83A8 to false),
                    "evaluateSubject" to (0x72E7CC to false),
                    "(" to (0x55A2FF to false),
                    "subject" to (0xE8EEF5 to false),
                    ": " to (0x8090A0 to false),
                    "Replicant" to (0xFFD088 to false),
                    ")" to (0x55A2FF to false),
                    ": " to (0x8090A0 to false),
                    "Boolean" to (0xFF876D to false),
                    " {" to (0x55A2FF to false),
                ),
                listOf(
                    "    @Suppress" to (0xFEF998 to true),
                    "(" to (0x55A2FF to false),
                    "\"Nexus-6 baseline\"" to (0xFCEEA8 to false),
                    ")" to (0x55A2FF to false),
                ),
                listOf(
                    "    val " to (0xFF83A8 to false),
                    "empathy" to (0xE8EEF5 to false),
                    " = " to (0x55A2FF to false),
                    "measureResponse" to (0x72E7CC to false),
                    "(" to (0x55A2FF to false),
                    "subject" to (0xE8EEF5 to false),
                    "." to (0x8090A0 to false),
                    "model" to (0xAEE6FC to false),
                    ", " to (0x8090A0 to false),
                    "0.85" to (0xFF5266 to false),
                    ")" to (0x55A2FF to false),
                ),
                listOf(
                    "    return " to (0xFF83A8 to false),
                    "empathy" to (0xE8EEF5 to false),
                    " >= " to (0x55A2FF to false),
                    "1.0" to (0xFF5266 to false),
                    " && " to (0x55A2FF to false),
                    "subject" to (0xE8EEF5 to false),
                    "." to (0x8090A0 to false),
                    "lifespan" to (0xAEE6FC to false),
                    " > " to (0x55A2FF to false),
                    "0" to (0xFF5266 to false),
                    " && " to (0x55A2FF to false),
                    "true" to (0xFEF998 to false),
                ),
                listOf("}" to (0x55A2FF to false)),
            )

            for ((idx, spans) in codeLines.withIndex()) {
                val y = 48 + idx * 26
                glow.font = regular
                glow.color = Color(if (idx == 4) 0xF0B040 else 0x404850)
                val ln = (idx + 1).toString()
                glow.drawString(ln, 44 - g.getFontMetrics(regular).stringWidth(ln), y)

                var x = 62
                for ((text, style) in spans) {
                    val (rgb, isItalic) = style
                    val f = if (isItalic) italic else regular
                    glow.font = f
                    glow.color = Color(rgb)
                    glow.drawString(text, x, y)
                    x += g.getFontMetrics(f).stringWidth(text)
                }
            }
        } finally {
            g.dispose()
        }
        val out = File(outPath)
        out.parentFile?.mkdirs()
        ImageIO.write(img, "PNG", out)
    }

    @Test
    fun uprightYellowBuiltinsGlowStrongerThanItalicAnnotations() {
        fun renderHaloEnergy(style: Int): Long {
            val image = BufferedImage(180, 64, BufferedImage.TYPE_INT_ARGB)
            val base = image.createGraphics()
            base.color = Color(0x141A28)
            base.fillRect(0, 0, image.width, image.height)
            val atlas = GlyphGlowAtlas()
            val state = BladeRunnerSettings.State(enabled = true)
            val glow = BladeRunnerGlowGraphics2D(
                graphics = base,
                atlas = atlas,
                settings = { state },
                isActive = { true },
                target = GlowTarget.EDITOR,
                isWideGamut = { _, _ -> false },
            )
            glow.font = Font(Font.MONOSPACED, style, 16)
            glow.color = Color(0xFEF998)
            glow.drawString("make", 24, 42)
            base.dispose()

            var energy = 0L
            for (y in 0 until image.height) {
                for (x in 0 until image.width) {
                    val rgb = image.getRGB(x, y)
                    val r = (rgb ushr 16) and 0xFF
                    val g = (rgb ushr 8) and 0xFF
                    val b = rgb and 0xFF
                    // Count halo pixels strictly outside the bright glyph core
                    if (maxOf(r, g, b) < 120) {
                        energy += maxOf(r - 0x14, 0) + maxOf(g - 0x1A, 0)
                    }
                }
            }
            return energy
        }

        val upright = renderHaloEnergy(Font.PLAIN)
        val italic = renderHaloEnergy(Font.ITALIC)
        assertTrue(
            "Expected upright #FEF998 (STRONG) halo energy ($upright) > italic #FEF998 (SUBTLE) ($italic)",
            upright > (italic * 1.25).toLong(),
        )
    }

    @Test
    fun fractionalHiDpiScalesAndSubpixelTranslationsProduceHaloAndRunParity() {
        val font = Font(Font.MONOSPACED, Font.PLAIN, 14)
        for (scale in doubleArrayOf(1.0, 1.25, 1.5, 1.75, 2.0, 2.25, 3.0)) {
            val w = (220 * scale).toInt() + 4
            val h = (72 * scale).toInt() + 4
            fun draw(glow: Boolean, useRun: Boolean): BufferedImage {
                val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
                val raw = img.createGraphics()
                try {
                    raw.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                    raw.translate(0.37, 0.63)
                    raw.scale(scale, scale)
                    raw.color = Color(BladeRunnerPalette.BG_HEX)
                    raw.fillRect(-2, -2, 224, 76)
                    val state = BladeRunnerSettings.State(enabled = glow)
                    val g = BladeRunnerGlowGraphics2D(
                        graphics = raw,
                        atlas = GlyphGlowAtlas(),
                        settings = { state },
                        isActive = { glow },
                        target = GlowTarget.EDITOR,
                        isWideGamut = { _, _ -> false },
                    )
                    g.font = font
                    g.color = Color(0x72E7CC)
                    if (useRun) {
                        g.drawString("evaluate", 24.2f, 42.4f)
                    } else {
                        val gv = font.createGlyphVector(raw.fontRenderContext, "evaluate")
                        for (i in 0 until gv.numGlyphs) {
                            val ch = font.createGlyphVector(raw.fontRenderContext, "evaluate".substring(i, i + 1))
                            val pos = gv.getGlyphPosition(i)
                            g.drawGlyphVector(ch, 24.2f + pos.x.toFloat(), 42.4f + pos.y.toFloat())
                        }
                    }
                } finally {
                    raw.dispose()
                }
                return img
            }
            val plain = draw(glow = false, useRun = true)
            val glowRun = draw(glow = true, useRun = true)
            val glowPerGlyph = draw(glow = true, useRun = false)
            val (diffPx, maxDiff) = countDiffPixels(plain, glowRun)
            val (glyphDiffPx, glyphMaxDiff) = countDiffPixels(plain, glowPerGlyph)
            assertTrue("Expected halo pixels at scale=$scale, got diffPx=$diffPx", diffPx > 200)
            assertTrue("Expected visible halo intensity at scale=$scale, got maxDiff=$maxDiff", maxDiff >= 12)
            assertTrue("Expected per-glyph halo pixels at scale=$scale, got $glyphDiffPx", glyphDiffPx > 200)
            assertTrue("Expected per-glyph halo intensity at scale=$scale, got $glyphMaxDiff", glyphMaxDiff >= 12)
            var sumAbs = 0L
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val a = glowRun.getRGB(x, y)
                    val b = glowPerGlyph.getRGB(x, y)
                    sumAbs += kotlin.math.abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF))
                    sumAbs += kotlin.math.abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF))
                    sumAbs += kotlin.math.abs((a and 0xFF) - (b and 0xFF))
                }
            }
            val meanDiff = sumAbs.toDouble() / (w.toDouble() * h.toDouble() * 3.0)
            assertTrue(
                "Run vs per-glyph glow diverged at scale=$scale: meanDiff=$meanDiff",
                meanDiff < 4.0,
            )
        }
    }

    @Test
    fun clearTypeLcdAntialiasingProducesHaloWithoutErrors() {
        for (hint in listOf(
            RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB,
            RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_VRGB,
        )) {
            fun renderWithHint(glow: Boolean): BufferedImage {
                val img = BufferedImage(260, 80, BufferedImage.TYPE_INT_RGB)
                val raw = img.createGraphics()
                try {
                    raw.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, hint)
                    raw.color = Color(BladeRunnerPalette.BG_HEX)
                    raw.fillRect(0, 0, 260, 80)
                    val state = BladeRunnerSettings.State(enabled = glow)
                    val g = BladeRunnerGlowGraphics2D(
                        graphics = raw,
                        atlas = GlyphGlowAtlas(),
                        settings = { state },
                        isActive = { glow },
                        target = GlowTarget.EDITOR,
                        isWideGamut = { _, _ -> false },
                    )
                    g.font = Font(Font.MONOSPACED, Font.PLAIN, 14)
                    g.color = Color(0xFF83A8)
                    g.drawString("return", 24, 44)
                } finally {
                    raw.dispose()
                }
                return img
            }
            val (diffPx, _) = countDiffPixels(renderWithHint(false), renderWithHint(true))
            assertTrue("Expected glow under LCD hint $hint, got diffPx=$diffPx", diffPx > 100)
        }
    }

    @Test
    fun allTextEntryPointsRestoreGraphicsStateAndHandleClipsAndAlpha() {
        val img = BufferedImage(320, 120, BufferedImage.TYPE_INT_ARGB)
        val raw = img.createGraphics()
        try {
            val savedTx = java.awt.geom.AffineTransform.getTranslateInstance(4.0, 6.0).apply { scale(2.0, 2.0) }
            val savedComp = java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, 0.45f)
            val savedClip = java.awt.geom.Area(java.awt.geom.Ellipse2D.Double(0.0, 0.0, 150.0, 55.0))
            raw.transform = savedTx
            raw.composite = savedComp
            raw.clip = savedClip

            val state = BladeRunnerSettings.State(enabled = true)
            val g = BladeRunnerGlowGraphics2D(
                graphics = raw,
                atlas = GlyphGlowAtlas(),
                settings = { state },
                isActive = { true },
                target = GlowTarget.EDITOR,
                isWideGamut = { _, _ -> false },
            )
            g.font = Font(Font.MONOSPACED, Font.PLAIN, 14)
            val accent = Color(0x55A2FF)
            g.color = accent

            val calls: List<() -> Unit> = listOf(
                { g.drawString("const", 10, 28) },
                { g.drawString("export", 10f, 38f) },
                { g.drawString(java.text.AttributedString("public").iterator, 10, 48) },
                { g.drawString(java.text.AttributedString("final").iterator, 50f, 28f) },
                { g.drawChars("static".toCharArray(), 0, 6, 50, 38) },
                { g.drawBytes("let".toByteArray(), 0, 3, 50, 48) },
                {
                    val gv = g.font.createGlyphVector(g.fontRenderContext, "true")
                    g.drawGlyphVector(gv, 85f, 30f)
                },
            )
            for (call in calls) {
                call()
                assertEquals("transform mutated", savedTx, raw.transform)
                assertEquals("composite mutated", savedComp, raw.composite)
                assertEquals("color mutated", accent, raw.color)
            }
        } finally {
            raw.dispose()
        }
    }

    @Test
    fun trickyGlyphsLigaturesRotatedRtlEmojiNegativeAndNarrowClipDoNotCrash() {
        val img = BufferedImage(320, 120, BufferedImage.TYPE_INT_ARGB)
        val raw = img.createGraphics()
        try {
            val state = BladeRunnerSettings.State(enabled = true)
            val atlas = GlyphGlowAtlas()
            val g = BladeRunnerGlowGraphics2D(
                graphics = raw,
                atlas = atlas,
                settings = { state },
                isActive = { true },
                target = GlowTarget.EDITOR,
                isWideGamut = { _, _ -> false },
            )
            g.color = Color(0xFEF998)
            g.font = Font(Font.MONOSPACED, Font.PLAIN, 14)

            // Narrow 2px caret-blink horizontal damage clip over long operator
            raw.setClip(40, 0, 2, 120)
            g.drawString(">>>= <==> !==", 12f, 40f)
            raw.setClip(0, 0, 320, 120)

            // Negative / offscreen coordinates, RTL, CJK, emoji surrogate pair, combining diacritic
            g.drawString("offscreen", -120f, -40f)
            g.drawString("مرحبا שלום 日本語 😀 é", 10f, 60f)

            // Rotated & sheared non-1:1 transform path
            val prevTx = raw.transform
            raw.rotate(0.35, 100.0, 60.0)
            raw.shear(0.25, 0.0)
            g.drawString("rotated", 80f, 60f)
            raw.transform = prevTx

            // Oversized glyph (> MAX_MASK_DIMENSION = 512) safely skipped without OOM
            g.font = Font(Font.MONOSPACED, Font.PLAIN, 600)
            g.drawString("M", 10f, 100f)
        } finally {
            raw.dispose()
        }

        // Verify glyphScratch ThreadLocal holds ONLY JDK/bootstrap classloader values and clears cleanly
        val field = BladeRunnerGlowGraphics2D::class.java.getDeclaredField("glyphScratch").apply { isAccessible = true }
        val tl = field.get(null) as ThreadLocal<*>
        val stored = tl.get() as Array<*>?
        assertTrue("glyphScratch should be populated after painting", stored != null)
        assertEquals(null, stored!!.javaClass.classLoader)
        for (slot in stored) {
            if (slot != null) {
                assertEquals("Slot ${slot.javaClass} must be JDK-loaded", null, slot.javaClass.classLoader)
            }
        }
        BladeRunnerGlowGraphics2D.clearThreadScratch()
        assertEquals(null, tl.get())
    }
}
