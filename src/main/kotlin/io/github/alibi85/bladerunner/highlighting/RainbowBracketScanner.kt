package io.github.alibi85.bladerunner.highlighting

import com.intellij.openapi.editor.markup.TextAttributes
import java.awt.Color
import java.awt.Font

/**
 * Pure, language-agnostic bracket nesting scanner matching Blade Runner's
 * 6-level accent cycle in Zed and VS Code.
 */
object RainbowBracketScanner {

    const val MAX_DOCUMENT_LENGTH: Int = 250_000

    /** Plugin IDs of dedicated third-party Rainbow Brackets plugins that Blade Runner yields to. */
    val THIRD_PARTY_RAINBOW_PLUGIN_IDS: List<String> = listOf(
        "izhangzhihao.rainbow.brackets",
        "izhangzhihao.rainbow.brackets.lite",
    )

    val BRACKET_COLORS: List<Color> = listOf(
        Color(0x55A2FF), // depth 0: electric blue
        Color(0xFFD088), // depth 1: gold
        Color(0xFEF998), // depth 2: neon yellow
        Color(0xFF5266), // depth 3: coral red
        Color(0x72E7CC), // depth 4: teal
        Color(0xFCEEA8), // depth 5: warm cream
    )

    val UNMATCHED_COLOR: Color = Color(0xFF0040)

    private val BRACKET_ATTRIBUTES: Array<TextAttributes> = Array(BRACKET_COLORS.size) { i ->
        TextAttributes(BRACKET_COLORS[i], null, null, null, Font.PLAIN)
    }

    private val UNMATCHED_ATTRIBUTES: TextAttributes =
        TextAttributes(UNMATCHED_COLOR, null, null, null, Font.PLAIN)

    private val SKIP_TOKEN_KEYWORDS: Array<String> = arrayOf(
        "COMMENT", "STRING", "CHAR", "REGEXP", "REGEX",
        "JAVADOC", "KDOC", "DOCSTRING", "TAG_LITERAL", "HEREDOC", "CDATA",
    )

    // Positive = opener id (1:'(', 2:'[', 3:'{'), negative = matching closer (-1:')', -2:']', -3:'}').
    private val BRACKET_LUT = ByteArray(128).apply {
        this['('.code] = 1
        this['['.code] = 2
        this['{'.code] = 3
        this[')'.code] = -1
        this[']'.code] = -2
        this['}'.code] = -3
    }

    data class BracketSpan(
        val offset: Int,
        val depth: Int,
        val unmatched: Boolean = false,
    )

    private val EMPTY_PACKED_SPANS = LongArray(0)
    internal val PACKED_ATTR_TABLE: Array<TextAttributes> = Array(BRACKET_ATTRIBUTES.size + 1) { i ->
        if (i < BRACKET_ATTRIBUTES.size) BRACKET_ATTRIBUTES[i] else UNMATCHED_ATTRIBUTES
    }

    fun attributesFor(span: BracketSpan): TextAttributes =
        if (span.unmatched) {
            UNMATCHED_ATTRIBUTES
        } else {
            BRACKET_ATTRIBUTES[span.depth % BRACKET_ATTRIBUTES.size]
        }

    fun isAnyPluginEnabled(isEnabled: (String) -> Boolean): Boolean =
        THIRD_PARTY_RAINBOW_PLUGIN_IDS.any(isEnabled)

    fun shouldSkipToken(tokenTypeName: String?, foregroundRgb: Int?): Boolean {
        if (foregroundRgb != null) {
            val rgb = foregroundRgb and 0xFFFFFF
            if (rgb == 0x606870 || rgb == 0xFCEEA8) return true
        }
        return matchesSkipTokenName(tokenTypeName)
    }

    internal fun matchesSkipTokenName(tokenTypeName: String?): Boolean {
        if (tokenTypeName.isNullOrEmpty()) return false
        var upper: String = tokenTypeName
        for (i in 0 until tokenTypeName.length) {
            if (tokenTypeName[i] in 'a'..'z') {
                upper = tokenTypeName.uppercase()
                break
            }
        }
        for (kw in SKIP_TOKEN_KEYWORDS) {
            if (upper.contains(kw)) return true
        }
        return false
    }

    /**
     * Zero-boxing fast path for [RainbowBracketHighlightingPass]: jumps directly over sorted
     * packed `[start << 32 | end]` skip ranges (comments/strings) instead of scanning them char-by-char.
     */
    internal fun computeBracketSpansPacked(
        text: CharSequence,
        skipRanges: LongArray,
        checkCanceled: () -> Unit,
    ): LongArray {
        val len = text.length
        if (len == 0 || len > MAX_DOCUMENT_LENGTH) return EMPTY_PACKED_SPANS
        val lut = BRACKET_LUT
        val numColors = BRACKET_ATTRIBUTES.size
        var out = LongArray(minOf(maxOf(len ushr 5, 16), 8192))
        var outCount = 0
        var stack = ByteArray(64)
        var depth = 0
        val skipCount = skipRanges.size
        var rIdx = 0
        var nextSkipStart = if (skipCount > 0) (skipRanges[0] ushr 32).toInt() else len
        var nextSkipEnd = if (skipCount > 0) (skipRanges[0] and 0xFFFFFFFFL).toInt() else len
        var i = 0
        var nextCheck = 0
        while (i < len) {
            if (i >= nextCheck) {
                checkCanceled()
                nextCheck = i + 2048
            }
            if (i >= nextSkipStart) {
                if (nextSkipEnd > i) i = nextSkipEnd
                rIdx++
                if (rIdx < skipCount) {
                    val p = skipRanges[rIdx]
                    nextSkipStart = (p ushr 32).toInt()
                    nextSkipEnd = (p and 0xFFFFFFFFL).toInt()
                } else {
                    nextSkipStart = len
                    nextSkipEnd = len
                }
                continue
            }
            val segEnd = minOf(nextSkipStart, nextCheck)
            while (i < segEnd) {
                val c = text[i].code
                if (c < 128) {
                    val code = lut[c].toInt()
                    if (code != 0) {
                        val attrCode: Int
                        if (code > 0) {
                            if (depth == stack.size) stack = stack.copyOf(stack.size * 2)
                            stack[depth] = code.toByte()
                            attrCode = depth % numColors
                            depth++
                        } else if (depth > 0 && stack[depth - 1].toInt() == -code) {
                            depth--
                            attrCode = depth % numColors
                        } else {
                            attrCode = numColors
                        }
                        if (outCount == out.size) out = out.copyOf(out.size * 2)
                        out[outCount++] = (i.toLong() shl 12) or (1L shl 4) or attrCode.toLong()
                    }
                }
                i++
            }
        }
        return if (outCount == 0) EMPTY_PACKED_SPANS else if (outCount == out.size) out else out.copyOf(outCount)
    }

    /**
     * Computes nested bracket depths across [text], invoking [checkCanceled] periodically
     * so background highlighting passes can abort promptly on edits.
     */
    fun computeBracketSpans(
        text: CharSequence,
        checkCanceled: () -> Unit = {},
        skipOffset: (Int) -> Boolean,
    ): List<BracketSpan> {
        val len = text.length
        if (len == 0 || len > MAX_DOCUMENT_LENGTH) return emptyList()

        val lut = BRACKET_LUT
        val result = ArrayList<BracketSpan>(minOf(maxOf(len ushr 5, 16), 8192))
        var stack = ByteArray(64)
        var depth = 0
        var i = 0
        while (i < len) {
            checkCanceled()
            val chunkEnd = minOf(len, i + 2048)
            while (i < chunkEnd) {
                val c = text[i].code
                if (c < 128) {
                    val code = lut[c].toInt()
                    if (code != 0 && !skipOffset(i)) {
                        if (code > 0) {
                            if (depth == stack.size) stack = stack.copyOf(stack.size * 2)
                            stack[depth] = code.toByte()
                            result.add(BracketSpan(i, depth))
                            depth++
                        } else if (depth > 0 && stack[depth - 1].toInt() == -code) {
                            depth--
                            result.add(BracketSpan(i, depth))
                        } else {
                            result.add(BracketSpan(i, 0, unmatched = true))
                        }
                    }
                }
                i++
            }
        }
        return result
    }
}
