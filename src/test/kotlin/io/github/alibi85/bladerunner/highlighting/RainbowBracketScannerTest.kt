package io.github.alibi85.bladerunner.highlighting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class RainbowBracketScannerTest {

    @Test
    fun tracksDepthAcrossBracketTypesAndSkipsStringsAndComments() {
        val code = """func f(a []int) { s := "({[ignored]})" /* [ignored] */ }"""
        val stringStart = code.indexOf('"')
        val stringEnd = code.indexOf('"', stringStart + 1) + 1
        val commentStart = code.indexOf("/*")
        val commentEnd = code.indexOf("*/") + 2

        val spans = RainbowBracketScanner.computeBracketSpans(code) { off ->
            (off in stringStart until stringEnd) || (off in commentStart until commentEnd)
        }

        // Expect: ( @0, [ @1, ] @1, ) @0, { @0, } @0
        assertEquals(6, spans.size)
        assertEquals(listOf(0, 1, 1, 0, 0, 0), spans.map { it.depth })
        assertTrue(spans.none { it.unmatched })
    }

    @Test
    fun cyclesSixColorsWrapsAtDepthSixAndFlagsUnmatched() {
        val nested = "(((((((x)))))))"
        val spans = RainbowBracketScanner.computeBracketSpans(nested) { false }
        assertEquals(14, spans.size)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 6, 5, 4, 3, 2, 1, 0), spans.map { it.depth })
        assertEquals(6, RainbowBracketScanner.BRACKET_COLORS.size)
        assertEquals(
            RainbowBracketScanner.BRACKET_COLORS[0],
            RainbowBracketScanner.attributesFor(spans[6]).foregroundColor,
        )

        val broken = "([)]"
        val brokenSpans = RainbowBracketScanner.computeBracketSpans(broken) { false }
        assertTrue(brokenSpans[2].unmatched)
        assertEquals(
            RainbowBracketScanner.UNMATCHED_COLOR,
            RainbowBracketScanner.attributesFor(brokenSpans[2]).foregroundColor,
        )

        val strayClose = ")"
        val straySpans = RainbowBracketScanner.computeBracketSpans(strayClose) { false }
        assertEquals(1, straySpans.size)
        assertTrue(straySpans[0].unmatched)
    }

    @Test
    fun skipTokenHeuristicSkipsLiteralsAndCommentsNotBrackets() {
        assertTrue(RainbowBracketScanner.shouldSkipToken("GO_STRING", 0xFCEEA8))
        assertTrue(RainbowBracketScanner.shouldSkipToken("GO_LINE_COMMENT", 0x606870))
        assertTrue(RainbowBracketScanner.shouldSkipToken("GO_TAG_LITERAL", 0xFCEEA8))
        assertTrue(RainbowBracketScanner.shouldSkipToken("JAVA_DOC_COMMENT", null))
        assertTrue(RainbowBracketScanner.shouldSkipToken("CHAR_LITERAL", null))
        assertTrue(RainbowBracketScanner.shouldSkipToken("JS:REGEXP_LITERAL", null))

        assertFalse(RainbowBracketScanner.shouldSkipToken("GO_BRACES", 0x55A2FF))
        assertFalse(RainbowBracketScanner.shouldSkipToken("GO_PARENTHESES", 0x55A2FF))
        assertFalse(RainbowBracketScanner.shouldSkipToken("ADOC_LPAREN", 0x55A2FF))
    }

    @Test
    fun invokesCancellationCheckPeriodicallyAndRespectsLengthLimits() {
        assertTrue(RainbowBracketScanner.computeBracketSpans("") { false }.isEmpty())

        val large = "(".repeat(5000) + ")".repeat(5000)
        var checks = 0
        var aborted = false
        try {
            RainbowBracketScanner.computeBracketSpans(
                text = large,
                checkCanceled = {
                    checks++
                    if (checks >= 3) throw CancellationException("canceled")
                },
            ) { false }
        } catch (_: CancellationException) {
            aborted = true
        }
        assertTrue("Expected cancellation exception to propagate promptly", aborted)
        assertEquals(3, checks)

        val oversized = "a".repeat(RainbowBracketScanner.MAX_DOCUMENT_LENGTH + 1)
        assertTrue(RainbowBracketScanner.computeBracketSpans(oversized) { false }.isEmpty())
    }

    @Test
    fun thirdPartyRainbowBracketsYieldDetection() {
        assertFalse(RainbowBracketScanner.isAnyPluginEnabled { false })
        assertTrue(RainbowBracketScanner.isAnyPluginEnabled { it == "izhangzhihao.rainbow.brackets" })
        assertTrue(RainbowBracketScanner.isAnyPluginEnabled { it == "izhangzhihao.rainbow.brackets.lite" })
        assertFalse(RainbowBracketScanner.isAnyPluginEnabled { it == "some.unrelated.plugin" })
    }
}
