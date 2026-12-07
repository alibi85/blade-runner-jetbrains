package io.github.alibi85.bladerunner.render

import java.awt.Color
import java.io.File
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Compensates Blade Runner syntax colors for macOS wide-gamut Display P3 screens.
 *
 * JetBrains Runtime (JBR) paints editor layers into an 8-bit sRGB Metal backing store
 * that macOS ColorSync maps inward from sRGB into Display P3, visibly muting saturated
 * Blade Runner accents (e.g. `#55A2FF` shifts to `#68A0F8`, `#72E7CC` shifts to `#90E4CD`).
 *
 * Pre-converting canonical Blade Runner accent RGB values through linear `Display P3 -> sRGB`
 * restores Display P3 neon saturation matching Zed and VS Code while keeping `blade-runner.xml`
 * 100% canonical and leaving Linux, Windows, and non-Blade-Runner themes untouched.
 *
 * For colors whose converted linear sRGB channel exceeds `1.0` (e.g. `#FF83A8`, `#FF876D`,
 * `#FF5266`, `#FFD088`, `#55A2FF`), all three linear channels are scaled down uniformly by
 * `1 / max(r, g, b)` instead of per-channel clamping so hue and saturation stay faithful
 * without washing out toward white.
 */
object DisplayP3ColorMapper {

    private const val MAC_P3_ICC_PATH = "/System/Library/ColorSync/Profiles/Display P3.icc"

    // Exact D65 linear Display P3 -> linear sRGB matrix (SMPTE RP 431-2 / CSS Color 4)
    private const val M00 = 1.2249401762805588
    private const val M01 = -0.2249401762805588
    private const val M02 = 0.0
    private const val M10 = -0.04205695470968816
    private const val M11 = 1.0420569547096882
    private const val M12 = 0.0
    private const val M20 = -0.019637554590334473
    private const val M21 = -0.07863604555063241
    private const val M22 = 1.0982736001409669

    private const val SLOT_COUNT = 128
    private const val SLOT_MASK = SLOT_COUNT - 1
    private const val EMPTY_KEY = -1

    private val COMPENSATED_RGBS: IntArray = intArrayOf(
        // Widest
        0x72E7CC, 0x34BA9A, 0x1DB6BD, 0x20C8B0,
        // Strong
        0xFF83A8, 0xFF876D, 0xFF5266, 0xEB4614, 0xFF0040, 0xFF2870, 0xF2245C,
        // Balanced
        0xFFD088, 0xF0B040,
        // Subtle
        0xFEF998,
        // Shimmer
        0x55A2FF,
        // Crisp chromatic accents (properties, strings, link text, ANSI blue / bright blue / bright cyan)
        0xAEE6FC, 0xFCEEA8, 0xFF6090, 0x3878D0, 0x62C8FF, 0x84F9FC,
        // Linear-light-compensated halo shadow colors (matching BladeRunnerPalette.shadowRgbFor)
        0x65FFBC, 0x2CFFA2, 0x1AFFE8, 0x1AFFB5,
        0xFF627B, 0xFF664A, 0xFF3745, 0xFF3123, 0xFF1530, 0xFF1F4C, 0xFF1D40,
        0xFFB85F, 0xFF9D31,
        0xFFEB6D,
        0x4299FF,
    )

    val isSupportedPlatform: Boolean by lazy {
        val os = System.getProperty("os.name", "").lowercase()
        os.contains("mac") && File(MAC_P3_ICC_PATH).isFile
    }

    private class LookupTable(
        val keys: IntArray,
        val colors: Array<Color?>,
        val rgbs: IntArray,
    ) {
        fun findSlot(rgb24: Int): Int {
            var idx = ((rgb24 * -1640531527) ushr 25) and SLOT_MASK
            while (true) {
                val k = keys[idx]
                if (k == rgb24) return idx
                if (k == EMPTY_KEY) return -1
                idx = (idx + 1) and SLOT_MASK
            }
        }
    }

    private val table: LookupTable? by lazy {
        if (!isSupportedPlatform) return@lazy null
        val keys = IntArray(SLOT_COUNT) { EMPTY_KEY }
        val colors = arrayOfNulls<Color>(SLOT_COUNT)
        val rgbs = IntArray(SLOT_COUNT)
        for (rgb in COMPENSATED_RGBS) {
            val mapped = mapDisplayP3ToSrgbHuePreserving(rgb)
            var idx = ((rgb * -1640531527) ushr 25) and SLOT_MASK
            while (keys[idx] != EMPTY_KEY && keys[idx] != rgb) {
                idx = (idx + 1) and SLOT_MASK
            }
            keys[idx] = rgb
            colors[idx] = mapped
            rgbs[idx] = mapped.rgb and 0xFFFFFF
        }
        LookupTable(keys, colors, rgbs)
    }

    internal fun mapDisplayP3ToSrgbHuePreserving(rgb: Int): Color {
        val lr = srgbToLinear(((rgb ushr 16) and 0xFF) / 255.0)
        val lg = srgbToLinear(((rgb ushr 8) and 0xFF) / 255.0)
        val lb = srgbToLinear((rgb and 0xFF) / 255.0)

        var sr = (M00 * lr + M01 * lg + M02 * lb).coerceAtLeast(0.0)
        var sg = (M10 * lr + M11 * lg + M12 * lb).coerceAtLeast(0.0)
        var sb = (M20 * lr + M21 * lg + M22 * lb).coerceAtLeast(0.0)

        val peak = maxOf(sr, sg, sb)
        if (peak > 1.0) {
            sr /= peak
            sg /= peak
            sb /= peak
        }

        return Color(
            (linearToSrgb(sr) * 255.0).roundToInt().coerceIn(0, 255),
            (linearToSrgb(sg) * 255.0).roundToInt().coerceIn(0, 255),
            (linearToSrgb(sb) * 255.0).roundToInt().coerceIn(0, 255),
        )
    }

    private fun srgbToLinear(c: Double): Double =
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun linearToSrgb(c: Double): Double =
        if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1.0 / 2.4) - 0.055

    /**
     * Returns the Display P3-compensated sRGB [Color] preserving [color]'s alpha channel,
     * or [color] unchanged if not a mapped Blade Runner syntax accent or if Display P3 ICC
     * is unavailable on this platform.
     */
    fun compensate(color: Color): Color {
        val t = table ?: return color
        val argb = color.rgb
        val slot = t.findSlot(argb and 0xFFFFFF)
        if (slot < 0) return color
        val mapped = t.colors[slot] ?: return color
        val alpha = (argb ushr 24) and 0xFF
        return if (alpha == 255) {
            mapped
        } else {
            Color(mapped.red, mapped.green, mapped.blue, alpha)
        }
    }

    /**
     * Unboxed fast-path returning the Display P3-compensated 24-bit sRGB integer for [argb],
     * or `argb and 0xFFFFFF` unchanged if unmapped or unsupported.
     */
    fun compensateRgb(argb: Int): Int {
        val rgb24 = argb and 0xFFFFFF
        val t = table ?: return rgb24
        val slot = t.findSlot(rgb24)
        return if (slot >= 0) t.rgbs[slot] else rgb24
    }
}
