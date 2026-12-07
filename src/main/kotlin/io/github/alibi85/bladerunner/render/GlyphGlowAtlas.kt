package io.github.alibi85.bladerunner.render

import io.github.alibi85.bladerunner.BladeRunnerPalette.GlowTier
import java.awt.Font
import java.awt.Shape
import java.awt.font.GlyphVector
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.util.IdentityHashMap
import kotlin.math.roundToInt

/**
 * Bounded access-ordered LRU cache for rendered [GlowMask]s.
 *
 * Uses a zero-allocation flat open-addressed primitive hash table with intrusive LRU links
 * for standard untransformed 100%/100% glyphs (the hot editor path), while delegating
 * transformed or custom-intensity glyphs to a compact fallback map sharing the same cap.
 */
class GlyphGlowAtlas(
    maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private class FontMeta(
        val id: Int,
        val name: String,
        val style: Int,
        val sizeTenths: Int,
        val fontTx: AffineTransform?,
    )

    private class SlowKey(
        val glyphCode: Int,
        val fontId: Int,
        val rgb: Int,
        val tierOrd: Int,
        val scaleHundredths: Int,
        val intensityPercent: Int,
        val spreadPercent: Int,
        val glyphTx: AffineTransform?,
        val fontTx: AffineTransform?,
    ) {
        private val hash: Int = run {
            var h = glyphCode
            h = 31 * h + fontId
            h = 31 * h + rgb
            h = 31 * h + tierOrd
            h = 31 * h + scaleHundredths
            h = 31 * h + intensityPercent
            h = 31 * h + spreadPercent
            h = 31 * h + (glyphTx?.hashCode() ?: 0)
            h = 31 * h + (fontTx?.hashCode() ?: 0)
            h
        }
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean =
            other is SlowKey &&
                glyphCode == other.glyphCode &&
                fontId == other.fontId &&
                rgb == other.rgb &&
                tierOrd == other.tierOrd &&
                scaleHundredths == other.scaleHundredths &&
                intensityPercent == other.intensityPercent &&
                spreadPercent == other.spreadPercent &&
                glyphTx == other.glyphTx &&
                fontTx == other.fontTx
    }

    private val lock = Any()
    private val cap = maxOf(1, maxEntries)
    private val tableCap = Integer.highestOneBit(maxOf(16, cap * 2 - 1)) shl 1
    private val tableMask = tableCap - 1

    // Open-addressed hash table mapping (keyLo, keyHi) -> slot index in [0, cap), or -1 if empty.
    private val buckets = IntArray(tableCap) { -1 }
    private val keyLo = LongArray(cap)
    private val keyHi = LongArray(cap)
    private val values = arrayOfNulls<GlowMask>(cap)
    private val referenced = ByteArray(cap)
    private var clockHand = 0
    private var fastSize = 0
    private var freeTop = cap
    private val freeList = IntArray(cap) { cap - 1 - it }

    // Rare path: transformed fonts/glyphs or non-100% intensity/spread.
    private var slowCache: LinkedHashMap<SlowKey, GlowMask>? = null

    private class RunKey(
        var fontId: Int,
        var rgb: Int,
        var tierOrd: Int,
        var scaleH: Int,
        var count: Int,
        var codes: IntArray,
        var dxs: IntArray,
        var dys: IntArray,
        var hash: Int,
    ) {
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean {
            if (other !is RunKey || hash != other.hash || count != other.count ||
                fontId != other.fontId || rgb != other.rgb || tierOrd != other.tierOrd || scaleH != other.scaleH
            ) return false
            for (i in 0 until count) {
                if (codes[i] != other.codes[i] || dxs[i] != other.dxs[i] || dys[i] != other.dys[i]) return false
            }
            return true
        }
    }

    private val runCache = LinkedHashMap<RunKey, GlowMask>(128, 0.75f, true)
    private val probeDxs = IntArray(MAX_RUN_GLYPHS)
    private val probeDys = IntArray(MAX_RUN_GLYPHS)
    private val probeRunKey = RunKey(0, 0, 0, 0, 0, IntArray(0), probeDxs, probeDys, 0)
    private var lastRunKey: RunKey? = null
    private var lastRunMask: GlowMask? = null

    // Per-Font identity cache avoids synchronized Locale lookup in Font.getFontName().
    private var lastFont: Font? = null
    private var lastFontMeta: FontMeta? = null
    private val fontByIdentity = IdentityHashMap<Font, FontMeta>(16)
    private val fontIdByKey = HashMap<String, Int>(16)
    private var nextFontId = 1

    @Volatile
    private var totalBytes: Long = 0L
    private var hitCount: Long = 0L
    private var missCount: Long = 0L

    val hits: Long get() = synchronized(lock) { hitCount }
    val misses: Long get() = synchronized(lock) { missCount }
    val size: Int get() = synchronized(lock) { fastSize + (slowCache?.size ?: 0) }
    val bytes: Long get() = totalBytes

    private fun resolveFontMetaLocked(font: Font): FontMeta {
        if (font === lastFont) return lastFontMeta!!
        fontByIdentity[font]?.let {
            lastFont = font
            lastFontMeta = it
            return it
        }
        val name = font.fontName
        val style = font.style
        val sizeTenths = (font.size2D * 10f).roundToInt()
        val fontTx = if (font.isTransformed) font.transform.takeUnless { it.isIdentity } else null
        val fk = "$name#$style#$sizeTenths"
        val id = fontIdByKey.getOrPut(fk) { nextFontId++ }
        val meta = FontMeta(id, name, style, sizeTenths, fontTx)
        if (fontByIdentity.size >= 256) fontByIdentity.clear()
        fontByIdentity[font] = meta
        lastFont = font
        lastFontMeta = meta
        return meta
    }

    private fun hashPair(lo: Long, hi: Long): Int {
        val x = (lo xor (hi * -7046029254386353131L)) * -4658895280553007687L
        return (x ushr 32).toInt() and tableMask
    }

    private fun findBucketLocked(lo: Long, hi: Long): Int {
        var b = hashPair(lo, hi)
        while (true) {
            val slot = buckets[b]
            if (slot < 0) return -1
            if (keyLo[slot] == lo && keyHi[slot] == hi) return slot
            b = (b + 1) and tableMask
        }
    }

    private fun evictToLimitLocked(targetTotal: Int) {
        val sc = slowCache
        val slowLimit = maxOf(1, cap ushr 1)
        while (fastSize + (sc?.size ?: 0) > targetTotal) {
            if (fastSize > 0 && (sc == null || sc.size <= slowLimit)) {
                var h = clockHand
                while (true) {
                    val v = values[h]
                    if (v != null) {
                        if (referenced[h] != 0.toByte()) {
                            referenced[h] = 0
                        } else {
                            removeBucketForLocked(h)
                            if (v !== NULL_MASK) totalBytes -= v.bytes
                            values[h] = null
                            freeList[freeTop++] = h
                            fastSize--
                            clockHand = if (h + 1 == cap) 0 else h + 1
                            break
                        }
                    }
                    h = if (h + 1 == cap) 0 else h + 1
                }
            } else {
                val it = sc?.entries?.iterator() ?: break
                if (!it.hasNext()) break
                val old = it.next().value
                it.remove()
                if (old !== NULL_MASK) totalBytes -= old.bytes
            }
        }
    }

    private fun removeBucketForLocked(slot: Int) {
        var b = hashPair(keyLo[slot], keyHi[slot])
        while (buckets[b] != slot) {
            b = (b + 1) and tableMask
        }
        // Backward-shift deletion keeps probe chains tombstone-free.
        var hole = b
        while (true) {
            b = (b + 1) and tableMask
            val moved = buckets[b]
            if (moved < 0) {
                buckets[hole] = -1
                return
            }
            val ideal = hashPair(keyLo[moved], keyHi[moved])
            if (((hole - ideal) and tableMask) < ((b - ideal) and tableMask)) {
                buckets[hole] = moved
                hole = b
            }
        }
    }

    private fun putFastLocked(lo: Long, hi: Long, stored: GlowMask) {
        val existing = findBucketLocked(lo, hi)
        if (existing >= 0) {
            val old = values[existing]
            if (old != null && old !== NULL_MASK) totalBytes -= old.bytes
            values[existing] = stored
            if (stored !== NULL_MASK) totalBytes += stored.bytes
            referenced[existing] = 1
            return
        }
        evictToLimitLocked(cap - 1)
        val slot = freeList[--freeTop]
        keyLo[slot] = lo
        keyHi[slot] = hi
        values[slot] = stored
        referenced[slot] = 0
        var b = hashPair(lo, hi)
        while (buckets[b] >= 0) b = (b + 1) and tableMask
        buckets[b] = slot
        fastSize++
        if (stored !== NULL_MASK) totalBytes += stored.bytes
    }

    /** Zero-closure fast path for [io.github.alibi85.bladerunner.ui.BladeRunnerGlowGraphics2D]. */
    fun getOrRenderGlyph(
        glyphs: GlyphVector,
        glyphIndex: Int,
        posX: Float,
        posY: Float,
        glyphCode: Int,
        font: Font,
        rgb: Int,
        tier: GlowTier,
        sysScale: Float,
        glyphTransform: AffineTransform?,
    ): GlowMask? {
        val rgb24 = rgb and 0xFFFFFF
        val scaleH = (sysScale * 100f).roundToInt()
        val normGlyphTx = if (glyphTransform != null && !glyphTransform.isIdentity) glyphTransform else null
        val meta: FontMeta
        var lo = 0L
        var hi = 0L
        val isFast: Boolean
        synchronized(lock) {
            meta = resolveFontMetaLocked(font)
            isFast = normGlyphTx == null && meta.fontTx == null && scaleH in 0..0x1FFFFF
            if (isFast) {
                lo = (glyphCode.toLong() shl 32) or (meta.id.toLong() and 0xFFFFFFFFL)
                hi = (rgb24.toLong() shl 24) or (tier.ordinal.toLong() shl 21) or (scaleH.toLong() and 0x1FFFFFL)
                val slot = findBucketLocked(lo, hi)
                if (slot >= 0) {
                    if (referenced[slot] == 0.toByte()) referenced[slot] = 1
                    hitCount++
                    val v = values[slot]
                    return if (v === NULL_MASK) null else v
                }
            }
        }
        if (!isFast) {
            return getOrRenderSlow(glyphCode, meta, font, rgb24, tier, sysScale, scaleH, 100, 100, normGlyphTx) {
                glyphs.getGlyphOutline(glyphIndex, -posX, -posY)
            }
        }
        val mask = GlowMaskRenderer.render(
            outline = glyphs.getGlyphOutline(glyphIndex, -posX, -posY),
            ppemDevicePx = font.size2D * sysScale,
            tier = tier,
            argb = rgb24,
            sysScale = sysScale,
        )
        synchronized(lock) {
            missCount++
            putFastLocked(lo, hi, mask ?: NULL_MASK)
        }
        return mask
    }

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
        val rgb24 = rgb and 0xFFFFFF
        val scaleH = (sysScale * 100f).roundToInt()
        val normGlyphTx = if (glyphTransform != null && !glyphTransform.isIdentity) glyphTransform else null
        val meta: FontMeta
        var lo = 0L
        var hi = 0L
        val isFast: Boolean
        synchronized(lock) {
            meta = resolveFontMetaLocked(font)
            isFast = normGlyphTx == null &&
                meta.fontTx == null &&
                intensityPercent == 100 &&
                spreadPercent == 100 &&
                scaleH in 0..0x1FFFFF
            if (isFast) {
                lo = (glyphCode.toLong() shl 32) or (meta.id.toLong() and 0xFFFFFFFFL)
                hi = (rgb24.toLong() shl 24) or (tier.ordinal.toLong() shl 21) or (scaleH.toLong() and 0x1FFFFFL)
                val slot = findBucketLocked(lo, hi)
                if (slot >= 0) {
                    if (referenced[slot] == 0.toByte()) referenced[slot] = 1
                    hitCount++
                    val v = values[slot]
                    return if (v === NULL_MASK) null else v
                }
            }
        }
        if (!isFast) {
            return getOrRenderSlow(
                glyphCode, meta, font, rgb24, tier, sysScale, scaleH,
                intensityPercent, spreadPercent, normGlyphTx, outlineProvider,
            )
        }
        val mask = GlowMaskRenderer.render(
            outline = outlineProvider(),
            ppemDevicePx = font.size2D * sysScale,
            tier = tier,
            argb = rgb24,
            sysScale = sysScale,
        )
        synchronized(lock) {
            missCount++
            putFastLocked(lo, hi, mask ?: NULL_MASK)
        }
        return mask
    }

    private fun getOrRenderSlow(
        glyphCode: Int,
        meta: FontMeta,
        font: Font,
        rgb24: Int,
        tier: GlowTier,
        sysScale: Float,
        scaleH: Int,
        intensityPercent: Int,
        spreadPercent: Int,
        normGlyphTx: AffineTransform?,
        outlineProvider: () -> Shape,
    ): GlowMask? {
        val key = SlowKey(
            glyphCode, meta.id, rgb24, tier.ordinal, scaleH,
            intensityPercent, spreadPercent, normGlyphTx, meta.fontTx,
        )
        synchronized(lock) {
            val cached = slowCache?.get(key)
            if (cached != null) {
                hitCount++
                return if (cached === NULL_MASK) null else cached
            }
        }
        val mask = GlowMaskRenderer.render(
            outline = outlineProvider(),
            ppemDevicePx = font.size2D * sysScale,
            tier = tier,
            argb = rgb24,
            sysScale = sysScale,
            intensityScale = intensityPercent * 0.01f,
            spreadScale = spreadPercent * 0.01f,
        )
        synchronized(lock) {
            missCount++
            val sc = slowCache ?: LinkedHashMap<SlowKey, GlowMask>(16, 0.75f, true).also { slowCache = it }
            val stored = mask ?: NULL_MASK
            val previous = sc.put(key, stored)
            if (previous != null && previous !== NULL_MASK) totalBytes -= previous.bytes
            if (mask != null) totalBytes += mask.bytes
            evictToLimitLocked(cap)
        }
        return mask
    }

    /**
     * Composites a multi-glyph token run (2..[MAX_RUN_GLYPHS] untransformed glyphs) once via
     * Porter-Duff `SrcOver` from cached per-glyph [GlowMask]s so warm repaints issue a single
     * blit without overlapping glyph halo overdraw. Returns `null` if the run has no visible halo
     * or falls back (via [RUN_TOO_LARGE]) when the combined bounds exceed the run cap.
     */
    internal fun getOrRenderRun(
        glyphs: GlyphVector,
        numGlyphs: Int,
        codes: IntArray,
        positions: FloatArray,
        font: Font,
        rgb: Int,
        tier: GlowTier,
        sysScale: Float,
    ): GlowMask? {
        if (numGlyphs < 2 || numGlyphs > MAX_RUN_GLYPHS) return RUN_TOO_LARGE
        val rgb24 = rgb and 0xFFFFFF
        val scaleH = (sysScale * 100f).roundToInt()
        val p0x = positions[0]
        val p0y = positions[1]
        val meta: FontMeta
        var h: Int
        synchronized(lock) {
            meta = resolveFontMetaLocked(font)
            if (meta.fontTx != null) return RUN_TOO_LARGE
            h = meta.id
            h = 31 * h + rgb24
            h = 31 * h + tier.ordinal
            h = 31 * h + scaleH
            h = 31 * h + numGlyphs
            var minDx = 0
            var maxDx = 0
            var minDy = 0
            var maxDy = 0
            for (i in 0 until numGlyphs) {
                val pi = i shl 1
                val dx = ((positions[pi] - p0x) * sysScale).roundToInt()
                val dy = ((positions[pi + 1] - p0y) * sysScale).roundToInt()
                if (dx < minDx) minDx = dx else if (dx > maxDx) maxDx = dx
                if (dy < minDy) minDy = dy else if (dy > maxDy) maxDy = dy
                probeDxs[i] = dx
                probeDys[i] = dy
                h = 31 * h + codes[i]
                h = 31 * h + dx
                h = 31 * h + dy
            }
            if (maxDx - minDx > MAX_RUN_WIDTH || maxDy - minDy > MAX_RUN_HEIGHT) return RUN_TOO_LARGE
            val lrk = lastRunKey
            if (lrk != null && lrk.hash == h && lrk.count == numGlyphs &&
                lrk.fontId == meta.id && lrk.rgb == rgb24 && lrk.tierOrd == tier.ordinal && lrk.scaleH == scaleH
            ) {
                var same = true
                for (i in 0 until numGlyphs) {
                    if (lrk.codes[i] != codes[i] || lrk.dxs[i] != probeDxs[i] || lrk.dys[i] != probeDys[i]) {
                        same = false; break
                    }
                }
                if (same) {
                    val m = lastRunMask!!
                    return if (m === NULL_MASK) null else m
                }
            }
            probeRunKey.fontId = meta.id
            probeRunKey.rgb = rgb24
            probeRunKey.tierOrd = tier.ordinal
            probeRunKey.scaleH = scaleH
            probeRunKey.count = numGlyphs
            probeRunKey.codes = codes
            probeRunKey.hash = h
            val hit = runCache[probeRunKey]
            probeRunKey.codes = EMPTY_INT_ARRAY
            if (hit != null) {
                return if (hit === NULL_MASK) null else hit
            }
        }

        // Snapshot relative offsets before releasing lock (probe arrays are guarded by lock).
        val dxsCopy = IntArray(numGlyphs)
        val dysCopy = IntArray(numGlyphs)
        val codesCopy = codes.copyOf(numGlyphs)
        val masks = arrayOfNulls<GlowMask>(numGlyphs)
        var uMinX = Int.MAX_VALUE
        var uMinY = Int.MAX_VALUE
        var uMaxX = Int.MIN_VALUE
        var uMaxY = Int.MIN_VALUE
        for (i in 0 until numGlyphs) {
            val pi = i shl 1
            val posX = positions[pi]
            val posY = positions[pi + 1]
            val dx = ((posX - p0x) * sysScale).roundToInt()
            val dy = ((posY - p0y) * sysScale).roundToInt()
            dxsCopy[i] = dx
            dysCopy[i] = dy
            val m = getOrRenderGlyph(glyphs, i, posX, posY, codesCopy[i], font, rgb24, tier, sysScale, null)
            masks[i] = m
            if (m != null) {
                val x0 = dx + m.offsetX
                val y0 = dy + m.offsetY
                if (x0 < uMinX) uMinX = x0
                if (y0 < uMinY) uMinY = y0
                if (x0 + m.width > uMaxX) uMaxX = x0 + m.width
                if (y0 + m.height > uMaxY) uMaxY = y0 + m.height
            }
        }

        val combined: GlowMask
        if (uMinX >= uMaxX || uMinY >= uMaxY) {
            combined = NULL_MASK
        } else {
            val rw = uMaxX - uMinX
            val rh = uMaxY - uMinY
            if (rw > MAX_RUN_WIDTH || rh > MAX_RUN_HEIGHT) {
                combined = RUN_TOO_LARGE
            } else {
                val img = BufferedImage(rw, rh, BufferedImage.TYPE_INT_ARGB_PRE)
                val g = img.createGraphics()
                try {
                    g.composite = java.awt.AlphaComposite.SrcOver
                    for (i in 0 until numGlyphs) {
                        val m = masks[i] ?: continue
                        g.drawImage(m.image, dxsCopy[i] + m.offsetX - uMinX, dysCopy[i] + m.offsetY - uMinY, null)
                    }
                } finally {
                    g.dispose()
                }
                combined = GlowMask(img, uMinX, uMinY)
            }
        }

        val key = RunKey(meta.id, rgb24, tier.ordinal, scaleH, numGlyphs, codesCopy, dxsCopy, dysCopy, h)
        synchronized(lock) {
            val prev = runCache.put(key, combined)
            if (prev != null && prev !== NULL_MASK && prev !== RUN_TOO_LARGE) totalBytes -= prev.bytes
            if (combined !== NULL_MASK && combined !== RUN_TOO_LARGE) totalBytes += combined.bytes
            if (runCache.size > MAX_RUN_ENTRIES) {
                val it = runCache.values.iterator()
                if (it.hasNext()) {
                    val m = it.next()
                    it.remove()
                    if (m !== NULL_MASK && m !== RUN_TOO_LARGE) totalBytes -= m.bytes
                }
            }
            lastRunKey = key
            lastRunMask = combined
        }
        return if (combined === NULL_MASK) null else combined
    }

    fun clear() {
        synchronized(lock) {
            buckets.fill(-1)
            values.fill(null)
            referenced.fill(0)
            clockHand = 0
            for (i in 0 until cap) freeList[i] = cap - 1 - i
            freeTop = cap
            fastSize = 0
            slowCache?.clear()
            runCache.clear()
            lastRunKey = null
            lastRunMask = null
            fontByIdentity.clear()
            fontIdByKey.clear()
            lastFont = null
            lastFontMeta = null
            nextFontId = 1
            totalBytes = 0L
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 1500
        private const val MAX_RUN_ENTRIES: Int = 256
        private const val MAX_RUN_GLYPHS: Int = 32
        private const val MAX_RUN_WIDTH: Int = 576
        private const val MAX_RUN_HEIGHT: Int = 192
        private val EMPTY_INT_ARRAY = IntArray(0)
        private val NULL_MASK = GlowMask(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB_PRE), 0, 0)
        internal val RUN_TOO_LARGE = GlowMask(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB_PRE), 0, 0)
    }
}
