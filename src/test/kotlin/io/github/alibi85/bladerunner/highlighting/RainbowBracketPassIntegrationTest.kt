package io.github.alibi85.bladerunner.highlighting

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import java.awt.Color

class RainbowBracketPassIntegrationTest : BasePlatformTestCase() {

    private lateinit var originalState: BladeRunnerSettings.State
    private lateinit var originalScheme: EditorColorsScheme
    private lateinit var bladeRunnerScheme: EditorColorsScheme

    override fun setUp() {
        super.setUp()
        val colorsManager = EditorColorsManager.getInstance()
        originalState = BladeRunnerSettings.getInstance().state.copy()
        originalScheme = colorsManager.globalScheme
        bladeRunnerScheme = colorsManager.getScheme("Blade Runner")
            ?: (originalScheme.clone() as EditorColorsScheme).also { cloned ->
                cloned.name = "Blade Runner"
                colorsManager.addColorScheme(cloned)
            }
    }

    override fun tearDown() {
        try {
            EditorColorsManager.getInstance().setGlobalScheme(originalScheme)
            BladeRunnerSettings.getInstance().loadState(originalState)
            RainbowBracketHighlightingPass.clearAllEditors()
        } finally {
            super.tearDown()
        }
    }

    private fun activateBladeRunnerScheme() {
        EditorColorsManager.getInstance().setGlobalScheme(bladeRunnerScheme)
        BladeRunnerSettings.getInstance().loadState(BladeRunnerSettings.State(enabled = true))
    }

    private fun activeHighlighters(): List<RangeHighlighter> {
        myFixture.doHighlighting()
        return myFixture.editor.getUserData(RainbowBracketHighlightingPass.HIGHLIGHTERS_KEY).orEmpty()
            .filter { it.isValid }
    }

    private fun bracketColorsByOffset(): Map<Int, Color> {
        val result = LinkedHashMap<Int, Color>()
        for (hl in activeHighlighters()) {
            val fg = hl.getTextAttributes(myFixture.editor.colorsScheme)?.foregroundColor ?: continue
            result[hl.startOffset] = fg
        }
        return result
    }

    fun testHighlightingPassAppliesSixLevelColorsAndClearsWhenSchemeUnmatched() {
        val code = "a(b[c{d(e[f{g}])}] )"
        myFixture.configureByText("sample.txt", code)

        activateBladeRunnerScheme()

        val active = bracketColorsByOffset()
        assertEquals("Expected all 12 brackets highlighted", 12, active.size)

        val openOffsets = listOf(1, 3, 5, 7, 9, 11)
        for ((depth, offset) in openOffsets.withIndex()) {
            assertEquals(
                "Depth $depth at offset $offset",
                RainbowBracketScanner.BRACKET_COLORS[depth],
                active[offset],
            )
        }

        // Switching to a non-Blade-Runner scheme must clear all rainbow highlighters (zero theme bleed)
        val nonBladeRunner = EditorColorsManager.getInstance().allSchemes
            .first { !it.name.contains("Blade Runner", ignoreCase = true) }
        EditorColorsManager.getInstance().setGlobalScheme(nonBladeRunner)
        val otherScheme = bracketColorsByOffset()
        assertTrue("Non-Blade-Runner scheme must produce 0 rainbow highlighters, got $otherScheme", otherScheme.isEmpty())
    }

    fun testHighlightingPassSkipsRealLexerStringsAndReusesUnchangedHighlightersOnEdit() {
        val json = """{"msg": "({[ignored]})", "arr": [1, [2]]}"""
        myFixture.configureByText("data.json", json)

        activateBladeRunnerScheme()

        val beforeList = activeHighlighters()
        val before = beforeList.associate { it.startOffset to it.getTextAttributes(myFixture.editor.colorsScheme)!!.foregroundColor!! }
        // Only real structural brackets: outer { } (depth 0), outer [ ] (depth 1), inner [ ] (depth 2) -> 6 total
        assertEquals("Brackets inside JSON string literal must be skipped: $before", 6, before.size)
        assertEquals(RainbowBracketScanner.BRACKET_COLORS[0], before[0])
        assertEquals(RainbowBracketScanner.BRACKET_COLORS[1], before[json.indexOf("[1")])
        assertEquals(RainbowBracketScanner.BRACKET_COLORS[2], before[json.indexOf("[2")])
        assertEquals(RainbowBracketScanner.BRACKET_COLORS[0], before[json.lastIndex])

        val openingBraceHighlighter = beforeList.first { it.startOffset == 0 }

        // Edit document to add another nesting level and verify pass recomputes depths AND reuses unchanged highlighters
        val insertAt = json.indexOf("[2")
        WriteCommandAction.runWriteCommandAction(project) {
            myFixture.editor.document.insertString(insertAt, "[")
            myFixture.editor.document.insertString(myFixture.editor.document.textLength - 2, "]")
        }
        val afterList = activeHighlighters()
        val after = afterList.associate { it.startOffset to it.getTextAttributes(myFixture.editor.colorsScheme)!!.foregroundColor!! }
        assertEquals("Expected 8 structural brackets after edit", 8, after.size)
        assertEquals(RainbowBracketScanner.BRACKET_COLORS[2], after[insertAt])
        assertEquals(RainbowBracketScanner.BRACKET_COLORS[3], after[insertAt + 1])
        assertSame(
            "Unchanged opening brace highlighter should be reused in place without churn",
            openingBraceHighlighter,
            afterList.first { it.startOffset == 0 },
        )
    }

    fun testHighlightingPassFlagsUnmatchedClosingBracket() {
        val code = "(])"
        myFixture.configureByText("unmatched.txt", code)

        activateBladeRunnerScheme()

        val highlights = bracketColorsByOffset()
        assertEquals(3, highlights.size)
        assertEquals(RainbowBracketScanner.BRACKET_COLORS[0], highlights[0])
        assertEquals(RainbowBracketScanner.UNMATCHED_COLOR, highlights[1])
        assertEquals(RainbowBracketScanner.BRACKET_COLORS[0], highlights[2])
    }
}
