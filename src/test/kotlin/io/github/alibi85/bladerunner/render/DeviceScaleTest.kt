package io.github.alibi85.bladerunner.render

import org.junit.Assert.assertEquals
import org.junit.Test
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
}
