package io.github.alibi85.bladerunner.render

import io.github.alibi85.bladerunner.BladeRunnerPalette.GlowTier
import java.awt.Font
import java.awt.Shape
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import kotlin.math.roundToInt

/**
 * Bounded access-ordered LRU cache for rendered [GlowMask]s.
 */
class GlyphGlowAtlas(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    data class Key(
        val glyphCode: Int,
        val fontName: String,
        val fontStyle: Int,
        val sizeTenths: Int,
        val rgb: Int,
        val tier: GlowTier,
        val scaleHundredths: Int,
        val intensityPercent: Int,
        val spreadPercent: Int,
        val glyphTransform: AffineTransform?,
        val fontTransform: AffineTransform? = null,
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<Key, GlowMask>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, GlowMask>): Boolean {
            if (size > maxEntries) {
                val mask = eldest.value
                if (mask !== NULL_MASK) {
                    totalBytes -= mask.bytes
                }
                return true
            }
            return false
        }
    }

    @Volatile
    private var totalBytes: Long = 0L

    private var hitCount: Long = 0L
    private var missCount: Long = 0L

    val hits: Long get() = synchronized(lock) { hitCount }
    val misses: Long get() = synchronized(lock) { missCount }
    val size: Int get() = synchronized(lock) { cache.size }
    val bytes: Long get() = totalBytes

    fun getOrRender(
        glyphCode: Int,
        font: Font,
        rgb: Int,
        tier: GlowTier,
        sysScale: Float,
        intensityPercent: Int,
        spreadPercent: Int,
        glyphTransform: AffineTransform?,
        outlineProvider: () -> Shape,
    ): GlowMask? {
        val normalizedGlyphTx = glyphTransform?.takeUnless { it.isIdentity }
        val normalizedFontTx = if (font.isTransformed) font.transform.takeUnless { it.isIdentity } else null
        val key = Key(
            glyphCode = glyphCode,
            fontName = font.fontName,
            fontStyle = font.style,
            sizeTenths = (font.size2D * 10f).roundToInt(),
            rgb = rgb and 0xFFFFFF,
            tier = tier,
            scaleHundredths = (sysScale * 100f).roundToInt(),
            intensityPercent = intensityPercent,
            spreadPercent = spreadPercent,
            glyphTransform = normalizedGlyphTx,
            fontTransform = normalizedFontTx,
        )

        synchronized(lock) {
            val cached = cache[key]
            if (cached != null) {
                hitCount++
                return if (cached === NULL_MASK) null else cached
            }
        }

        val ppem = font.size2D * sysScale
        val mask = GlowMaskRenderer.render(
            outline = outlineProvider(),
            ppemDevicePx = ppem,
            tier = tier,
            argb = rgb,
            sysScale = sysScale,
            intensityScale = intensityPercent * 0.01f,
            spreadScale = spreadPercent * 0.01f,
        )

        synchronized(lock) {
            missCount++
            val stored = mask ?: NULL_MASK
            val previous = cache.put(key, stored)
            if (previous != null && previous !== NULL_MASK) totalBytes -= previous.bytes
            if (mask != null) totalBytes += mask.bytes
        }
        return mask
    }

    fun clear() {
        synchronized(lock) {
            cache.clear()
            totalBytes = 0L
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 1500
        private val NULL_MASK = GlowMask(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB_PRE), 0, 0)
    }
}
