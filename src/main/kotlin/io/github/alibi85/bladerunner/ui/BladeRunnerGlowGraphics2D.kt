package io.github.alibi85.bladerunner.ui

import com.intellij.ui.Graphics2DDelegate
import io.github.alibi85.bladerunner.BladeRunnerPalette
import io.github.alibi85.bladerunner.render.DeviceScale
import io.github.alibi85.bladerunner.render.DisplayP3ColorMapper
import io.github.alibi85.bladerunner.render.GlyphGlowAtlas
import io.github.alibi85.bladerunner.render.MacDisplayGamutDetector
import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsConfiguration
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.font.GlyphVector
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.geom.Area
import java.awt.geom.Rectangle2D
import java.text.AttributedCharacterIterator
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

enum class GlowTarget {
    EDITOR,
    CONSOLE,
    UI,
}

/**
 * [Graphics2DDelegate] that paints Blade Runner's 5-tier selective optical neon glow
 * directly underneath native vector/subpixel glyphs, and applies per-monitor Display P3
 * color compensation on macOS wide-gamut displays.
 */
class BladeRunnerGlowGraphics2D private constructor(
    graphics: Graphics2D,
    private val atlas: GlyphGlowAtlas,
    private val settings: () -> BladeRunnerSettings.State,
    private val isActive: () -> Boolean,
    val target: GlowTarget,
    private val isSchemeActive: () -> Boolean,
    private val componentConfig: GraphicsConfiguration?,
    private val isWideGamut: (GraphicsConfiguration?, GraphicsConfiguration?) -> Boolean,
    private val isNativeP3: Boolean,
    private var haloClip: Shape?,
    private var componentClip: Shape?,
) : Graphics2DDelegate(graphics) {

    constructor(
        graphics: Graphics2D,
        atlas: GlyphGlowAtlas,
        settings: () -> BladeRunnerSettings.State,
        isActive: () -> Boolean,
        target: GlowTarget,
        isSchemeActive: () -> Boolean = isActive,
        componentConfig: GraphicsConfiguration? = null,
        isWideGamut: (GraphicsConfiguration?, GraphicsConfiguration?) -> Boolean =
            DEFAULT_WIDE_GAMUT,
        isNativeP3: Boolean = false,
    ) : this(
        graphics = graphics,
        atlas = atlas,
        settings = settings,
        isActive = isActive,
        target = target,
        isSchemeActive = isSchemeActive,
        componentConfig = componentConfig,
        isWideGamut = isWideGamut,
        isNativeP3 = isNativeP3,
        haloClip = deviceClip(graphics),
        componentClip = null,
    ) {
        componentClip = haloClip
    }

    private fun isTargetEnabled(state: BladeRunnerSettings.State): Boolean =
        target != GlowTarget.UI && state.enabled && isActive()

    private fun currentGlowingTier(targetFont: Font? = font): BladeRunnerPalette.GlowTier? {
        val color = paint as? Color ?: return null
        val argb = color.rgb
        if ((argb ushr 24) == 0) return null
        return BladeRunnerPalette.tierFor(argb, isItalic = targetFont?.isItalic == true)
    }

    private fun isP3CompensationActive(): Boolean {
        if (isNativeP3 || target == GlowTarget.UI || !DisplayP3ColorMapper.isSupportedPlatform || !isSchemeActive()) return false
        return isWideGamut(myDelegate.deviceConfiguration, componentConfig)
    }

    override fun fillRect(x: Int, y: Int, width: Int, height: Int) {
        if (isNativeP3 && target != GlowTarget.UI) {
            val c = paint as? Color
            val matched = when (c?.rgb) {
                EDITOR_BG_ARGB -> SEAMLESS_EDITOR_BG_P3
                CARET_ROW_ARGB -> SEAMLESS_CARET_ROW_P3
                DIFF_INSERTED_ARGB -> SEAMLESS_DIFF_INSERTED_P3
                DIFF_CONFLICT_ARGB -> SEAMLESS_DIFF_CONFLICT_P3
                DIFF_DELETED_ARGB -> SEAMLESS_DIFF_DELETED_P3
                NOT_TOP_FRAME_ARGB -> SEAMLESS_NOT_TOP_FRAME_P3
                READONLY_BG_ARGB -> SEAMLESS_READONLY_BG_P3
                DIFF_MODIFIED_ARGB -> SEAMLESS_DIFF_MODIFIED_P3
                else -> null
            }
            if (matched != null) {
                val saved = myDelegate.paint
                myDelegate.paint = matched
                try {
                    myDelegate.fillRect(x, y, width, height)
                } finally {
                    myDelegate.paint = saved
                }
                return
            }
        }
        myDelegate.fillRect(x, y, width, height)
    }

    private fun compensatedPaintOrNull(p3Active: Boolean): Color? {
        if (!p3Active) return null
        val color = paint as? Color ?: return null
        if ((color.rgb ushr 24) == 0) return null
        val mapped = DisplayP3ColorMapper.compensate(color)
        return if (mapped === color) null else mapped
    }

    private inline fun withCompensatedPaint(p3Active: Boolean = isP3CompensationActive(), draw: () -> Unit) {
        val mapped = compensatedPaintOrNull(p3Active)
        if (mapped == null) {
            draw()
            return
        }
        val saved = myDelegate.paint
        myDelegate.paint = mapped
        try {
            draw()
        } finally {
            myDelegate.paint = saved
        }
    }

    override fun create(): Graphics =
        BladeRunnerGlowGraphics2D(
            graphics = myDelegate.create() as Graphics2D,
            atlas = atlas,
            settings = settings,
            isActive = isActive,
            target = target,
            isSchemeActive = isSchemeActive,
            componentConfig = componentConfig,
            isWideGamut = isWideGamut,
            isNativeP3 = isNativeP3,
            haloClip = haloClip,
            componentClip = componentClip,
        )

    override fun create(x: Int, y: Int, width: Int, height: Int): Graphics {
        val parentClip = deviceClip(myDelegate)
        val rawChild = myDelegate.create(x, y, width, height) as Graphics2D
        val childClip = deviceClip(rawChild)
        return BladeRunnerGlowGraphics2D(
            graphics = rawChild,
            atlas = atlas,
            settings = settings,
            isActive = isActive,
            target = target,
            isSchemeActive = isSchemeActive,
            componentConfig = componentConfig,
            isWideGamut = isWideGamut,
            isNativeP3 = isNativeP3,
            haloClip = parentClip,
            componentClip = childClip,
        )
    }

    override fun drawString(str: String, x: Int, y: Int) = drawString(str, x.toFloat(), y.toFloat())

    override fun drawString(str: String, x: Float, y: Float) {
        if (str.isEmpty() || !isTargetEnabled(settings()) || currentGlowingTier() == null) {
            withCompensatedPaint { myDelegate.drawString(str, x, y) }
            return
        }
        TextLayout(str, font, fontRenderContext).draw(this, x, y)
    }

    override fun drawString(iterator: AttributedCharacterIterator, x: Int, y: Int) =
        drawString(iterator, x.toFloat(), y.toFloat())

    override fun drawString(iterator: AttributedCharacterIterator, x: Float, y: Float) {
        if (iterator.beginIndex == iterator.endIndex || !isTargetEnabled(settings())) {
            withCompensatedPaint { myDelegate.drawString(iterator, x, y) }
            return
        }
        TextLayout(iterator, fontRenderContext).draw(this, x, y)
    }

    override fun drawChars(data: CharArray, offset: Int, length: Int, x: Int, y: Int) {
        if (length <= 0 || !isTargetEnabled(settings()) || currentGlowingTier() == null) {
            withCompensatedPaint { myDelegate.drawChars(data, offset, length, x, y) }
            return
        }
        drawString(String(data, offset, length), x.toFloat(), y.toFloat())
    }

    override fun drawBytes(data: ByteArray, offset: Int, length: Int, x: Int, y: Int) {
        if (length <= 0 || !isTargetEnabled(settings()) || currentGlowingTier() == null) {
            withCompensatedPaint { myDelegate.drawBytes(data, offset, length, x, y) }
            return
        }
        drawString(String(data, offset, length, Charsets.ISO_8859_1), x.toFloat(), y.toFloat())
    }

    override fun drawGlyphVector(g: GlyphVector, x: Float, y: Float) {
        val p3Active = isP3CompensationActive()
        if (isTargetEnabled(settings())) {
            val tier = currentGlowingTier(g.font)
            if (tier != null) {
                paintSelectiveHalo(g, x, y, tier, p3Active)
            }
        }
        withCompensatedPaint(p3Active) { myDelegate.drawGlyphVector(g, x, y) }
    }

    private fun paintSelectiveHalo(
        glyphs: GlyphVector,
        x: Float,
        y: Float,
        tier: BladeRunnerPalette.GlowTier,
        p3Active: Boolean,
    ) {
        val numGlyphs = glyphs.numGlyphs
        if (numGlyphs <= 0) return
        val foreground = paint as? Color ?: return
        val fgArgb = foreground.rgb
        val fgAlpha = (fgArgb ushr 24) and 0xFF
        if (fgAlpha == 0) return
        val alpha = composite as? AlphaComposite ?: return
        if (alpha.rule != AlphaComposite.SRC_OVER || alpha.alpha <= 0f) return

        val glyphFont = glyphs.font
        val shadowRgb = BladeRunnerPalette.shadowRgbFor(fgArgb)
        val haloRgb = if (p3Active) DisplayP3ColorMapper.compensateRgb(shadowRgb) else shadowRgb
        val combinedAlpha = (alpha.alpha * (fgAlpha / 255f)).coerceIn(0f, 1f)
        val needAlphaDerive = combinedAlpha < 0.999f || alpha.alpha < 0.999f
        val hasGlyphTransforms = (glyphs.layoutFlags and GlyphVector.FLAG_HAS_TRANSFORMS) != 0

        var scratch = glyphScratch.get()
        if (scratch == null) {
            scratch = arrayOf(IntArray(64), FloatArray(128), AffineTransform())
            glyphScratch.set(scratch)
        }
        var codes = scratch[0] as IntArray
        if (codes.size < numGlyphs) {
            codes = IntArray(maxOf(numGlyphs, codes.size * 2))
            scratch[0] = codes
        }
        val needPos = numGlyphs shl 1
        var positions = scratch[1] as FloatArray
        if (positions.size < needPos) {
            positions = FloatArray(maxOf(needPos, positions.size * 2))
            scratch[1] = positions
        }
        glyphs.getGlyphCodes(0, numGlyphs, codes)
        glyphs.getGlyphPositions(0, numGlyphs, positions)

        val needClipRelax = haloClip !== componentClip
        val rawTx = myDelegate.transform
        val scale = DeviceScale.of(myDelegate, rawTx)
        val isDirect1to1 = isAxisAlignedPositiveScale(rawTx) &&
            abs(rawTx.scaleX - scale.toDouble()) < 1e-4 &&
            abs(rawTx.scaleY - scale.toDouble()) < 1e-4

        if (isDirect1to1 && !needClipRelax) {
            val delegate = myDelegate
            val savedComposite = if (needAlphaDerive) delegate.composite else null
            if (needAlphaDerive) delegate.composite = alpha.derive(combinedAlpha)
            try {
                blitDirect1to1(delegate, rawTx, glyphs, numGlyphs, codes, positions, glyphFont, x, y, haloRgb, tier, scale, hasGlyphTransforms)
            } finally {
                delegate.transform = rawTx
                if (savedComposite != null) delegate.composite = savedComposite
            }
            return
        }

        val halo = myDelegate.create() as Graphics2D
        try {
            val haloTx = halo.transform
            val padUserPx = ceil(glyphFont.size2D * tier.outerR * 3.0).toFloat() + 1f
            relaxHaloClip(halo, haloTx, padUserPx)
            if (needAlphaDerive) {
                halo.composite = alpha.derive(combinedAlpha)
            }

            if (isDirect1to1) {
                blitDirect1to1(halo, haloTx, glyphs, numGlyphs, codes, positions, glyphFont, x, y, haloRgb, tier, scale, hasGlyphTransforms)
            } else {
                halo.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR,
                )
                val invScale = 1.0 / scale.toDouble()
                val blit = scratch[2] as AffineTransform
                val currentClip = halo.clip
                val clipRect = currentClip as? Rectangle2D
                for (i in 0 until numGlyphs) {
                    val posIdx = i shl 1
                    val posX = positions[posIdx]
                    val posY = positions[posIdx + 1]
                    val glyphTx = if (hasGlyphTransforms) glyphs.getGlyphTransform(i) else null
                    val mask = atlas.getOrRenderGlyph(
                        glyphs, i, posX, posY, codes[i], glyphFont, haloRgb, tier, scale, glyphTx,
                    ) ?: continue
                    val deviceX = ((x + posX) * scale).roundToInt() + mask.offsetX
                    val deviceY = ((y + posY) * scale).roundToInt() + mask.offsetY
                    val userX = deviceX * invScale
                    val userY = deviceY * invScale
                    val userW = mask.width * invScale
                    val userH = mask.height * invScale
                    if (clipRect != null) {
                        if (userX + userW <= clipRect.minX ||
                            userY + userH <= clipRect.minY ||
                            userX >= clipRect.maxX ||
                            userY >= clipRect.maxY
                        ) {
                            continue
                        }
                    } else if (currentClip != null && !currentClip.intersects(userX, userY, userW, userH)) {
                        continue
                    }
                    blit.setTransform(invScale, 0.0, 0.0, invScale, userX, userY)
                    halo.drawImage(mask.image, blit, null)
                }
            }
        } finally {
            halo.dispose()
        }
    }

    private fun blitDirect1to1(
        g: Graphics2D,
        baseTx: AffineTransform,
        glyphs: GlyphVector,
        numGlyphs: Int,
        codes: IntArray,
        positions: FloatArray,
        glyphFont: Font,
        x: Float,
        y: Float,
        haloRgb: Int,
        tier: BladeRunnerPalette.GlowTier,
        scale: Float,
        hasGlyphTransforms: Boolean,
    ) {
        val tx = baseTx.translateX
        val ty = baseTx.translateY
        val clipRect = g.clip as? Rectangle2D
        val devClipMinX = if (clipRect != null) clipRect.minX * scale + tx else Double.NEGATIVE_INFINITY
        val devClipMinY = if (clipRect != null) clipRect.minY * scale + ty else Double.NEGATIVE_INFINITY
        val devClipMaxX = if (clipRect != null) clipRect.maxX * scale + tx else Double.POSITIVE_INFINITY
        val devClipMaxY = if (clipRect != null) clipRect.maxY * scale + ty else Double.POSITIVE_INFINITY

        g.transform = IDENTITY_TX

        // Single-blit token-run cache: collapses N overlapping glyph halos into 1 SrcOver blit.
        if (!hasGlyphTransforms && numGlyphs >= 2) {
            val runMask = atlas.getOrRenderRun(glyphs, numGlyphs, codes, positions, glyphFont, haloRgb, tier, scale)
            if (runMask !== GlyphGlowAtlas.RUN_TOO_LARGE) {
                if (runMask == null) return
                val dx = ((x.toDouble() + positions[0]) * scale + tx).roundToInt() + runMask.offsetX
                val dy = ((y.toDouble() + positions[1]) * scale + ty).roundToInt() + runMask.offsetY
                if (clipRect == null ||
                    (dx + runMask.width > devClipMinX && dy + runMask.height > devClipMinY && dx < devClipMaxX && dy < devClipMaxY)
                ) {
                    g.drawImage(runMask.image, dx, dy, null)
                }
                return
            }
        }

        val baseX = x.toDouble()
        val baseY = y.toDouble()
        val padDev = ceil(glyphFont.size2D * scale * tier.outerR * 3.0) + glyphFont.size2D * scale * 4.0
        for (i in 0 until numGlyphs) {
            val posIdx = i shl 1
            val posX = positions[posIdx]
            val posY = positions[posIdx + 1]
            val gxDev = ((baseX + posX) * scale + tx).roundToInt()
            if (clipRect != null && (gxDev + padDev <= devClipMinX || gxDev - padDev >= devClipMaxX)) {
                continue
            }
            val glyphTx = if (hasGlyphTransforms) glyphs.getGlyphTransform(i) else null
            val mask = atlas.getOrRenderGlyph(
                glyphs, i, posX, posY, codes[i], glyphFont, haloRgb, tier, scale, glyphTx,
            ) ?: continue
            val dx = gxDev + mask.offsetX
            val dy = ((baseY + posY) * scale + ty).roundToInt() + mask.offsetY
            if (clipRect != null &&
                (dx + mask.width <= devClipMinX || dy + mask.height <= devClipMinY || dx >= devClipMaxX || dy >= devClipMaxY)
            ) {
                continue
            }
            g.drawImage(mask.image, dx, dy, null)
        }
    }

    private fun relaxHaloClip(halo: Graphics2D, haloTx: AffineTransform, padUserPx: Float) {
        if (haloClip === componentClip) return
        val layout = componentClip ?: return
        val rawClip = halo.clip ?: return
        val current = deviceClip(rawClip, haloTx)

        if (current is Rectangle2D && layout is Rectangle2D && rawClip is Rectangle2D && isAxisAlignedPositiveScale(haloTx)) {
            if (current != layout || rawClip.isEmpty) return
            val pad = ceil(padUserPx).toDouble()
            val sx = haloTx.scaleX
            val sy = haloTx.scaleY
            val tx = haloTx.translateX
            val ty = haloTx.translateY

            var devMinX = (rawClip.minX - pad) * sx + tx
            var devMinY = (rawClip.minY - pad) * sy + ty
            var devMaxX = (rawClip.maxX + pad) * sx + tx
            var devMaxY = (rawClip.maxY + pad) * sy + ty

            val parent = haloClip
            if (parent is Rectangle2D) {
                if (parent.minX > devMinX) devMinX = parent.minX
                if (parent.minY > devMinY) devMinY = parent.minY
                if (parent.maxX < devMaxX) devMaxX = parent.maxX
                if (parent.maxY < devMaxY) devMaxY = parent.maxY
            } else if (parent != null) {
                // Fall through to general Area path below for non-rectangular parent clip.
                val inflated = rawClip.bounds
                if (inflated.isEmpty) return
                val ip = ceil(padUserPx).toInt()
                inflated.grow(ip, ip)
                val allowed = Area(haloTx.createTransformedShape(inflated))
                allowed.intersect(Area(parent))
                halo.transform = IDENTITY_TX
                halo.clip = allowed
                halo.transform = haloTx
                return
            }
            val uW = (devMaxX - devMinX) / sx
            val uH = (devMaxY - devMinY) / sy
            if (uW <= 0.0 || uH <= 0.0) return
            halo.clip = Rectangle2D.Double((devMinX - tx) / sx, (devMinY - ty) / sy, uW, uH)
            return
        }

        val unchanged = if (current is Rectangle2D && layout is Rectangle2D) {
            current == layout
        } else {
            Area(current).also { it.exclusiveOr(Area(layout)) }.isEmpty
        }
        if (!unchanged) return

        val inflated = rawClip.bounds
        if (inflated.isEmpty) return
        val pad = ceil(padUserPx).toInt()
        inflated.grow(pad, pad)
        val allowed = Area(haloTx.createTransformedShape(inflated))
        haloClip?.let { allowed.intersect(Area(it)) }
        halo.transform = IDENTITY_TX
        halo.clip = allowed
        halo.transform = haloTx
    }

    companion object {
        private val IDENTITY_TX = AffineTransform()
        // Plain ThreadLocal storing only JDK-loaded arrays/AffineTransform so AWT-EventQueue-0
        // never strongly retains a PluginClassLoader-loaded value across dynamic unload.
        // Slots: [0]=IntArray(codes), [1]=FloatArray(positions), [2]=AffineTransform(blit)
        private val glyphScratch = ThreadLocal<Array<Any?>>()

        @JvmStatic
        internal fun clearThreadScratch() {
            glyphScratch.remove()
        }

        private val DEFAULT_WIDE_GAMUT: (GraphicsConfiguration?, GraphicsConfiguration?) -> Boolean =
            { deviceConfig, componentConfig ->
                if (DisplayP3ColorMapper.isSupportedPlatform) {
                    MacDisplayGamutDetector.isWideGamut(deviceConfig, componentConfig)
                } else {
                    false
                }
            }

        private const val EDITOR_BG_ARGB: Int = 0xFF141A28.toInt()
        private const val CARET_ROW_ARGB: Int = 0xFF1B2335.toInt()
        private const val DIFF_INSERTED_ARGB: Int = 0xFF16313A.toInt()
        private const val DIFF_CONFLICT_ARGB: Int = 0xFF4B1532.toInt()
        private const val DIFF_DELETED_ARGB: Int = 0xFF34172E.toInt()
        private const val NOT_TOP_FRAME_ARGB: Int = 0xFF162238.toInt()
        private const val READONLY_BG_ARGB: Int = 0xFF101520.toInt()
        private const val DIFF_MODIFIED_ARGB: Int = 0xFF302D2B.toInt()
        private val SEAMLESS_EDITOR_BG_P3: Color = Color(0x15, 0x1A, 0x27)
        private val SEAMLESS_CARET_ROW_P3: Color = Color(0x1D, 0x23, 0x34)
        private val SEAMLESS_DIFF_INSERTED_P3: Color = Color(0x1D, 0x30, 0x39)
        private val SEAMLESS_DIFF_CONFLICT_P3: Color = Color(0x45, 0x19, 0x31)
        private val SEAMLESS_DIFF_DELETED_P3: Color = Color(0x30, 0x18, 0x2D)
        private val SEAMLESS_NOT_TOP_FRAME_P3: Color = Color(0x19, 0x22, 0x36)
        private val SEAMLESS_READONLY_BG_P3: Color = Color(0x11, 0x15, 0x1F)
        private val SEAMLESS_DIFF_MODIFIED_P3: Color = Color(0x2F, 0x2D, 0x2B)

        private const val NON_AXIS_ALIGNED_MASK: Int =
            AffineTransform.TYPE_GENERAL_ROTATION or
                AffineTransform.TYPE_QUADRANT_ROTATION or
                AffineTransform.TYPE_GENERAL_TRANSFORM

        @JvmStatic
        private fun isAxisAlignedPositiveScale(tx: AffineTransform): Boolean =
            (tx.type and NON_AXIS_ALIGNED_MASK) == 0 && tx.scaleX > 0.0 && tx.scaleY > 0.0

        /**
         * Wraps [graphics] with a [BladeRunnerGlowGraphics2D] scoped to [target],
         * retargeting in place without double-wrapping if an outer [BladeRunnerGlowGraphics2D] is present.
         * Returns the raw unwrapped [Graphics2D] for [GlowTarget.UI] so IDE chrome pays zero wrapper cost.
         */
        @JvmStatic
        fun wrapOrRetarget(
            graphics: Graphics2D,
            atlas: GlyphGlowAtlas,
            settings: () -> BladeRunnerSettings.State,
            isActive: () -> Boolean,
            target: GlowTarget,
            isSchemeActive: () -> Boolean = isActive,
            componentConfig: GraphicsConfiguration? = null,
            isWideGamut: (GraphicsConfiguration?, GraphicsConfiguration?) -> Boolean =
                DEFAULT_WIDE_GAMUT,
            isNativeP3: Boolean = false,
        ): Graphics2D {
            val existing = find(graphics)
            if (target == GlowTarget.UI) {
                return existing?.myDelegate ?: graphics
            }
            if (existing != null) {
                val resolvedConfig = componentConfig ?: existing.componentConfig
                if (existing.target == target &&
                    existing.componentConfig === resolvedConfig &&
                    existing.isNativeP3 == isNativeP3
                ) {
                    return graphics
                }
                return BladeRunnerGlowGraphics2D(
                    graphics = existing.myDelegate,
                    atlas = atlas,
                    settings = settings,
                    isActive = isActive,
                    target = target,
                    isSchemeActive = isSchemeActive,
                    componentConfig = resolvedConfig,
                    isWideGamut = isWideGamut,
                    isNativeP3 = isNativeP3,
                    haloClip = existing.haloClip,
                    componentClip = existing.componentClip,
                )
            }
            return BladeRunnerGlowGraphics2D(
                graphics = graphics,
                atlas = atlas,
                settings = settings,
                isActive = isActive,
                target = target,
                isSchemeActive = isSchemeActive,
                componentConfig = componentConfig,
                isWideGamut = isWideGamut,
                isNativeP3 = isNativeP3,
            )
        }

        @JvmStatic
        fun find(graphics: Graphics?): BladeRunnerGlowGraphics2D? {
            var current: Graphics? = graphics
            while (current != null) {
                if (current is BladeRunnerGlowGraphics2D) return current
                current = (current as? Graphics2DDelegate)?.delegate
            }
            return null
        }

        @JvmStatic
        private fun deviceClip(g: Graphics2D): Shape? {
            val clip = g.clip ?: return null
            return deviceClip(clip, g.transform)
        }

        @JvmStatic
        private fun deviceClip(clip: Shape, tx: AffineTransform): Shape {
            if (clip is Rectangle2D && isAxisAlignedPositiveScale(tx)) {
                val sx = tx.scaleX
                val sy = tx.scaleY
                return Rectangle2D.Double(
                    clip.minX * sx + tx.translateX,
                    clip.minY * sy + tx.translateY,
                    clip.width * sx,
                    clip.height * sy,
                )
            }
            return tx.createTransformedShape(clip)
        }
    }
}
