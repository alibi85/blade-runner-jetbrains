package io.github.alibi85.bladerunner.highlighting

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighter
import com.intellij.openapi.editor.highlighter.HighlighterClient
import com.intellij.openapi.editor.highlighter.HighlighterIterator
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.psi.tree.IElementType
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import java.awt.Color
import java.awt.Font

class KeywordBalancePassIntegrationTest : BasePlatformTestCase() {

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
            KeywordBalanceHighlightingPass.clearAllEditors()
        } finally {
            super.tearDown()
        }
    }

    private fun activateBladeRunnerScheme() {
        EditorColorsManager.getInstance().setGlobalScheme(bladeRunnerScheme)
        BladeRunnerSettings.getInstance().loadState(BladeRunnerSettings.State(enabled = true))
    }

    private fun runPass(family: KeywordBalanceHighlightingPass.LangFamily): Map<Int, Color> {
        val pass = ApplicationManager.getApplication().executeOnPooledThread<KeywordBalanceHighlightingPass> {
            ReadAction.compute<KeywordBalanceHighlightingPass, RuntimeException> {
                val p = KeywordBalanceHighlightingPass(project, myFixture.editor, family)
                p.doCollectInformation(EmptyProgressIndicator())
                p
            }
        }.get()
        pass.doApplyInformationToEditor()
        val list: List<RangeHighlighter> = myFixture.editor
            .getUserData(KeywordBalanceHighlightingPass.HIGHLIGHTERS_KEY)
            .orEmpty()
            .filter { it.isValid }
        val result = LinkedHashMap<Int, Color>()
        for (hl in list) {
            val fg = hl.getTextAttributes(myFixture.editor.colorsScheme)?.foregroundColor ?: continue
            result[hl.startOffset] = fg
        }
        return result
    }

    private fun installStubHighlighter(tokens: List<Triple<Int, Int, Color>>) {
        val doc = myFixture.editor.document
        val sorted = tokens.sortedBy { it.first }
        val tokenType = IElementType.find(0) ?: IElementType("STUB_KW", null)
        val stub = object : EditorHighlighter {
            override fun createIterator(startOffset: Int): HighlighterIterator {
                var idx = sorted.indexOfFirst { it.second > startOffset }.let { if (it < 0) sorted.size else it }
                return object : HighlighterIterator {
                    override fun getTextAttributes(): TextAttributes =
                        TextAttributes(sorted[idx].third, null, null, null, Font.PLAIN)
                    override fun getStart(): Int = sorted[idx].first
                    override fun getEnd(): Int = sorted[idx].second
                    override fun getTokenType(): IElementType = tokenType
                    override fun advance() { idx++ }
                    override fun retreat() { idx-- }
                    override fun atEnd(): Boolean = idx < 0 || idx >= sorted.size
                    override fun getDocument(): Document = doc
                }
            }
            override fun setText(text: CharSequence) {}
            override fun setEditor(editor: HighlighterClient) {}
            override fun setColorScheme(scheme: EditorColorsScheme) {}
            override fun documentChanged(event: DocumentEvent) {}
        }
        (myFixture.editor as EditorEx).highlighter = stub
    }

    fun testPreservesSemanticNonPinkOverridesBalancesContextualPinkAndClearsOnSchemeSwitch() {
        val code = "export const x = z.null(); readonly y = true;"
        myFixture.configureByText("sample.ts", code)
        activateBladeRunnerScheme()

        val pink = Color(0xFF, 0x83, 0xA8)
        val cyan = Color(0x72, 0xE7, 0xCC)
        val white = Color(0xE8, 0xEE, 0xF5)

        val offExport = code.indexOf("export")
        val offConst = code.indexOf("const")
        val offNull = code.indexOf("null")
        val offReadonly = code.indexOf("readonly")
        val offTrue = code.indexOf("true")

        // Lexer marks export/const/null/true as keyword pink, and readonly as white (contextual).
        installStubHighlighter(
            listOf(
                Triple(offExport, offExport + 6, pink),
                Triple(offConst, offConst + 5, pink),
                Triple(offNull, offNull + 4, pink),
                Triple(offReadonly, offReadonly + 8, white),
                Triple(offTrue, offTrue + 4, pink),
            ),
        )

        val docMarkup = DocumentMarkupModel.forDocument(myFixture.editor.document, project, true)
        // Semantic override at ADDITIONAL_SYNTAX: z.null() recolored to cyan function call -> must NOT be clobbered.
        docMarkup.addRangeHighlighter(
            offNull,
            offNull + 4,
            HighlighterLayer.ADDITIONAL_SYNTAX,
            TextAttributes(cyan, null, null, null, Font.PLAIN),
            HighlighterTargetArea.EXACT_RANGE,
        )
        // Semantic contextual keyword at ADDITIONAL_SYNTAX: readonly colored pink -> MUST be balanced to MODIFIER blue.
        docMarkup.addRangeHighlighter(
            offReadonly,
            offReadonly + 8,
            HighlighterLayer.ADDITIONAL_SYNTAX,
            TextAttributes(pink, null, null, null, Font.PLAIN),
            HighlighterTargetArea.EXACT_RANGE,
        )
        // Background-only highlighter on `const` (foreground == null) -> must NOT suppress balancing.
        docMarkup.addRangeHighlighter(
            offConst,
            offConst + 5,
            HighlighterLayer.ADDITIONAL_SYNTAX,
            TextAttributes(null, Color(0x20, 0x28, 0x38), null, null, Font.PLAIN),
            HighlighterTargetArea.EXACT_RANGE,
        )

        val colors = runPass(KeywordBalanceHighlightingPass.LangFamily.JS_TS)
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.MODIFIER.attributes.foregroundColor, colors[offExport])
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.MODIFIER.attributes.foregroundColor, colors[offConst])
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.MODIFIER.attributes.foregroundColor, colors[offReadonly])
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.LITERAL.attributes.foregroundColor, colors[offTrue])
        assertNull("Semantic non-pink override z.null() must not be overwritten", colors[offNull])
        assertEquals(4, colors.size)

        // Switching away from Blade Runner must clear all keyword-balance highlighters.
        val other = EditorColorsManager.getInstance().allSchemes
            .first { !it.name.contains("Blade Runner", ignoreCase = true) }
        EditorColorsManager.getInstance().setGlobalScheme(other)
        val afterSwitch = runPass(KeywordBalanceHighlightingPass.LangFamily.JS_TS)
        assertTrue("Non-Blade-Runner scheme must clear all keyword highlighters, got $afterSwitch", afterSwitch.isEmpty())
    }

    fun testInactivePreprocessorBlockSuppressesInnerLexerKeywords() {
        val code = "static int live = 1;\n#if 0\nstatic const int dead = 0;\n#endif\nconst int after = 2;"
        myFixture.configureByText("sample.cpp", code)
        activateBladeRunnerScheme()

        val pink = Color(0xFF, 0x83, 0xA8)
        val slate = Color(0x60, 0x68, 0x70)

        fun tok(word: String, from: Int = 0): Triple<Int, Int, Color> {
            val s = code.indexOf(word, from)
            return Triple(s, s + word.length, pink)
        }
        val ifStart = code.indexOf("#if 0")
        val endifEnd = code.indexOf("#endif") + "#endif".length
        val liveStatic = tok("static")
        val liveInt = tok("int")
        val deadStatic = tok("static", ifStart)
        val deadConst = tok("const", ifStart)
        val deadInt = tok("int", ifStart)
        val afterConst = tok("const", endifEnd)
        val afterInt = tok("int", endifEnd)

        installStubHighlighter(listOf(liveStatic, liveInt, deadStatic, deadConst, deadInt, afterConst, afterInt))

        // Multi-line inactive #if 0 region overlaid at ADDITIONAL_SYNTAX in comment slate.
        myFixture.editor.markupModel.addRangeHighlighter(
            ifStart,
            endifEnd,
            HighlighterLayer.ADDITIONAL_SYNTAX,
            TextAttributes(slate, null, null, null, Font.PLAIN),
            HighlighterTargetArea.EXACT_RANGE,
        )

        val colors = runPass(KeywordBalanceHighlightingPass.LangFamily.C_CPP)
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.MODIFIER.attributes.foregroundColor, colors[liveStatic.first])
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.PRIMITIVE.attributes.foregroundColor, colors[liveInt.first])
        assertNull("static inside #if 0 must stay suppressed", colors[deadStatic.first])
        assertNull("const inside #if 0 must stay suppressed", colors[deadConst.first])
        assertNull("int inside #if 0 must stay suppressed", colors[deadInt.first])
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.MODIFIER.attributes.foregroundColor, colors[afterConst.first])
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.PRIMITIVE.attributes.foregroundColor, colors[afterInt.first])
        assertEquals(4, colors.size)
    }

    fun testEraseMarkerSuppressesUnresolvedJsKeywordIdentifiersAndExportAliases() {
        val code = "export { foo as const }; const v = z.null() + obj.public;"
        myFixture.configureByText("unresolved.ts", code)
        activateBladeRunnerScheme()

        val pink = Color(0xFF, 0x83, 0xA8)
        val offExport = code.indexOf("export")
        val offAliasConst = code.indexOf("const")
        val offRealConst = code.indexOf("const", offAliasConst + 5)
        val offNull = code.indexOf("null")
        val offPublic = code.indexOf("public")

        installStubHighlighter(
            listOf(
                Triple(offExport, offExport + 6, pink),
                Triple(offAliasConst, offAliasConst + 5, pink),
                Triple(offRealConst, offRealConst + 5, pink),
                Triple(offNull, offNull + 4, pink),
                Triple(offPublic, offPublic + 6, pink),
            ),
        )

        val docMarkup = DocumentMarkupModel.forDocument(myFixture.editor.document, project, true)
        for ((start, len) in listOf(offAliasConst to 5, offNull to 4, offPublic to 6)) {
            docMarkup.addRangeHighlighter(
                start,
                start + len,
                HighlighterLayer.ADDITIONAL_SYNTAX,
                TextAttributes.ERASE_MARKER,
                HighlighterTargetArea.EXACT_RANGE,
            )
        }
        // Distinct empty TextAttributes instance (not === ERASE_MARKER) must NOT suppress balancing on real `const`.
        docMarkup.addRangeHighlighter(
            offRealConst,
            offRealConst + 5,
            HighlighterLayer.ADDITIONAL_SYNTAX,
            TextAttributes(),
            HighlighterTargetArea.EXACT_RANGE,
        )

        val colors = runPass(KeywordBalanceHighlightingPass.LangFamily.JS_TS)
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.MODIFIER.attributes.foregroundColor, colors[offExport])
        assertEquals(KeywordBalanceHighlightingPass.TokenRole.MODIFIER.attributes.foregroundColor, colors[offRealConst])
        assertNull("ERASE_MARKER export alias `as const` must stay erased", colors[offAliasConst])
        assertNull("ERASE_MARKER unresolved `z.null()` must stay erased", colors[offNull])
        assertNull("ERASE_MARKER unresolved `obj.public` must stay erased", colors[offPublic])
        assertEquals(2, colors.size)
    }
}
