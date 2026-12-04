package io.github.alibi85.bladerunner

/**
 * Canonical Blade Runner palette and 5-tier selective optical glow table.
 *
 * Parameters mirror the calibrated optical tiers in `meslo-glow` and `blade-runner.nvim`:
 * each glowing glyph renders `halo = clamp(blur(core, ppem * outerR) * outerGain, 0, 1) * (1 - clamp(blur(core, ppem * moatR) * moatK, 0, 1))`
 * directly behind the native crisp glyph. Non-accent tokens (identifiers `#E8EEF5`, properties `#AEE6FC`,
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
        WIDEST(moatR = 0.070f, moatK = 1.95f, outerR = 0.500f, outerGain = 1.650f),

        /** Keywords, built-ins, booleans, built-in types, numbers, diagnostics, ANSI red/magenta. */
        STRONG(moatR = 0.085f, moatK = 2.50f, outerR = 0.460f, outerGain = 1.150f),

        /** Custom types, interfaces, modules, labels, active line number, ANSI yellow. */
        BALANCED(moatR = 0.080f, moatK = 2.95f, outerR = 0.420f, outerGain = 0.950f),

        /** Italic annotations, decorators, doc tags, and CSS pseudo-selectors. */
        SUBTLE(moatR = 0.075f, moatK = 2.80f, outerR = 0.380f, outerGain = 0.760f),

        /** Operators and brackets. */
        SHIMMER(moatR = 0.060f, moatK = 1.80f, outerR = 0.240f, outerGain = 0.360f),
    }

    const val MAX_OUTER_R: Float = 0.500f

    private val glowTiersByRgb: Map<Int, GlowTier> = mapOf(
        // Widest
        0x72E7CC to GlowTier.WIDEST, // teal: functions, methods, headings, tags, keys
        0x34BA9A to GlowTier.WIDEST, // ANSI green
        0x20C8D0 to GlowTier.WIDEST, // ANSI cyan
        0x20C8B0 to GlowTier.WIDEST, // accent / link destination / git added

        // Strong
        0xFF83A8 to GlowTier.STRONG, // pink: keywords
        0xFF876D to GlowTier.STRONG, // coral: built-in types, markdown bold
        0xFF5266 to GlowTier.STRONG, // red: numbers, markdown italic, special vars
        0xEB4614 to GlowTier.STRONG, // warning
        0xFF0040 to GlowTier.STRONG, // error
        0xFF2870 to GlowTier.STRONG, // cursor / ANSI magenta
        0xF2245C to GlowTier.STRONG, // ANSI red
        0xFF6488 to GlowTier.STRONG, // ANSI bright red
        0xFF88B4 to GlowTier.STRONG, // ANSI bright magenta

        // Balanced
        0xFFD088 to GlowTier.BALANCED, // gold: types, interfaces, modules, labels
        0xF0B040 to GlowTier.BALANCED, // amber: active line number, ANSI yellow

        // Yellow — upright builtins/booleans/constants are STRONG (matching Zed 475);
        // italic annotations/decorators/doc tags resolve to SUBTLE (465) in tierFor().
        0xFEF998 to GlowTier.STRONG,

        // Shimmer
        0x55A2FF to GlowTier.SHIMMER, // blue: operators, brackets
    )

    private const val YELLOW_HEX: Int = 0xFEF998

    /**
     * Returns the calibrated [GlowTier] for [argb] (and font slant [isItalic]),
     * or `null` if this token must stay sharp.
     */
    fun tierFor(argb: Int, isItalic: Boolean = false): GlowTier? {
        val rgb = argb and 0xFFFFFF
        if (rgb == YELLOW_HEX && isItalic) return GlowTier.SUBTLE
        return glowTiersByRgb[rgb]
    }

    /** Returns true if [schemeName] is the bundled Blade Runner scheme or a user-customized copy of it. */
    fun isBladeRunnerScheme(schemeName: String?): Boolean {
        if (schemeName.isNullOrEmpty()) return false
        val normalized = schemeName.removePrefix(USER_SCHEME_PREFIX)
        return normalized.equals(SCHEME_NAME, ignoreCase = true) ||
            normalized.startsWith("$SCHEME_NAME ", ignoreCase = true)
    }
}
