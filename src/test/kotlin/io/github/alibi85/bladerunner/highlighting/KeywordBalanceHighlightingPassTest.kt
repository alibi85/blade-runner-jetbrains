package io.github.alibi85.bladerunner.highlighting

import io.github.alibi85.bladerunner.highlighting.KeywordBalanceHighlightingPass.LangFamily
import io.github.alibi85.bladerunner.highlighting.KeywordBalanceHighlightingPass.TokenRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KeywordBalanceHighlightingPassTest {

    @Test
    fun excludesGoRustPythonRubySqlAndOtherLanguages() {
        for (ext in listOf("go", "rs", "py", "pyi", "rb", "erb", "sql", "kt", "java", "md", "json", "yaml", "")) {
            assertNull("Expected extension '$ext' to be skipped", KeywordBalanceHighlightingPass.familyForExtension(ext))
        }
    }

    @Test
    fun mapsTargetExtensionsCaseInsensitively() {
        assertEquals(LangFamily.JS_TS, KeywordBalanceHighlightingPass.familyForExtension("ts"))
        assertEquals(LangFamily.JS_TS, KeywordBalanceHighlightingPass.familyForExtension("TSX"))
        assertEquals(LangFamily.JS_TS, KeywordBalanceHighlightingPass.familyForExtension("mjs"))
        assertEquals(LangFamily.PHP, KeywordBalanceHighlightingPass.familyForExtension("php"))
        assertEquals(LangFamily.C_CPP, KeywordBalanceHighlightingPass.familyForExtension("cpp"))
        assertEquals(LangFamily.C_CPP, KeywordBalanceHighlightingPass.familyForExtension("hpp"))
        assertEquals(LangFamily.C_CPP, KeywordBalanceHighlightingPass.familyForExtension("c"))
        assertEquals(LangFamily.CSHARP, KeywordBalanceHighlightingPass.familyForExtension("cs"))
    }

    @Test
    fun classifiesModifiersLiteralsReceiversAndPrimitivesWhileKeepingControlFlowPink() {
        // TypeScript/JavaScript
        assertEquals(TokenRole.MODIFIER, KeywordBalanceHighlightingPass.classifyKeyword("export", LangFamily.JS_TS))
        assertEquals(TokenRole.MODIFIER, KeywordBalanceHighlightingPass.classifyKeyword("readonly", LangFamily.JS_TS))
        assertEquals(TokenRole.MODIFIER, KeywordBalanceHighlightingPass.classifyKeyword("const", LangFamily.JS_TS))
        assertEquals(TokenRole.LITERAL, KeywordBalanceHighlightingPass.classifyKeyword("true", LangFamily.JS_TS))
        assertEquals(TokenRole.LITERAL, KeywordBalanceHighlightingPass.classifyKeyword("undefined", LangFamily.JS_TS))
        assertEquals(TokenRole.RECEIVER, KeywordBalanceHighlightingPass.classifyKeyword("this", LangFamily.JS_TS))
        assertNull(KeywordBalanceHighlightingPass.classifyKeyword("return", LangFamily.JS_TS))
        assertNull(KeywordBalanceHighlightingPass.classifyKeyword("interface", LangFamily.JS_TS))
        assertNull(KeywordBalanceHighlightingPass.classifyKeyword("function", LangFamily.JS_TS))

        // PHP (case-insensitive)
        assertEquals(TokenRole.MODIFIER, KeywordBalanceHighlightingPass.classifyKeyword("public", LangFamily.PHP))
        assertEquals(TokenRole.MODIFIER, KeywordBalanceHighlightingPass.classifyKeyword("readonly", LangFamily.PHP))
        assertEquals(TokenRole.LITERAL, KeywordBalanceHighlightingPass.classifyKeyword("TRUE", LangFamily.PHP))
        assertEquals(TokenRole.PRIMITIVE, KeywordBalanceHighlightingPass.classifyKeyword("string", LangFamily.PHP))
        assertEquals(TokenRole.PRIMITIVE, KeywordBalanceHighlightingPass.classifyKeyword("array", LangFamily.PHP))
        assertNull(KeywordBalanceHighlightingPass.classifyKeyword("foreach", LangFamily.PHP))

        // C / C++
        assertEquals(TokenRole.MODIFIER, KeywordBalanceHighlightingPass.classifyKeyword("constexpr", LangFamily.C_CPP))
        assertEquals(TokenRole.LITERAL, KeywordBalanceHighlightingPass.classifyKeyword("nullptr", LangFamily.C_CPP))
        assertEquals(TokenRole.PRIMITIVE, KeywordBalanceHighlightingPass.classifyKeyword("double", LangFamily.C_CPP))
        assertNull(KeywordBalanceHighlightingPass.classifyKeyword("struct", LangFamily.C_CPP))
        assertNull(KeywordBalanceHighlightingPass.classifyKeyword("namespace", LangFamily.C_CPP))

        // C#
        assertEquals(TokenRole.MODIFIER, KeywordBalanceHighlightingPass.classifyKeyword("sealed", LangFamily.CSHARP))
        assertEquals(TokenRole.RECEIVER, KeywordBalanceHighlightingPass.classifyKeyword("base", LangFamily.CSHARP))
        assertEquals(TokenRole.PRIMITIVE, KeywordBalanceHighlightingPass.classifyKeyword("decimal", LangFamily.CSHARP))
        assertNull(KeywordBalanceHighlightingPass.classifyKeyword("await", LangFamily.CSHARP))
        assertNull(KeywordBalanceHighlightingPass.classifyKeyword("class", LangFamily.CSHARP))
    }
}
