package io.github.alibi85.bladerunner.render

import io.github.alibi85.bladerunner.BladeRunnerPalette.GlowTier
import java.awt.Font
import java.awt.Shape
import java.awt.geom.AffineTransform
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
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<Key, GlowMask?>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, GlowMask?>): Boolean {
            if (size > maxEntries) {
                eldest.value?.let { totalBytes -= it.bytes }
                return true
            }
            return false
        }
    }

    @Volatile
    private var totalBytes: Long = 0L

    @Volatile
    var hits: Long = 0L
        private set

    @Volatile
    var misses: Long = 0L
        private set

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
        val normalizedTransform = glyphTransform?.takeUnless { it.isIdentity }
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
            glyphTransform = normalizedTransform,
        )

        synchronized(lock) {
            if (cache.containsKey(key)) {
                hits++
                return cache[key]
            }
        }

        val ppem = font.size2D * sysScale
        val mask = GlowMaskRenderer.render(
            outline = outlineProvider(),
            ppemDevicePx = ppem,
            tier = tier,
            argb = rgb,
            sysScale = sysScale,
            intensityScale = intensityPercent / 100f,
            spreadScale = spreadPercent / 100f,
        )

        synchronized(lock) {
            misses++
            val previous = cache.put(key, mask)
            if (previous != null) totalBytes -= previous.bytes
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
    }
}
