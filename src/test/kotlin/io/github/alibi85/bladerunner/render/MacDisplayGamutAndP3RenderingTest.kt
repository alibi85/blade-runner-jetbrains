package io.github.alibi85.bladerunner.render

import io.github.alibi85.bladerunner.BladeRunnerPalette
import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import io.github.alibi85.bladerunner.ui.BladeRunnerGlowGraphics2D
import io.github.alibi85.bladerunner.ui.GlowTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.Font
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.awt.image.ColorModel
import kotlin.math.abs

class MacDisplayGamutAndP3RenderingTest {

    private class FakeGraphicsDevice(private val id: String) : GraphicsDevice() {
        private val config = FakeGraphicsConfiguration(this)
        override fun getType(): Int = TYPE_RASTER_SCREEN
        override fun getIDstring(): String = id
        override fun getConfigurations(): Array<GraphicsConfiguration> = arrayOf(config)
        override fun getDefaultConfiguration(): GraphicsConfiguration = config
    }

    private class FakeGraphicsConfiguration(private val dev: GraphicsDevice) : GraphicsConfiguration() {
        override fun getDevice(): GraphicsDevice = dev
        override fun getColorModel(): ColorModel = ColorModel.getRGBdefault()
        override fun getColorModel(transparency: Int): ColorModel = ColorModel.getRGBdefault()
        override fun getDefaultTransform(): AffineTransform = AffineTransform()
        override fun getNormalizingTransform(): AffineTransform = AffineTransform()
        override fun getBounds(): Rectangle = Rectangle(0, 0, 1920, 1080)
    }

    private fun fakeScreenConfig(id: String): GraphicsConfiguration =
        FakeGraphicsDevice(id).defaultConfiguration

    private fun renderSample(
        text: String,
        rgb: Int,
        state: BladeRunnerSettings.State,
        isGlowActive: Boolean,
        isSchemeActive: Boolean,
        target: GlowTarget = GlowTarget.EDITOR,
        componentConfig: GraphicsConfiguration? = null,
        isWideGamut: (GraphicsConfiguration?, GraphicsConfiguration?) -> Boolean,
    ): BufferedImage {
        val img = BufferedImage(260, 72, BufferedImage.TYPE_INT_ARGB)
        val raw = img.createGraphics()
        try {
            raw.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            raw.color = Color(BladeRunnerPalette.BG_HEX)
            raw.fillRect(0, 0, 260, 72)

            val g = BladeRunnerGlowGraphics2D(
                graphics = raw,
                atlas = GlyphGlowAtlas(),
                settings = { state },
                isActive = { isGlowActive },
                target = target,
                isSchemeActive = { isSchemeActive },
                componentConfig = componentConfig,
                isWideGamut = isWideGamut,
            )
            g.font = Font(Font.MONOSPACED, Font.PLAIN, 15)
            g.color = Color(rgb)
            g.drawString(text, 20f, 44f)
        } finally {
            raw.dispose()
        }
        return img
    }

    private fun diffMetrics(a: BufferedImage, b: BufferedImage): Pair<Int, Int> {
        var count = 0
        var maxDiff = 0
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
                        if (m > maxDiff) maxDiff = m
                    }
                }
            }
        }
        return count to maxDiff
    }

    @Test
    fun parsesMacDisplayIdsAndRejectsNonScreenIds() {
        assertEquals(1L, MacDisplayGamutDetector.parseMacDisplayId("Display 1"))
        assertEquals(69733382L, MacDisplayGamutDetector.parseMacDisplayId("Display 69733382"))
        assertEquals(4294967295L, MacDisplayGamutDetector.parseMacDisplayId("Display 4294967295"))

        assertNull(MacDisplayGamutDetector.parseMacDisplayId(null))
        assertNull(MacDisplayGamutDetector.parseMacDisplayId(""))
        assertNull(MacDisplayGamutDetector.parseMacDisplayId("BufferedImage"))
        assertNull(MacDisplayGamutDetector.parseMacDisplayId(":0.0"))
        assertNull(MacDisplayGamutDetector.parseMacDisplayId("\\Display0"))
        assertNull(MacDisplayGamutDetector.parseMacDisplayId("Display "))
        assertNull(MacDisplayGamutDetector.parseMacDisplayId("Display -1"))
        assertNull(MacDisplayGamutDetector.parseMacDisplayId("Display abc"))
    }

    @Test
    fun cacheDistinguishesMonitorsAndFallsBackFromOffscreenBackbufferToComponentScreen() {
        val cache = DisplayGamutCache(
            probe = { mapOf(1L to true, 2L to false) },
            clockNanos = { 100L },
            ttlNanos = 1_000L,
        )
        val p3Screen = fakeScreenConfig("Display 1")
        val srgbScreen = fakeScreenConfig("Display 2")
        val offscreen = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB).createGraphics().run {
            val cfg = deviceConfiguration
            dispose()
            cfg
        }

        // Direct screen graphics
        assertTrue(cache.isWideGamut(p3Screen))
        assertFalse(cache.isWideGamut(srgbScreen))

        // Swing offscreen double-buffer falls back to hosting component's monitor
        assertTrue(cache.isWideGamut(offscreen, p3Screen))
        assertFalse(cache.isWideGamut(offscreen, srgbScreen))
        assertFalse(cache.isWideGamut(offscreen, null))
        assertFalse(cache.isWideGamut(null, null))
    }

    @Test
    fun cacheRespectsTtlInvalidationAndDegradesSafelyOnProbeFailure() {
        var now = 0L
        var calls = 0
        var display2IsP3 = false
        val cache = DisplayGamutCache(
            probe = {
                calls++
                mapOf(1L to true, 2L to display2IsP3)
            },
            clockNanos = { now },
            ttlNanos = 2_000L,
        )

        assertTrue(cache.isWideGamut(1L))
        assertFalse(cache.isWideGamut(2L))
        assertEquals("Both lookups within TTL must hit one probe", 1, calls)

        // Mutate profile while cached -> still old value until TTL expires
        display2IsP3 = true
        now = 1_999L
        assertFalse(cache.isWideGamut(2L))
        assertEquals(1, calls)

        // Advance past TTL -> re-probes and picks up change
        now = 2_000L
        assertTrue(cache.isWideGamut(2L))
        assertEquals(2, calls)

        // Explicit invalidation forces immediate refresh
        display2IsP3 = false
        cache.invalidate()
        assertFalse(cache.isWideGamut(2L))
        assertEquals(3, calls)

        // Failure safety: probe throwing UnsatisfiedLinkError returns false instead of crashing paint
        val broken = DisplayGamutCache(
            probe = { throw UnsatisfiedLinkError("simulated native failure") },
        )
        assertFalse(broken.isWideGamut(1L))
    }

    @Test
    fun p3CompensationIsPerMonitorDecoupledFromGlowAndZeroBleed() {
        if (!DisplayP3ColorMapper.isSupportedPlatform) return

        val cache = DisplayGamutCache(probe = { mapOf(1L to true, 2L to false) })
        val p3Screen = fakeScreenConfig("Display 1")
        val srgbScreen = fakeScreenConfig("Display 2")

        val glowOff = BladeRunnerSettings.State(enabled = false)

        // Baseline: canonical sRGB, glow OFF
        val canonicalBlue = renderSample(
            text = "({[]})",
            rgb = 0x55A2FF,
            state = glowOff,
            isGlowActive = false,
            isSchemeActive = true,
            componentConfig = srgbScreen,
            isWideGamut = { _, _ -> false },
        )

        // 1. P3 monitor + glow OFF + scheme matched -> STILL P3-compensated (decoupled from glow!)
        val p3NoGlow = renderSample(
            text = "({[]})",
            rgb = 0x55A2FF,
            state = glowOff,
            isGlowActive = false,
            isSchemeActive = true,
            componentConfig = p3Screen,
            isWideGamut = cache::isWideGamut,
        )
        val (p3DiffPx, p3MaxDiff) = diffMetrics(canonicalBlue, p3NoGlow)
        assertTrue(
            "Expected P3 compensation on Display 1 even when glow is OFF (diffPx=$p3DiffPx maxDiff=$p3MaxDiff)",
            p3DiffPx > 20 && p3MaxDiff >= 15,
        )

        // 2. Dragged to external sRGB monitor -> exact canonical sRGB (0 pixel diff!)
        val srgbNoGlow = renderSample(
            text = "({[]})",
            rgb = 0x55A2FF,
            state = glowOff,
            isGlowActive = false,
            isSchemeActive = true,
            componentConfig = srgbScreen,
            isWideGamut = cache::isWideGamut,
        )
        assertEquals("External sRGB monitor must have 0 P3 diff", 0, diffMetrics(canonicalBlue, srgbNoGlow).first)

        // 3. Non-Blade-Runner scheme on P3 monitor -> exact 0 pixel diff (zero theme bleed!)
        val otherThemeOnP3 = renderSample(
            text = "({[]})",
            rgb = 0x55A2FF,
            state = glowOff,
            isGlowActive = false,
            isSchemeActive = false,
            componentConfig = p3Screen,
            isWideGamut = cache::isWideGamut,
        )
        assertEquals("Non-Blade-Runner scheme must never be P3-shifted", 0, diffMetrics(canonicalBlue, otherThemeOnP3).first)

        // 4. UI target on P3 monitor -> exact 0 pixel diff (UI chrome never P3-shifted!)
        val uiTargetOnP3 = renderSample(
            text = "({[]})",
            rgb = 0x55A2FF,
            state = glowOff,
            isGlowActive = false,
            isSchemeActive = true,
            target = GlowTarget.UI,
            componentConfig = p3Screen,
            isWideGamut = cache::isWideGamut,
        )
        assertEquals("UI chrome target must never be P3-shifted", 0, diffMetrics(canonicalBlue, uiTargetOnP3).first)

        // 5. Neutral foreground on P3 monitor -> exact 0 pixel diff
        val neutralCanonical = renderSample(
            text = "variable",
            rgb = 0xE8EEF5,
            state = glowOff,
            isGlowActive = false,
            isSchemeActive = true,
            componentConfig = srgbScreen,
            isWideGamut = { _, _ -> false },
        )
        val neutralOnP3 = renderSample(
            text = "variable",
            rgb = 0xE8EEF5,
            state = glowOff,
            isGlowActive = false,
            isSchemeActive = true,
            componentConfig = p3Screen,
            isWideGamut = cache::isWideGamut,
        )
        assertEquals("Neutral text #E8EEF5 must stay byte-identical on P3", 0, diffMetrics(neutralCanonical, neutralOnP3).first)

        // 6. Glow ON: P3 monitor halo+glyph differs from sRGB monitor halo+glyph
        val glowOnP3On = BladeRunnerSettings.State(enabled = true)
        val p3WithGlow = renderSample(
            text = "({[]})",
            rgb = 0x55A2FF,
            state = glowOnP3On,
            isGlowActive = true,
            isSchemeActive = true,
            componentConfig = p3Screen,
            isWideGamut = cache::isWideGamut,
        )
        val srgbWithGlow = renderSample(
            text = "({[]})",
            rgb = 0x55A2FF,
            state = glowOnP3On,
            isGlowActive = true,
            isSchemeActive = true,
            componentConfig = srgbScreen,
            isWideGamut = cache::isWideGamut,
        )
        val (glowDiffPx, glowMaxDiff) = diffMetrics(p3WithGlow, srgbWithGlow)
        assertTrue(
            "P3 screen with glow should differ from sRGB screen with glow (diffPx=$glowDiffPx maxDiff=$glowMaxDiff)",
            glowDiffPx > 40 && glowMaxDiff >= 15,
        )
    }

    @Test
    fun colorMapperPreservesAlphaAndLeavesNeutralsUntouched() {
        val neutral = Color(0xE8EEF5)
        val comment = Color(0x606870)
        val unknown = Color(0x123456)
        assertEquals(neutral, DisplayP3ColorMapper.compensate(neutral))
        assertEquals(comment, DisplayP3ColorMapper.compensate(comment))
        assertEquals(unknown, DisplayP3ColorMapper.compensate(unknown))

        if (DisplayP3ColorMapper.isSupportedPlatform) {
            val blue = Color(0x55A2FF)
            val mapped = DisplayP3ColorMapper.compensate(blue)
            assertNotEquals("Expected macOS P3 compensation for #55A2FF", blue, mapped)
            assertEquals(255, mapped.alpha)
            assertTrue("Compensated blue should reduce red channel", mapped.red < blue.red)

            val translucent = Color(0x55, 0xA2, 0xFF, 128)
            val mappedTranslucent = DisplayP3ColorMapper.compensate(translucent)
            assertEquals(128, mappedTranslucent.alpha)
            assertEquals(mapped.red, mappedTranslucent.red)
            assertEquals(mapped.green, mappedTranslucent.green)
            assertEquals(mapped.blue, mappedTranslucent.blue)
        }
    }

    @Test
    fun outOfGamutP3ColorsUseHuePreservingScaling() {
        // Out-of-gamut pink #FF83A8 (unclamped linear sRGB R > 1.0): scales G/B down instead of
        // per-channel clamping (#FF7AA8), keeping Display P3 saturation intact (#FF719C).
        val pink = DisplayP3ColorMapper.mapDisplayP3ToSrgbHuePreserving(0xFF83A8)
        assertEquals(255, pink.red)
        assertTrue("Expected hue-preserving green < naive clamped 122, got ${pink.green}", pink.green < 118)
        assertTrue("Expected hue-preserving blue < naive clamped 168, got ${pink.blue}", pink.blue < 162)

        // Out-of-gamut gold #FFD088 scales G/B slightly below clamped #FFCE7C
        val gold = DisplayP3ColorMapper.mapDisplayP3ToSrgbHuePreserving(0xFFD088)
        assertEquals(255, gold.red)
        assertTrue("Expected hue-preserving gold green < 206, got ${gold.green}", gold.green < 204)

        // In-gamut teal #72E7CC needs no scaling
        val teal = DisplayP3ColorMapper.mapDisplayP3ToSrgbHuePreserving(0x72E7CC)
        assertEquals(Color(45, 234, 203), teal)

        // Pure shadow color and crisp link/ANSI accents are also compensated on macOS
        if (DisplayP3ColorMapper.isSupportedPlatform) {
            for (rgb in intArrayOf(0x65FFBC, 0xFF6090, 0x3878D0, 0x62C8FF, 0x84F9FC)) {
                val c = Color(rgb)
                assertNotEquals("Expected P3 compensation for 0x${rgb.toString(16)}", c, DisplayP3ColorMapper.compensate(c))
                assertNotEquals(rgb, DisplayP3ColorMapper.compensateRgb(rgb))
            }
        }
    }

    @Test
    fun liveMacOsAppKitDisplayGamutProbeMatchesAwtScreenDevices() {
        if (!DisplayP3ColorMapper.isSupportedPlatform) return

        // Even under headless Gradle tests, Foundation queries live AppKit [NSScreen screens]
        val displays = MacDisplayGamutDetector.queryMacDisplays()
        assertTrue("Expected at least one live NSScreen from AppKit, got $displays", displays.isNotEmpty())
        for ((displayId, isP3) in displays) {
            val syntheticScreen = fakeScreenConfig("Display $displayId")
            MacDisplayGamutDetector.invalidateCache()
            assertEquals(
                "MacDisplayGamutDetector.isWideGamut must match AppKit probe for Display $displayId",
                isP3,
                MacDisplayGamutDetector.isWideGamut(syntheticScreen),
            )
        }

        if (!GraphicsEnvironment.isHeadless()) {
            val devices = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
            assertTrue("Expected at least one AWT screen device", devices.isNotEmpty())
            for (device in devices) {
                val id = MacDisplayGamutDetector.parseMacDisplayId(device.getIDstring())
                assertTrue("Expected macOS AWT screen ID 'Display <n>', got '${device.getIDstring()}'", id != null)
                assertTrue(
                    "Expected AWT displayId=$id to be present in AppKit NSScreen map $displays",
                    displays.containsKey(id!!),
                )
                MacDisplayGamutDetector.invalidateCache()
                assertEquals(
                    displays[id] == true,
                    MacDisplayGamutDetector.isWideGamut(device.defaultConfiguration),
                )
            }
        }
    }
}
