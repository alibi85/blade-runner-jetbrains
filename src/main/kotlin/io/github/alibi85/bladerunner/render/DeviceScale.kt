package io.github.alibi85.bladerunner.render

import com.intellij.ui.scale.JBUIScale
import java.awt.Graphics2D
import java.awt.geom.AffineTransform
import kotlin.math.abs
import kotlin.math.hypot

/** Extracts the effective device pixel scale from a [Graphics2D] (works on Retina screens and offscreen buffers). */
object DeviceScale {
    fun of(graphics: Graphics2D): Float = of(graphics, null)

    internal fun of(graphics: Graphics2D, cachedTransform: AffineTransform?): Float {
        val sys = try {
            JBUIScale.sysScale(graphics)
        } catch (_: Throwable) {
            1f
        }
        if (sys.isFinite() && sys > 1.01f) {
            return sys.coerceIn(0.5f, 4f)
        }
        val tx = cachedTransform ?: graphics.transform
        val shearY = tx.shearY
        val txScale = if (shearY == 0.0) abs(tx.scaleX).toFloat() else hypot(tx.scaleX, shearY).toFloat()
        val effective = when {
            txScale.isFinite() && txScale > 0.01f -> txScale
            sys.isFinite() && sys > 0.01f -> sys
            else -> 1f
        }
        return effective.coerceIn(0.5f, 4f)
    }
}
