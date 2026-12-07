package io.github.alibi85.bladerunner.render

import io.github.alibi85.bladerunner.BladeRunnerPalette.GlowTier
import java.awt.Color
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import kotlin.math.ceil
import kotlin.math.floor

/**
 * A cached, device-pixel premultiplied halo mask for a single glyph.
 *
 * Its top-left pixel sits at ([offsetX], [offsetY]) device pixels relative to the glyph's baseline origin.
 */
class GlowMask(
    val image: BufferedImage,
    val offsetX: Int,
    val offsetY: Int,
) {
    val width: Int get() = image.width
    val height: Int get() = image.height
    val bytes: Long get() = 4L * width * height
}

/**
 * Renders Blade Runner's optical `cloud * (1 - moat)` halo for a glyph outline in device pixels.
 *
 * The core glyph is NOT baked into this mask — the editor paints the native vector/subpixel glyph
 * directly on top of the halo, preserving crisp kerning, ligatures, and subpixel antialiasing.
 */
object GlowMaskRenderer {

    private const val MAX_MASK_DIMENSION: Int = 512
    private const val MAX_POOLED_PIXELS: Int = 65_536
    private const val MAX_POOLED_DIM: Int = 256
    private const val INV_255: Float = 1f / 255f

    private class Workspace {
        var core = FloatArray(4096)
        var cloud = FloatArray(4096)
        var scratch = FloatArray(4096)
        var moat = FloatArray(4096)
        var pixels = IntArray(4096)
        var coverageWidth = 128
        var coverageHeight = 128
        var coverage = BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB)
        var coverageData: IntArray = (coverage.raster.dataBuffer as DataBufferInt).data

        fun ensureArrays(len: Int, needMoat: Boolean) {
            if (core.size < len) {
                val cap = maxOf(len, core.size * 2)
                core = FloatArray(cap)
                cloud = FloatArray(cap)
                scratch = FloatArray(cap)
                pixels = IntArray(cap)
            }
            if (needMoat && moat.size < len) {
                moat = FloatArray(maxOf(len, moat.size * 2))
            }
        }

        fun ensureCoverage(w: Int, h: Int): BufferedImage {
            if (w > coverageWidth || h > coverageHeight) {
                coverageWidth = maxOf(w, coverageWidth * 2)
                coverageHeight = maxOf(h, coverageHeight * 2)
                coverage = BufferedImage(coverageWidth, coverageHeight, BufferedImage.TYPE_INT_ARGB)
                coverageData = (coverage.raster.dataBuffer as DataBufferInt).data
            } else {
                val stride = coverageWidth
                val data = coverageData
                for (y in 0 until h) {
                    val row = y * stride
                    data.fill(0, row, row + w)
                }
            }
            return coverage
        }
    }

    private val threadWorkspace = ThreadLocal.withInitial { Workspace() }

    fun render(
        outline: Shape,
        ppemDevicePx: Float,
        tier: GlowTier,
        argb: Int,
        sysScale: Float,
        intensityScale: Float = 1f,
        spreadScale: Float = 1f,
    ): GlowMask? {
        require(sysScale > 0f) { "sysScale must be positive, got $sysScale" }
        val bounds = outline.bounds2D
        if (bounds.isEmpty || ppemDevicePx <= 0f || intensityScale <= 0f) return null

        val outerSigma = (ppemDevicePx * tier.outerR * spreadScale).coerceAtLeast(0.5f)
        val moatSigma = (ppemDevicePx * tier.moatR * spreadScale).coerceAtLeast(0f)
        val pad = GaussianBlur.radius(outerSigma)

        val minX = floor(bounds.minX * sysScale).toInt()
        val minY = floor(bounds.minY * sysScale).toInt()
        val maxX = ceil(bounds.maxX * sysScale).toInt()
        val maxY = ceil(bounds.maxY * sysScale).toInt()
        val w = maxOf(maxX - minX, 0) + 2 * pad
        val h = maxOf(maxY - minY, 0) + 2 * pad
        if (w <= 0 || h <= 0 || w > MAX_MASK_DIMENSION || h > MAX_MASK_DIMENSION) return null

        val offsetX = minX - pad
        val offsetY = minY - pad
        val len = w * h
        val needMoat = tier.moatK > 0f && moatSigma > 0f

        val ws = if (len <= MAX_POOLED_PIXELS && w <= MAX_POOLED_DIM && h <= MAX_POOLED_DIM) {
            threadWorkspace.get().also { it.ensureArrays(len, needMoat) }
        } else {
            null
        }

        val core = ws?.core ?: FloatArray(len)
        val hasCoverage = rasterizeAlpha(outline, sysScale, offsetX, offsetY, w, h, core, ws)
        if (!hasCoverage) return null

        val cloud = ws?.cloud ?: FloatArray(len)
        val scratch = ws?.scratch ?: FloatArray(len)
        GaussianBlur.separable(core, cloud, scratch, w, h, outerSigma)

        val moat = if (needMoat) {
            (ws?.moat ?: FloatArray(len)).also { GaussianBlur.separable(core, it, scratch, w, h, moatSigma) }
        } else {
            null
        }

        val gain = tier.outerGain * intensityScale
        val moatK = tier.moatK
        val rgb = argb and 0xFFFFFF
        val pixels = ws?.pixels ?: IntArray(len)
        var nonZero = false
        if (moat != null) {
            for (i in 0 until len) {
                val c = (cloud[i] * gain).coerceIn(0f, 1f)
                val m = (moat[i] * moatK).coerceIn(0f, 1f)
                // Subtract core coverage too so the inner glyph stroke never gets double-tinted.
                val halo = c * (1f - m) * (1f - core[i])
                val alphaByte = (halo * 255f + 0.5f).toInt().coerceIn(0, 255)
                if (alphaByte > 0) {
                    pixels[i] = (alphaByte shl 24) or rgb
                    nonZero = true
                } else {
                    pixels[i] = 0
                }
            }
        } else {
            for (i in 0 until len) {
                val c = (cloud[i] * gain).coerceIn(0f, 1f)
                val halo = c * (1f - core[i])
                val alphaByte = (halo * 255f + 0.5f).toInt().coerceIn(0, 255)
                if (alphaByte > 0) {
                    pixels[i] = (alphaByte shl 24) or rgb
                    nonZero = true
                } else {
                    pixels[i] = 0
                }
            }
        }
        if (!nonZero) return null

        // BufferedImage.setRGB premultiplies for TYPE_INT_ARGB_PRE while keeping the image managed
        // (eligible for Metal/D3D GPU texture caching — never touch DataBufferInt on this output image).
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB_PRE)
        image.setRGB(0, 0, w, h, pixels, 0, w)
        return GlowMask(image, offsetX, offsetY)
    }

    private fun rasterizeAlpha(
        outline: Shape,
        sysScale: Float,
        offsetX: Int,
        offsetY: Int,
        w: Int,
        h: Int,
        alphaOut: FloatArray,
        ws: Workspace?,
    ): Boolean {
        val coverage: BufferedImage
        val covData: IntArray
        val stride: Int
        if (ws != null) {
            coverage = ws.ensureCoverage(w, h)
            covData = ws.coverageData
            stride = ws.coverageWidth
        } else {
            coverage = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            covData = (coverage.raster.dataBuffer as DataBufferInt).data
            stride = w
        }

        val g = coverage.createGraphics()
        try {
            g.setClip(0, 0, w, h)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            g.translate(-offsetX.toDouble(), -offsetY.toDouble())
            g.scale(sysScale.toDouble(), sysScale.toDouble())
            g.color = Color.WHITE
            g.fill(outline)
        } finally {
            g.dispose()
        }

        var nonZero = false
        for (y in 0 until h) {
            val srcRow = y * stride
            val dstRow = y * w
            for (x in 0 until w) {
                val a = covData[srcRow + x] ushr 24
                if (a != 0) {
                    alphaOut[dstRow + x] = a * INV_255
                    nonZero = true
                } else {
                    alphaOut[dstRow + x] = 0f
                }
            }
        }
        return nonZero
    }
}
