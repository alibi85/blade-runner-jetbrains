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

    private val BRACKET_ATTRIBUTES: List<TextAttributes> = BRACKET_COLORS.map { color ->
        TextAttributes(color, null, null, null, Font.PLAIN)
    }

    private val UNMATCHED_ATTRIBUTES: TextAttributes =
        TextAttributes(UNMATCHED_COLOR, null, null, null, Font.PLAIN)

    private val SKIP_TOKEN_KEYWORDS: Array<String> = arrayOf(
        "COMMENT", "STRING", "CHAR", "REGEXP", "REGEX",
        "JAVADOC", "KDOC", "DOCSTRING", "TAG_LITERAL", "HEREDOC", "CDATA",
    )

    data class BracketSpan(
        val offset: Int,
        val depth: Int,
        val unmatched: Boolean = false,
    )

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

        val result = ArrayList<BracketSpan>()
        var stack = CharArray(64)
        var depth = 0
        for (i in 0 until len) {
            if ((i and 2047) == 0) checkCanceled()
            val ch = text[i]
            val expectedOpen: Char = when (ch) {
                '(', '[', '{' -> '\u0000'
                ')' -> '('
                ']' -> '['
                '}' -> '{'
                else -> continue
            }
            if (skipOffset(i)) continue

            if (expectedOpen == '\u0000') {
                if (depth == stack.size) {
                    stack = stack.copyOf(stack.size * 2)
                }
                stack[depth] = ch
                result.add(BracketSpan(i, depth))
                depth++
            } else if (depth > 0 && stack[depth - 1] == expectedOpen) {
                depth--
                result.add(BracketSpan(i, depth))
            } else {
                result.add(BracketSpan(i, 0, unmatched = true))
            }
        }
        return result
    }
}
