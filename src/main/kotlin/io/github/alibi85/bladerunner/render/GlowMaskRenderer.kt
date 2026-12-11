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
    val width: Int = image.width
    val height: Int = image.height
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

    // Obsidian moat painted underneath the outer halo (matching MesloGlow v1.300).
    // Mathematical identity over #141A28 dark editor background while carving crisp
    // stroke separation on tinted diff backgrounds (#16313A added, #34172E deleted).
    private const val PAINTED_MOAT_R: Float = 0.050f
    private const val PAINTED_MOAT_K: Float = 2.25f
    private const val PAINTED_MOAT_ALPHA: Float = 0.90f
    private const val MOAT_R: Float = 20f   // 0x14 from #141A28
    private const val MOAT_G: Float = 26f   // 0x1A from #141A28
    private const val MOAT_B: Float = 40f   // 0x28 from #141A28

    // Plain ThreadLocal storing only JDK-loaded arrays/BufferedImage so AWT-EventQueue-0
    // never strongly retains a PluginClassLoader-loaded value across dynamic unload.
    // Slots: [0]=core, [1]=cloud, [2]=scratch, [3]=moat, [4]=pixels, [5]=premulLut,
    //        [6]=meta(premulRgb, covW, covH), [7]=coverage, [8]=coverageData, [9]=paintedMoat
    private const val WS_CORE = 0
    private const val WS_CLOUD = 1
    private const val WS_SCRATCH = 2
    private const val WS_MOAT = 3
    private const val WS_PIXELS = 4
    private const val WS_LUT = 5
    private const val WS_META = 6
    private const val WS_COV = 7
    private const val WS_COV_DATA = 8
    private const val WS_PAINTED_MOAT = 9

    private val threadWorkspace = ThreadLocal<Array<Any?>>()

    @JvmStatic
    internal fun clearThreadWorkspace() {
        threadWorkspace.remove()
    }

    private fun acquireWorkspace(len: Int, needMoat: Boolean): Array<Any?> {
        var ws = threadWorkspace.get()
        if (ws == null) {
            val cov = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
            ws = arrayOf(
                FloatArray(4096),
                FloatArray(4096),
                FloatArray(4096),
                FloatArray(4096),
                IntArray(4096),
                IntArray(256),
                intArrayOf(-1, 64, 64),
                cov,
                (cov.raster.dataBuffer as DataBufferInt).data,
                FloatArray(4096),
            )
            threadWorkspace.set(ws)
        }
        val core = ws[WS_CORE] as FloatArray
        if (core.size < len) {
            val cap = maxOf(len, core.size * 2)
            ws[WS_CORE] = FloatArray(cap)
            ws[WS_CLOUD] = FloatArray(cap)
            ws[WS_SCRATCH] = FloatArray(cap)
            ws[WS_PIXELS] = IntArray(cap)
        }
        if (needMoat) {
            val moat = ws[WS_MOAT] as FloatArray
            if (moat.size < len) {
                val cap = maxOf(len, moat.size * 2)
                ws[WS_MOAT] = FloatArray(cap)
                ws[WS_PAINTED_MOAT] = FloatArray(cap)
            }
        }
        return ws
    }

    private fun ensureWorkspaceCoverage(ws: Array<Any?>, w: Int, h: Int): BufferedImage {
        val meta = ws[WS_META] as IntArray
        var cw = meta[1]
        var ch = meta[2]
        if (w > cw || h > ch) {
            cw = maxOf(w, cw * 2)
            ch = maxOf(h, ch * 2)
            val cov = BufferedImage(cw, ch, BufferedImage.TYPE_INT_ARGB)
            meta[1] = cw
            meta[2] = ch
            ws[WS_COV] = cov
            ws[WS_COV_DATA] = (cov.raster.dataBuffer as DataBufferInt).data
            return cov
        }
        val data = ws[WS_COV_DATA] as IntArray
        for (y in 0 until h) {
            val row = y * cw
            data.fill(0, row, row + w)
        }
        return ws[WS_COV] as BufferedImage
    }

    private fun workspacePremulLut(ws: Array<Any?>, rgb: Int): IntArray {
        val meta = ws[WS_META] as IntArray
        val lut = ws[WS_LUT] as IntArray
        if (meta[0] != rgb) {
            fillPremulLut(rgb, lut)
            meta[0] = rgb
        }
        return lut
    }

    private fun fillPremulLut(rgb: Int, lut: IntArray) {
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        lut[0] = 0
        for (a in 1..255) {
            val af = a * INV_255
            val pr = (r * af + 0.5f).toInt()
            val pg = (g * af + 0.5f).toInt()
            val pb = (b * af + 0.5f).toInt()
            lut[a] = (a shl 24) or (pr shl 16) or (pg shl 8) or pb
        }
    }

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
        val gw = maxOf(maxX - minX, 0)
        val gh = maxOf(maxY - minY, 0)
        val w = gw + 2 * pad
        val h = gh + 2 * pad
        if (gw <= 0 || gh <= 0 || w > MAX_MASK_DIMENSION || h > MAX_MASK_DIMENSION) return null

        val offsetX = minX - pad
        val offsetY = minY - pad
        val len = w * h
        val needMoat = tier.moatK > 0f && moatSigma > 0f

        val ws = if (len <= MAX_POOLED_PIXELS && w <= MAX_POOLED_DIM && h <= MAX_POOLED_DIM) {
            acquireWorkspace(len, needMoat)
        } else {
            null
        }

        // Rasterize ONLY the tight glyph box (gw x gh), leaving the outer `pad` border untouched.
        val coverage: BufferedImage
        val covData: IntArray
        val covStride: Int
        if (ws != null) {
            coverage = ensureWorkspaceCoverage(ws, gw, gh)
            covData = ws[WS_COV_DATA] as IntArray
            covStride = (ws[WS_META] as IntArray)[1]
        } else {
            coverage = BufferedImage(gw, gh, BufferedImage.TYPE_INT_ARGB)
            covData = (coverage.raster.dataBuffer as DataBufferInt).data
            covStride = gw
        }

        val g = coverage.createGraphics()
        try {
            g.setClip(0, 0, gw, gh)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            g.translate(-minX.toDouble(), -minY.toDouble())
            g.scale(sysScale.toDouble(), sysScale.toDouble())
            g.color = Color.WHITE
            g.fill(outline)
        } finally {
            g.dispose()
        }

        val core = if (ws != null) ws[WS_CORE] as FloatArray else FloatArray(len)
        var nzMinX = w
        var nzMaxX = 0
        var nzMinY = h
        var nzMaxY = 0
        for (y in 0 until gh) {
            val srcRow = y * covStride
            val dy = y + pad
            val dstRow = dy * w + pad
            for (x in 0 until gw) {
                val a = covData[srcRow + x] ushr 24
                if (a != 0) {
                    core[dstRow + x] = a * INV_255
                    val dx = x + pad
                    if (dx < nzMinX) nzMinX = dx
                    if (dx + 1 > nzMaxX) nzMaxX = dx + 1
                    if (dy < nzMinY) nzMinY = dy
                    if (dy + 1 > nzMaxY) nzMaxY = dy + 1
                } else {
                    core[dstRow + x] = 0f
                }
            }
        }
        if (nzMinY >= nzMaxY) return null

        val cloud = if (ws != null) ws[WS_CLOUD] as FloatArray else FloatArray(len)
        val scratch = if (ws != null) ws[WS_SCRATCH] as FloatArray else FloatArray(len)
        val cXMin = maxOf(0, nzMinX - pad)
        val cXMax = minOf(w, nzMaxX + pad)
        val cYMin = maxOf(0, nzMinY - pad)
        val cYMax = minOf(h, nzMaxY + pad)
        GaussianBlur.separableBounded(
            core, cloud, scratch, w, h, outerSigma,
            nzMinX, nzMaxX, nzMinY, nzMaxY,
            zeroOutside = false,
        )

        val moatR = if (needMoat) GaussianBlur.radius(moatSigma) else 0
        val moat: FloatArray?
        val mXMin: Int
        val mXMax: Int
        val mYMin: Int
        val mYMax: Int
        if (needMoat) {
            moat = if (ws != null) ws[WS_MOAT] as FloatArray else FloatArray(len)
            mXMin = maxOf(0, nzMinX - moatR)
            mXMax = minOf(w, nzMaxX + moatR)
            mYMin = maxOf(0, nzMinY - moatR)
            mYMax = minOf(h, nzMaxY + moatR)
            GaussianBlur.separableBounded(
                core, moat, scratch, w, h, moatSigma,
                nzMinX, nzMaxX, nzMinY, nzMaxY,
                zeroOutside = false,
            )
        } else {
            moat = null
            mXMin = nzMinX
            mXMax = nzMaxX
            mYMin = nzMinY
            mYMax = nzMaxY
        }

        val paintedMoatSigma = if (needMoat) maxOf(0.4f, ppemDevicePx * PAINTED_MOAT_R * spreadScale) else 0f
        val pmR = if (needMoat) GaussianBlur.radius(paintedMoatSigma) else 0
        val paintedMoat: FloatArray?
        val pmXMin: Int
        val pmXMax: Int
        val pmYMin: Int
        val pmYMax: Int
        if (needMoat) {
            paintedMoat = if (ws != null) ws[WS_PAINTED_MOAT] as FloatArray else FloatArray(len)
            pmXMin = maxOf(0, nzMinX - pmR)
            pmXMax = minOf(w, nzMaxX + pmR)
            pmYMin = maxOf(0, nzMinY - pmR)
            pmYMax = minOf(h, nzMaxY + pmR)
            GaussianBlur.separableBounded(
                core, paintedMoat, scratch, w, h, paintedMoatSigma,
                nzMinX, nzMaxX, nzMinY, nzMaxY,
                zeroOutside = false,
            )
        } else {
            paintedMoat = null
            pmXMin = nzMinX
            pmXMax = nzMaxX
            pmYMin = nzMinY
            pmYMax = nzMaxY
        }

        val gain = tier.outerGain * intensityScale
        val moatK = tier.moatK
        val rgb24 = argb and 0xFFFFFF
        val hr = ((rgb24 ushr 16) and 0xFF).toFloat()
        val hg = ((rgb24 ushr 8) and 0xFF).toFloat()
        val hb = (rgb24 and 0xFF).toFloat()
        val lut = if (ws != null) workspacePremulLut(ws, rgb24) else IntArray(256).also { fillPremulLut(rgb24, it) }
        val pixels = if (ws != null) ws[WS_PIXELS] as IntArray else IntArray(len)

        // Combine halo OVER painted obsidian moat (#141A28) while tracking the exact non-zero output bounding box.
        // Outer pixels (aMoat == 0) take the zero-overhead premultiplied LUT path.
        var tMinX = w
        var tMaxX = 0
        var tMinY = h
        var tMaxY = 0
        for (y in cYMin until cYMax) {
            val row = y * w
            val inMoatY = y in mYMin until mYMax
            val inPmY = y in pmYMin until pmYMax
            val inCoreY = y in nzMinY until nzMaxY
            for (x in cXMin until cXMax) {
                val i = row + x
                var c = cloud[i] * gain
                if (c > 1f) c = 1f else if (c < 0f) c = 0f
                var halo = c
                if (halo > 0f && moat != null && inMoatY && x in mXMin until mXMax) {
                    val m = moat[i] * moatK
                    if (m >= 1f) {
                        halo = 0f
                    } else if (m > 0f) {
                        halo *= (1f - m)
                    }
                }
                if (halo > 0f && inCoreY && x in nzMinX until nzMaxX) {
                    val cv = core[i]
                    if (cv > 0f) halo *= (1f - cv)
                }
                val aMoat = if (paintedMoat != null && inPmY && x in pmXMin until pmXMax) {
                    val pm = paintedMoat[i] * PAINTED_MOAT_K
                    if (pm >= 1f) PAINTED_MOAT_ALPHA else if (pm > 0f) pm * PAINTED_MOAT_ALPHA else 0f
                } else {
                    0f
                }
                if (aMoat > 0f) {
                    val mContrib = aMoat * (1f - halo)
                    val aOut = halo + mContrib
                    val alphaByte = (aOut * 255f + 0.5f).toInt()
                    if (alphaByte > 0) {
                        val pa = if (alphaByte > 255) 255 else alphaByte
                        val pr = (hr * halo + MOAT_R * mContrib + 0.5f).toInt().coerceAtMost(pa)
                        val pg = (hg * halo + MOAT_G * mContrib + 0.5f).toInt().coerceAtMost(pa)
                        val pb = (hb * halo + MOAT_B * mContrib + 0.5f).toInt().coerceAtMost(pa)
                        pixels[i] = (pa shl 24) or (pr shl 16) or (pg shl 8) or pb
                        if (x < tMinX) tMinX = x
                        if (x + 1 > tMaxX) tMaxX = x + 1
                        if (y < tMinY) tMinY = y
                        if (y + 1 > tMaxY) tMaxY = y + 1
                    } else {
                        pixels[i] = 0
                    }
                } else if (halo > 0f) {
                    val alphaByte = (halo * 255f + 0.5f).toInt()
                    if (alphaByte > 0) {
                        pixels[i] = lut[if (alphaByte > 255) 255 else alphaByte]
                        if (x < tMinX) tMinX = x
                        if (x + 1 > tMaxX) tMaxX = x + 1
                        if (y < tMinY) tMinY = y
                        if (y + 1 > tMaxY) tMaxY = y + 1
                    } else {
                        pixels[i] = 0
                    }
                } else {
                    pixels[i] = 0
                }
            }
        }
        if (tMinY >= tMaxY) return null

        val tw = tMaxX - tMinX
        val th = tMaxY - tMinY
        if (tw != w || tMinX != 0 || tMinY != 0) {
            for (y in 0 until th) {
                System.arraycopy(pixels, (tMinY + y) * w + tMinX, pixels, y * tw, tw)
            }
        }

        // WritableRaster.setDataElements bulk-copies premultiplied ARGB ints while keeping
        // the BufferedImage GPU-managed (unlike touching DataBufferInt.getData()).
        val image = BufferedImage(tw, th, BufferedImage.TYPE_INT_ARGB_PRE)
        image.raster.setDataElements(0, 0, tw, th, pixels)
        return GlowMask(image, offsetX + tMinX, offsetY + tMinY)
    }
}
