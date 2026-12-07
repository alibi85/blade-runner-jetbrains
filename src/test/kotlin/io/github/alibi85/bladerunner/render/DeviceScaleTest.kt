package io.github.alibi85.bladerunner.render

import com.intellij.ui.scale.JBUIScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.awt.GraphicsEnvironment
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import kotlin.math.PI

class DeviceScaleTest {

    private fun withGraphics(tx: AffineTransform, block: (java.awt.Graphics2D) -> Unit) {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.transform = tx
            block(g)
        } finally {
            g.dispose()
        }
    }

    @Test
    fun extractsExactIntegerAndFractionalHiDpiScales() {
        for (expected in floatArrayOf(0.5f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.25f, 3.0f, 4.0f)) {
            val tx = AffineTransform.getScaleInstance(expected.toDouble(), expected.toDouble())
            withGraphics(tx) { g ->
                assertEquals("scale $expected", expected, DeviceScale.of(g), 1e-3f)
                assertEquals("cached $expected", expected, DeviceScale.of(g, tx), 1e-3f)
            }
        }
    }

    @Test
    fun handlesRotatedShearedFlippedDegenerateAndClampedTransforms() {
        val rotated = AffineTransform.getScaleInstance(1.5, 1.5).apply { rotate(PI / 4.0) }
        withGraphics(rotated) { g ->
            assertEquals(1.5f, DeviceScale.of(g, rotated), 1e-2f)
        }

        val flipped = AffineTransform.getScaleInstance(-2.0, 2.0)
        withGraphics(flipped) { g ->
            assertEquals(2.0f, DeviceScale.of(g, flipped), 1e-3f)
        }

        val tiny = AffineTransform.getScaleInstance(0.1, 0.1)
        withGraphics(tiny) { g ->
            assertEquals(0.5f, DeviceScale.of(g, tiny), 1e-3f)
        }

        val huge = AffineTransform.getScaleInstance(8.0, 8.0)
        withGraphics(huge) { g ->
            assertEquals(4.0f, DeviceScale.of(g, huge), 1e-3f)
        }

        val singular = AffineTransform.getScaleInstance(0.0, 0.0)
        withGraphics(singular) { g ->
            assertEquals(1.0f, DeviceScale.of(g, singular), 1e-3f)
        }
    }

    @Test
    fun readsSystemScaleFromCompatibleVolatileImageWhenNotHeadless() {
        assumeFalse("Requires non-headless screen graphics config", GraphicsEnvironment.isHeadless())
        val gc = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
        val vi = gc.createCompatibleVolatileImage(16, 16)
        val g = vi.createGraphics()
        try {
            val scale = DeviceScale.of(g)
            val sys = JBUIScale.sysScale(g)
            val gcScale = gc.defaultTransform.scaleX.toFloat()
            assertTrue("Expected finite scale in [0.5, 4.0], got $scale", scale.isFinite() && scale in 0.5f..4.0f)
            if (sys.isFinite() && sys > 1.01f) {
                assertEquals("DeviceScale.of should take JBUIScale.sysScale branch", sys.coerceIn(0.5f, 4f), scale, 1e-3f)
            }
            val propScale = System.getProperty("sun.java2d.uiScale")?.toFloatOrNull()
            if (propScale != null && propScale.isFinite() && propScale > 1.01f && gcScale > 1.01f) {
                assertEquals("Expected scale matching uiScale=$propScale (gcScale=$gcScale, sys=$sys)", propScale.coerceIn(0.5f, 4f), scale, 0.05f)
            }
        } finally {
            g.dispose()
            vi.flush()
        }
    }
}
