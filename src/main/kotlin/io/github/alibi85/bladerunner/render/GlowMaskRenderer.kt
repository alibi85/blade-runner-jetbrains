package io.github.alibi85.bladerunner.render

import io.github.alibi85.bladerunner.BladeRunnerPalette.GlowTier
import java.awt.Color
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.image.BufferedImage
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

        val core = rasterizeAlpha(outline, sysScale, offsetX, offsetY, w, h)
        var hasCoverage = false
        for (v in core) {
            if (v > 0f) {
                hasCoverage = true
                break
            }
        }
        if (!hasCoverage) return null

        val len = w * h
        val cloud = FloatArray(len)
        val scratch = FloatArray(len)
        GaussianBlur.separable(core, cloud, scratch, w, h, outerSigma)

        val moat = if (tier.moatK > 0f && moatSigma > 0f) {
            FloatArray(len).also { GaussianBlur.separable(core, it, scratch, w, h, moatSigma) }
        } else {
            null
        }

        val gain = tier.outerGain * intensityScale
        val rgb = argb and 0xFFFFFF
        val pixels = IntArray(len)
        var nonZero = false
        for (i in 0 until len) {
            val c = (cloud[i] * gain).coerceIn(0f, 1f)
            val m = if (moat != null) (moat[i] * tier.moatK).coerceIn(0f, 1f) else 0f
            // Subtract core coverage too so the inner glyph stroke never gets double-tinted.
            val halo = c * (1f - m) * (1f - core[i])
            val alphaByte = (halo * 255f + 0.5f).toInt().coerceIn(0, 255)
            if (alphaByte > 0) {
                pixels[i] = (alphaByte shl 24) or rgb
                nonZero = true
            }
        }
        if (!nonZero) return null

        // BufferedImage.setRGB premultiplies for TYPE_INT_ARGB_PRE while keeping the image managed
        // (eligible for Metal/D3D GPU texture caching).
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
    ): FloatArray {
        val alpha = FloatArray(w * h)
        val coverage = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = coverage.createGraphics()
        try {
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
        val argb = coverage.getRGB(0, 0, w, h, null, 0, w)
        for (i in alpha.indices) {
            alpha[i] = (argb[i] ushr 24) / 255f
        }
        return alpha
    }
}
