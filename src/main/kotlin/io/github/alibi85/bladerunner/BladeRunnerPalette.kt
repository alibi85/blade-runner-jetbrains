package io.github.alibi85.bladerunner

/**
 * Canonical Blade Runner palette and 5-tier selective optical glow table.
 *
 * Parameters mirror the calibrated optical tiers in `blade-runner-vscode` (`GLOW_TIERS` /
 * `shadowHex`), `meslo-glow`, and `blade-runner.nvim`: each glowing glyph renders
 * `halo = clamp(blur(core, ppem * outerR) * outerGain, 0, 1) * (1 - clamp(blur(core, ppem * moatR) * moatK, 0, 1))`
 * tinted with a linear-light-compensated shadow color (`shadowRgbFor`) directly behind the native
 * crisp glyph so gamma-encoded sRGB `SrcOver` compositing over `#141A28` stays vivid instead of
 * washing out toward gray. Non-accent tokens (identifiers `#E8EEF5`, properties `#AEE6FC`,
 * strings `#FCEEA8`, comments `#606870`, delimiters `#8090A0`) intentionally map to `null` (zero glow).
 */
object BladeRunnerPalette {

    const val SCHEME_NAME: String = "Blade Runner"
    private const val USER_SCHEME_PREFIX: String = "_@user_"

    const val BG_HEX: Int = 0x141A28
    const val BG_DARK_HEX: Int = 0x101520
    const val BG_HIGHLIGHT_HEX: Int = 0x1B2335

    enum class GlowTier(
        val moatR: Float,
        val moatK: Float,
        val outerR: Float,
        val outerGain: Float,
    ) {
        /** Functions, methods, headings, tags, JSON/YAML/TOML keys, ANSI green/cyan. */
        WIDEST(moatR = 0.070f, moatK = 1.95f, outerR = 0.425f, outerGain = 2.250f),

        /** Keywords, built-ins, booleans, built-in types, numbers, diagnostics, ANSI red/magenta. */
        STRONG(moatR = 0.085f, moatK = 2.50f, outerR = 0.420f, outerGain = 2.000f),

        /** Custom types, interfaces, modules, labels, active line number, ANSI yellow. */
        BALANCED(moatR = 0.080f, moatK = 2.95f, outerR = 0.380f, outerGain = 1.550f),

        /** Italic annotations, decorators, doc tags, and CSS pseudo-selectors. */
        SUBTLE(moatR = 0.075f, moatK = 2.80f, outerR = 0.340f, outerGain = 1.180f),

        /** Operators and brackets. */
        SHIMMER(moatR = 0.060f, moatK = 1.80f, outerR = 0.220f, outerGain = 0.520f),
    }

    const val MAX_OUTER_R: Float = 0.425f

    /**
     * Returns the calibrated [GlowTier] for [argb] (and font slant [isItalic]),
     * or `null` if this token must stay sharp.
     *
     * Uses an unboxed `when` switch (`lookupswitch` bytecode) to avoid boxing [Int] on every paint call.
     */
    fun tierFor(argb: Int, isItalic: Boolean = false): GlowTier? =
        when (argb and 0xFFFFFF) {
            // Widest: teal, ANSI green, ANSI cyan, accent
            0x72E7CC, 0x34BA9A, 0x1DB6BD, 0x20C8B0 -> GlowTier.WIDEST
            // Strong: pink, coral, red, warning, error, cursor/ANSI magenta, ANSI red
            0xFF83A8, 0xFF876D, 0xFF5266, 0xEB4614, 0xFF0040, 0xFF2870, 0xF2245C -> GlowTier.STRONG
            // Balanced: gold, amber
            0xFFD088, 0xF0B040 -> GlowTier.BALANCED
            // Yellow: STRONG upright (builtins/booleans/constants), SUBTLE italic (annotations/doc tags)
            0xFEF998 -> if (isItalic) GlowTier.SUBTLE else GlowTier.STRONG
            // Shimmer: blue (operators, brackets)
            0x55A2FF -> GlowTier.SHIMMER
            else -> null
        }

    /**
     * Returns the linear-light-compensated 24-bit halo RGB matching `blade-runner-vscode`'s
     * `shadowHex` table (counteracting gamma-encoded sRGB `SrcOver` chroma wash-out over `#141A28`),
     * or `argb and 0xFFFFFF` unchanged if unmapped.
     */
    fun shadowRgbFor(argb: Int): Int {
        val rgb = argb and 0xFFFFFF
        return when (rgb) {
            // Widest
            0x72E7CC -> 0x65FFBC // teal
            0x34BA9A -> 0x2CFFA2 // green
            0x1DB6BD -> 0x1AFFE8 // cyan
            0x20C8B0 -> 0x1AFFB5 // accent
            // Strong
            0xFF83A8 -> 0xFF627B // pink
            0xFF876D -> 0xFF664A // coral
            0xFF5266 -> 0xFF3745 // red
            0xEB4614 -> 0xFF3123 // warning
            0xFF0040 -> 0xFF1530 // error
            0xFF2870 -> 0xFF1F4C // cursor / ANSI magenta
            0xF2245C -> 0xFF1D40 // ANSI red
            // Balanced
            0xFFD088 -> 0xFFB85F // gold
            0xF0B040 -> 0xFF9D31 // amber
            // Yellow (STRONG upright / SUBTLE italic)
            0xFEF998 -> 0xFFEB6D
            // Shimmer
            0x55A2FF -> 0x4299FF // blue
            else -> rgb
        }
    }

    /** Returns true if [schemeName] is the bundled Blade Runner scheme or a user-customized copy of it. */
    fun isBladeRunnerScheme(schemeName: String?): Boolean {
        if (schemeName.isNullOrEmpty()) return false
        val normalized = schemeName.removePrefix(USER_SCHEME_PREFIX)
        return normalized.equals(SCHEME_NAME, ignoreCase = true) ||
            normalized.startsWith("$SCHEME_NAME ", ignoreCase = true)
    }
}
