package io.github.alibi85.bladerunner.render

import kotlin.math.ceil
import kotlin.math.exp

/**
 * Separable 1D Gaussian blur over a single-channel `FloatArray` with zero-padded constant borders
 * (matching `scipy.ndimage.gaussian_filter(..., mode="constant", cval=0.0)`).
 */
object GaussianBlur {

    fun radius(sigma: Float): Int {
        if (!sigma.isFinite() || sigma <= 0f) return 0
        return ceil(sigma * 3.0).toInt().coerceAtLeast(1)
    }

    fun kernel(sigma: Float): FloatArray {
        val r = radius(sigma)
        if (r == 0) return floatArrayOf(1f)
        val out = FloatArray(2 * r + 1)
        val invTwoSigmaSq = 1.0 / (2.0 * sigma.toDouble() * sigma.toDouble())
        var sum = 0.0
        for (i in -r..r) {
            val w = exp(-(i * i) * invTwoSigmaSq)
            out[i + r] = w.toFloat()
            sum += w
        }
        val invSum = (1.0 / sum).toFloat()
        for (i in out.indices) {
            out[i] *= invSum
        }
        return out
    }

    /**
     * Blurs [src] (`width * height`) into [dst] using [scratch] as an intermediate buffer.
     * [src] is left unmodified so multiple passes (e.g. outer cloud + inner moat) can reuse it.
     */
    fun separable(
        src: FloatArray,
        dst: FloatArray,
        scratch: FloatArray,
        width: Int,
        height: Int,
        sigma: Float,
    ) {
        if (width <= 0 || height <= 0) return
        val r = radius(sigma)
        if (r == 0) {
            src.copyInto(dst, 0, 0, width * height)
            return
        }
        val k = kernel(sigma)

        // Horizontal pass: src -> scratch
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var acc = 0f
                val kStart = maxOf(-r, -x)
                val kEnd = minOf(r, width - 1 - x)
                for (dx in kStart..kEnd) {
                    acc += src[row + x + dx] * k[dx + r]
                }
                scratch[row + x] = acc
            }
        }

        // Vertical pass: scratch -> dst
        for (y in 0 until height) {
            val row = y * width
            val kStart = maxOf(-r, -y)
            val kEnd = minOf(r, height - 1 - y)
            for (x in 0 until width) {
                var acc = 0f
                for (dy in kStart..kEnd) {
                    acc += scratch[(y + dy) * width + x] * k[dy + r]
                }
                dst[row + x] = acc
            }
        }
    }
}
