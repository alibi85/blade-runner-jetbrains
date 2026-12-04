package io.github.alibi85.bladerunner.render

import com.intellij.ui.scale.JBUIScale
import java.awt.Graphics2D
import kotlin.math.hypot

/** Extracts the effective device pixel scale from a [Graphics2D] (works on Retina screens and offscreen buffers). */
object DeviceScale {
    fun of(graphics: Graphics2D): Float {
        val sys = try {
            JBUIScale.sysScale(graphics)
        } catch (_: Throwable) {
            1f
        }
        val tx = graphics.transform
        val txScale = hypot(tx.scaleX, tx.shearY).toFloat()
        val effective = when {
            sys.isFinite() && sys > 1.01f -> sys
            txScale.isFinite() && txScale > 0.01f -> txScale
            sys.isFinite() && sys > 0.01f -> sys
            else -> 1f
        }
        return effective.coerceIn(0.5f, 4f)
    }
}
