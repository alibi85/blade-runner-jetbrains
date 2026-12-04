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
 *
 * Non-accent colors (variables `#E8EEF5`, properties `#AEE6FC`, strings `#FCEEA8`,
 * comments `#606870`, delimiters `#8090A0`) short-circuit before any `TextLayout`
 * allocation and pass straight through to the delegate.
 */
class BladeRunnerGlowGraphics2D(
    graphics: Graphics2D,
    private val atlas: GlyphGlowAtlas,
    private val settings: () -> BladeRunnerSettings.State,
    private val isActive: () -> Boolean,
    val target: GlowTarget,
    private val isSchemeActive: () -> Boolean = isActive,
    private val componentConfig: GraphicsConfiguration? = null,
    private val isWideGamut: (GraphicsConfiguration?, GraphicsConfiguration?) -> Boolean =
        MacDisplayGamutDetector::isWideGamut,
) : Graphics2DDelegate(graphics) {

    private var haloClip: Shape? = deviceClip(graphics)
    private var componentClip: Shape? = haloClip

    private fun isTargetEnabled(state: BladeRunnerSettings.State): Boolean =
        state.enabled && isActive() && target != GlowTarget.UI

    private fun currentGlowingTier(targetFont: Font? = font): BladeRunnerPalette.GlowTier? {
        val color = paint as? Color ?: return null
        if (color.alpha == 0) return null
        return BladeRunnerPalette.tierFor(color.rgb, isItalic = targetFont?.isItalic == true)
    }

    private fun compensatedPaintOrNull(): Color? {
        if (target == GlowTarget.UI || !DisplayP3ColorMapper.isSupportedPlatform || !isSchemeActive()) return null
        if (!isWideGamut(myDelegate.deviceConfiguration, componentConfig)) return null
        val color = paint as? Color ?: return null
        if (color.alpha == 0) return null
        val mapped = DisplayP3ColorMapper.compensate(color)
        return if (mapped === color) null else mapped
    }

    private inline fun withCompensatedPaint(draw: () -> Unit) {
        val mapped = compensatedPaintOrNull()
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
        ).also { child ->
            child.haloClip = haloClip
            child.componentClip = componentClip
        }

    override fun create(x: Int, y: Int, width: Int, height: Int): Graphics {
        val child = create() as BladeRunnerGlowGraphics2D
        child.haloClip = deviceClip(myDelegate)
        child.translate(x, y)
        child.clipRect(0, 0, width, height)
        child.componentClip = deviceClip(child)
        return child
    }

    override fun drawString(str: String, x: Int, y: Int) = drawString(str, x.toFloat(), y.toFloat())

    override fun drawString(str: String, x: Float, y: Float) {
        val state = settings()
        if (str.isEmpty() || !isTargetEnabled(state) || currentGlowingTier() == null) {
            withCompensatedPaint { myDelegate.drawString(str, x, y) }
            return
        }
        TextLayout(str, font, fontRenderContext).draw(this, x, y)
    }

    override fun drawString(iterator: AttributedCharacterIterator, x: Int, y: Int) =
        drawString(iterator, x.toFloat(), y.toFloat())

    override fun drawString(iterator: AttributedCharacterIterator, x: Float, y: Float) {
        val state = settings()
        if (iterator.beginIndex == iterator.endIndex || !isTargetEnabled(state)) {
            withCompensatedPaint { myDelegate.drawString(iterator, x, y) }
            return
        }
        TextLayout(iterator, fontRenderContext).draw(this, x, y)
    }

    override fun drawChars(data: CharArray, offset: Int, length: Int, x: Int, y: Int) {
        val state = settings()
        if (length <= 0 || !isTargetEnabled(state) || currentGlowingTier() == null) {
            withCompensatedPaint { myDelegate.drawChars(data, offset, length, x, y) }
            return
        }
        drawString(String(data, offset, length), x.toFloat(), y.toFloat())
    }

    override fun drawBytes(data: ByteArray, offset: Int, length: Int, x: Int, y: Int) {
        val state = settings()
        if (length <= 0 || !isTargetEnabled(state) || currentGlowingTier() == null) {
            withCompensatedPaint { myDelegate.drawBytes(data, offset, length, x, y) }
            return
        }
        drawString(String(data, offset, length, Charsets.ISO_8859_1), x.toFloat(), y.toFloat())
    }

    override fun drawGlyphVector(g: GlyphVector, x: Float, y: Float) {
        val state = settings()
        if (isTargetEnabled(state)) {
            val tier = currentGlowingTier(g.font)
            if (tier != null) {
                paintSelectiveHalo(g, x, y, tier)
            }
        }
        withCompensatedPaint { myDelegate.drawGlyphVector(g, x, y) }
    }

    private fun paintSelectiveHalo(
        glyphs: GlyphVector,
        x: Float,
        y: Float,
        tier: BladeRunnerPalette.GlowTier,
    ) {
        val foreground = paint as? Color ?: return
        val alpha = composite as? AlphaComposite ?: return
        if (alpha.rule != AlphaComposite.SRC_OVER || alpha.alpha <= 0f || foreground.alpha == 0) return

        val scale = DeviceScale.of(myDelegate)
        val glyphFont = glyphs.font
        val padUserPx = ceil(glyphFont.size2D * tier.outerR * 3.0).toFloat() + 1f

        val halo = myDelegate.create() as Graphics2D
        try {
            relaxHaloClip(halo, padUserPx)
            val combinedAlpha = (alpha.alpha * (foreground.alpha / 255f)).coerceIn(0f, 1f)
            halo.composite = alpha.derive(combinedAlpha)
            halo.setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR,
            )

            val blit = AffineTransform()
            val currentClip = halo.clip
            for (i in 0 until glyphs.numGlyphs) {
                val visual = glyphs.getGlyphVisualBounds(i).bounds2D
                if (visual.isEmpty) continue

                if (currentClip != null && !currentClip.intersects(
                        visual.x + x - padUserPx,
                        visual.y + y - padUserPx,
                        visual.width + 2.0 * padUserPx,
                        visual.height + 2.0 * padUserPx,
                    )
                ) {
                    continue
                }

                val position = glyphs.getGlyphPosition(i)
                val mask = atlas.getOrRender(
                    glyphCode = glyphs.getGlyphCode(i),
                    font = glyphFont,
                    rgb = (compensatedPaintOrNull() ?: foreground).rgb,
                    tier = tier,
                    sysScale = scale,
                    intensityPercent = 100,
                    spreadPercent = 100,
                    glyphTransform = glyphs.getGlyphTransform(i),
                ) {
                    glyphs.getGlyphOutline(i, -position.x.toFloat(), -position.y.toFloat())
                } ?: continue

                val deviceX = ((x + position.x) * scale).roundToInt() + mask.offsetX
                val deviceY = ((y + position.y) * scale).roundToInt() + mask.offsetY
                blit.setTransform(
                    1.0 / scale,
                    0.0,
                    0.0,
                    1.0 / scale,
                    deviceX / scale.toDouble(),
                    deviceY / scale.toDouble(),
                )
                halo.drawImage(mask.image, blit, null)
            }
        } finally {
            halo.dispose()
        }
    }

    private fun relaxHaloClip(halo: Graphics2D, padUserPx: Float) {
        if (haloClip === componentClip) return
        val current = deviceClip(halo) ?: return
        val layout = componentClip ?: return
        val unchanged = if (current is Rectangle2D && layout is Rectangle2D) {
            current == layout
        } else {
            Area(current).also { it.exclusiveOr(Area(layout)) }.isEmpty
        }
        if (!unchanged) return

        val inflated = halo.clip?.bounds ?: return
        if (inflated.isEmpty) return
        val pad = ceil(padUserPx).toInt()
        inflated.grow(pad, pad)
        val saved = halo.transform
        val allowed = Area(saved.createTransformedShape(inflated))
        haloClip?.let { allowed.intersect(Area(it)) }
        halo.transform = AffineTransform()
        halo.clip = allowed
        halo.transform = saved
    }

    companion object {
        /**
         * Wraps [graphics] with a [BladeRunnerGlowGraphics2D] scoped to [target],
         * retargeting in place without double-wrapping if an outer [BladeRunnerGlowGraphics2D] is present.
         */
        fun wrapOrRetarget(
            graphics: Graphics2D,
            atlas: GlyphGlowAtlas,
            settings: () -> BladeRunnerSettings.State,
            isActive: () -> Boolean,
            target: GlowTarget,
            isSchemeActive: () -> Boolean = isActive,
            componentConfig: GraphicsConfiguration? = null,
            isWideGamut: (GraphicsConfiguration?, GraphicsConfiguration?) -> Boolean =
                MacDisplayGamutDetector::isWideGamut,
        ): Graphics2D {
            val existing = find(graphics)
            if (existing != null) {
                val resolvedConfig = componentConfig ?: existing.componentConfig
                if (existing.target == target && existing.componentConfig === resolvedConfig) {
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
                ).also { retargeted ->
                    retargeted.haloClip = existing.haloClip
                    retargeted.componentClip = existing.componentClip
                }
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
            )
        }

        fun find(graphics: Graphics?): BladeRunnerGlowGraphics2D? {
            var current: Graphics? = graphics
            while (current != null) {
                if (current is BladeRunnerGlowGraphics2D) return current
                current = (current as? Graphics2DDelegate)?.delegate
            }
            return null
        }

        private fun deviceClip(g: Graphics2D): Shape? {
            val clip = g.clip ?: return null
            return g.transform.createTransformedShape(clip)
        }
    }
}
