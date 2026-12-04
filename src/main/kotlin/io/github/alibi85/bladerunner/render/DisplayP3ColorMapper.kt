package io.github.alibi85.bladerunner.render

import java.awt.Color
import java.awt.color.ICC_ColorSpace
import java.awt.color.ICC_Profile
import java.io.File
import kotlin.math.roundToInt

/**
 * Compensates Blade Runner syntax colors for macOS wide-gamut Display P3 screens.
 *
 * JetBrains Runtime (JBR) paints editor layers into an 8-bit sRGB Metal backing store
 * that macOS ColorSync maps inward from sRGB into Display P3, visibly muting saturated
 * Blade Runner accents (e.g. `#55A2FF` shifts to `#68A0F8`, `#72E7CC` shifts to `#90E4CD`).
 *
 * Pre-converting canonical Blade Runner accent RGB values through `Display P3 -> sRGB`
 * restores exact on-screen Display P3 neon saturation matching Zed and VS Code while keeping
 * `blade-runner.xml` 100% canonical and leaving Linux, Windows, and non-Blade-Runner themes
 * completely untouched.
 */
object DisplayP3ColorMapper {

    private const val MAC_P3_ICC_PATH = "/System/Library/ColorSync/Profiles/Display P3.icc"

    private val COMPENSATED_RGBS: IntArray = intArrayOf(
        // Widest
        0x72E7CC, 0x34BA9A, 0x20C8D0, 0x20C8B0,
        // Strong
        0xFF83A8, 0xFF876D, 0xFF5266, 0xEB4614, 0xFF0040, 0xFF2870, 0xF2245C, 0xFF6488, 0xFF88B4,
        // Balanced
        0xFFD088, 0xF0B040,
        // Subtle
        0xFEF998,
        // Shimmer
        0x55A2FF,
        // Crisp chromatic accents (properties & strings)
        0xAEE6FC, 0xFCEEA8,
    )

    val isSupportedPlatform: Boolean by lazy {
        val os = System.getProperty("os.name", "").lowercase()
        os.contains("mac") && File(MAC_P3_ICC_PATH).isFile
    }

    private val table: Map<Int, Color> by lazy {
        val iccFile = File(MAC_P3_ICC_PATH)
        if (!iccFile.isFile) return@lazy emptyMap()
        val p3 = try {
            ICC_ColorSpace(ICC_Profile.getInstance(iccFile.absolutePath))
        } catch (_: Throwable) {
            return@lazy emptyMap()
        }
        val map = HashMap<Int, Color>(COMPENSATED_RGBS.size * 2)
        for (rgb in COMPENSATED_RGBS) {
            val comps = floatArrayOf(
                ((rgb ushr 16) and 0xFF) / 255f,
                ((rgb ushr 8) and 0xFF) / 255f,
                (rgb and 0xFF) / 255f,
            )
            val srgb = p3.toRGB(comps)
            val r = (srgb[0].coerceIn(0f, 1f) * 255f).roundToInt()
            val g = (srgb[1].coerceIn(0f, 1f) * 255f).roundToInt()
            val b = (srgb[2].coerceIn(0f, 1f) * 255f).roundToInt()
            map[rgb] = Color(r, g, b)
        }
        map
    }

    /**
     * Returns the Display P3-compensated sRGB [Color] preserving [color]'s alpha channel,
     * or [color] unchanged if not a mapped Blade Runner syntax accent or if Display P3 ICC
     * is unavailable on this platform.
     */
    fun compensate(color: Color): Color {
        val mapped = table[color.rgb and 0xFFFFFF] ?: return color
        return if (color.alpha == 255) {
            mapped
        } else {
            Color(mapped.red, mapped.green, mapped.blue, color.alpha)
        }
    }
}
