package io.github.alibi85.bladerunner.render

import kotlin.math.ceil
import kotlin.math.exp

/**
 * Separable 1D Gaussian blur over a single-channel `FloatArray` with zero-padded constant borders
 * (matching `scipy.ndimage.gaussian_filter(..., mode="constant", cval=0.0)`).
 */
object GaussianBlur {

    private const val MAX_CACHED_KERNELS = 64
    private val cacheLock = Any()
    private var cacheBits = IntArray(0)
    private var cacheKernels = emptyArray<FloatArray>()

    // Each cached array stores the 2*r+1 kernel taps followed by a trailing tag element holding `sigma`
    // so a single @Volatile reference read publishes both `(sigmaBits, taps)` atomically with zero wrapper class.
    @Volatile
    private var mru0: FloatArray? = null
    @Volatile
    private var mru1: FloatArray? = null

    fun radius(sigma: Float): Int {
        if (!sigma.isFinite() || sigma <= 0f) return 0
        return ceil(sigma * 3.0).toInt().coerceAtLeast(1)
    }

    fun kernel(sigma: Float): FloatArray {
        val r = radius(sigma)
        if (r == 0) return floatArrayOf(1f)
        val out = FloatArray(2 * r + 1)
        val invTwoSigmaSq = 1.0 / (2.0 * sigma.toDouble() * sigma.toDouble())
        var sum = 1.0
        out[r] = 1f
        for (d in 1..r) {
            val w = exp(-(d * d) * invTwoSigmaSq)
            val wf = w.toFloat()
            out[r - d] = wf
            out[r + d] = wf
            sum += 2.0 * w
        }
        val invSum = (1.0 / sum).toFloat()
        for (i in out.indices) {
            out[i] *= invSum
        }
        return out
    }

    private fun cachedKernel(sigma: Float): FloatArray {
        val bits = sigma.toRawBits()
        val e0 = mru0
        if (e0 != null && e0[e0.size - 1].toRawBits() == bits) return e0
        val e1 = mru1
        if (e1 != null && e1[e1.size - 1].toRawBits() == bits) return e1
        synchronized(cacheLock) {
            val cur0 = mru0
            if (cur0 != null && cur0[cur0.size - 1].toRawBits() == bits) return cur0
            val cur1 = mru1
            if (cur1 != null && cur1[cur1.size - 1].toRawBits() == bits) return cur1
            val b = cacheBits
            var found: FloatArray? = null
            for (i in b.indices) {
                if (b[i] == bits) {
                    found = cacheKernels[i]
                    break
                }
            }
            if (found == null) {
                val raw = kernel(sigma)
                val tagged = raw.copyOf(raw.size + 1)
                tagged[raw.size] = sigma
                found = tagged
                if (b.size < MAX_CACHED_KERNELS) {
                    val n = b.size
                    cacheBits = b.copyOf(n + 1).also { it[n] = bits }
                    cacheKernels = Array(n + 1) { if (it < n) cacheKernels[it] else found }
                }
            }
            mru1 = cur0
            mru0 = found
            return found
        }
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
        // Find tight non-zero bounding box so padded regions skip unnecessary MACs.
        var minY = height
        var maxY = 0
        var minX = width
        var maxX = 0
        for (y in 0 until height) {
            val row = y * width
            var x = 0
            while (x < width && src[row + x] == 0f) x++
            if (x < width) {
                if (y < minY) minY = y
                maxY = y + 1
                if (x < minX) minX = x
                var rx = width - 1
                while (rx >= maxX && src[row + rx] == 0f) rx--
                if (rx + 1 > maxX) maxX = rx + 1
            }
        }
        if (minY >= maxY) {
            dst.fill(0f, 0, width * height)
            return
        }
        separableBounded(src, dst, scratch, width, height, sigma, minX, maxX, minY, maxY, zeroOutside = true)
    }

    /**
     * Exact separable Gaussian blur assuming [src] is non-zero strictly within
     * `[srcXMin, srcXMax) x [srcYMin, srcYMax)`. Never reads [src] outside that rectangle.
     * Writes exact blurred values to `[max(0, srcXMin - r), min(width, srcXMax + r))` x
     * `[max(0, srcYMin - r), min(height, srcYMax + r))`.
     */
    internal fun separableBounded(
        src: FloatArray,
        dst: FloatArray,
        scratch: FloatArray,
        width: Int,
        height: Int,
        sigma: Float,
        srcXMin: Int,
        srcXMax: Int,
        srcYMin: Int,
        srcYMax: Int,
        zeroOutside: Boolean,
    ) {
        val r = radius(sigma)
        if (r == 0) {
            if (zeroOutside) {
                dst.fill(0f, 0, width * height)
            }
            for (y in srcYMin until srcYMax) {
                val row = y * width
                src.copyInto(dst, row + srcXMin, row + srcXMin, row + srcXMax)
            }
            return
        }

        val k = cachedKernel(sigma)
        val kCenter = k[r]
        val outXMin = maxOf(0, srcXMin - r)
        val outXMax = minOf(width, srcXMax + r)
        val outYMin = maxOf(0, srcYMin - r)
        val outYMax = minOf(height, srcYMax + r)

        // Horizontal pass: src -> scratch (only non-zero source rows, tight tap range + symmetric folding)
        val intStart = srcXMin + r
        val intEnd = srcXMax - r
        if (intStart < intEnd) {
            for (y in srcYMin until srcYMax) {
                val row = y * width
                for (x in outXMin until intStart) {
                    var acc = 0f
                    val base = row + x
                    val dMin = maxOf(-r, srcXMin - x)
                    val dMax = minOf(r, srcXMax - 1 - x)
                    for (dx in dMin..dMax) acc += src[base + dx] * k[r + dx]
                    scratch[base] = acc
                }
                for (x in intStart until intEnd) {
                    val base = row + x
                    var acc = src[base] * kCenter
                    for (d in 1..r) {
                        acc += (src[base - d] + src[base + d]) * k[r + d]
                    }
                    scratch[base] = acc
                }
                for (x in intEnd until outXMax) {
                    var acc = 0f
                    val base = row + x
                    val dMin = maxOf(-r, srcXMin - x)
                    val dMax = minOf(r, srcXMax - 1 - x)
                    for (dx in dMin..dMax) acc += src[base + dx] * k[r + dx]
                    scratch[base] = acc
                }
            }
        } else {
            for (y in srcYMin until srcYMax) {
                val row = y * width
                for (x in outXMin until outXMax) {
                    var acc = 0f
                    val base = row + x
                    val dMin = maxOf(-r, srcXMin - x)
                    val dMax = minOf(r, srcXMax - 1 - x)
                    for (dx in dMin..dMax) acc += src[base + dx] * k[r + dx]
                    scratch[base] = acc
                }
            }
        }

        if (zeroOutside) {
            if (outYMin > 0) dst.fill(0f, 0, outYMin * width)
            if (outYMax < height) dst.fill(0f, outYMax * width, height * width)
        }

        // Vertical pass: scratch -> dst (only active rows, symmetric row folding halves dst RMW + multiplies)
        for (y in outYMin until outYMax) {
            val row = y * width
            if (zeroOutside) {
                if (outXMin > 0) dst.fill(0f, row, row + outXMin)
                if (outXMax < width) dst.fill(0f, row + outXMax, row + width)
            }
            val dMin = maxOf(-r, srcYMin - y)
            val dMax = minOf(r, srcYMax - 1 - y)
            if (dMin <= 0 && dMax >= 0) {
                for (x in outXMin until outXMax) {
                    dst[row + x] = scratch[row + x] * kCenter
                }
                val symMax = minOf(-dMin, dMax)
                for (d in 1..symMax) {
                    val w = k[r + d]
                    val up = (y - d) * width
                    val dn = (y + d) * width
                    for (x in outXMin until outXMax) {
                        dst[row + x] += (scratch[up + x] + scratch[dn + x]) * w
                    }
                }
                for (dy in dMin until -symMax) {
                    val w = k[r + dy]
                    val sr = (y + dy) * width
                    for (x in outXMin until outXMax) {
                        dst[row + x] += scratch[sr + x] * w
                    }
                }
                for (dy in (symMax + 1)..dMax) {
                    val w = k[r + dy]
                    val sr = (y + dy) * width
                    for (x in outXMin until outXMax) {
                        dst[row + x] += scratch[sr + x] * w
                    }
                }
            } else {
                val firstRow = (y + dMin) * width
                val firstW = k[r + dMin]
                for (x in outXMin until outXMax) {
                    dst[row + x] = scratch[firstRow + x] * firstW
                }
                for (dy in (dMin + 1)..dMax) {
                    val w = k[r + dy]
                    val sr = (y + dy) * width
                    for (x in outXMin until outXMax) {
                        dst[row + x] += scratch[sr + x] * w
                    }
                }
            }
        }
    }
}
