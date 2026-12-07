package io.github.alibi85.bladerunner.render

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.exp

/**
 * Separable 1D Gaussian blur over a single-channel `FloatArray` with zero-padded constant borders
 * (matching `scipy.ndimage.gaussian_filter(..., mode="constant", cval=0.0)`).
 */
object GaussianBlur {

    private const val MAX_CACHED_KERNELS = 64
    private val kernelCache = ConcurrentHashMap<Int, FloatArray>(32)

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

    private fun cachedKernel(sigma: Float): FloatArray {
        val bits = sigma.toRawBits()
        kernelCache[bits]?.let { return it }
        val computed = kernel(sigma)
        if (kernelCache.size < MAX_CACHED_KERNELS) {
            kernelCache.putIfAbsent(bits, computed)
        }
        return computed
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
        val k = cachedKernel(sigma)
        val kLen = 2 * r + 1

        // Horizontal pass: src -> scratch (split into left border, bounds-check-free interior, right border)
        if (width > 2 * r) {
            val interiorEnd = width - r
            for (y in 0 until height) {
                val row = y * width
                for (x in 0 until r) {
                    var acc = 0f
                    val base = row + x
                    for (dx in -x..r) {
                        acc += src[base + dx] * k[dx + r]
                    }
                    scratch[base] = acc
                }
                for (x in r until interiorEnd) {
                    var acc = 0f
                    val srcBase = row + x - r
                    for (ki in 0 until kLen) {
                        acc += src[srcBase + ki] * k[ki]
                    }
                    scratch[row + x] = acc
                }
                for (x in interiorEnd until width) {
                    var acc = 0f
                    val base = row + x
                    val kEnd = width - 1 - x
                    for (dx in -r..kEnd) {
                        acc += src[base + dx] * k[dx + r]
                    }
                    scratch[base] = acc
                }
            }
        } else {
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
        }

        // Vertical pass: scratch -> dst (row-major contiguous inner loop over x for SIMD vectorization)
        for (y in 0 until height) {
            val row = y * width
            val kStart = maxOf(-r, -y)
            val kEnd = minOf(r, height - 1 - y)
            val firstSrcRow = (y + kStart) * width
            val firstW = k[kStart + r]
            for (x in 0 until width) {
                dst[row + x] = scratch[firstSrcRow + x] * firstW
            }
            for (dy in (kStart + 1)..kEnd) {
                val srcRow = (y + dy) * width
                val w = k[dy + r]
                for (x in 0 until width) {
                    dst[row + x] += scratch[srcRow + x] * w
                }
            }
        }
    }
}
