package io.github.alibi85.bladerunner.highlighting

import com.intellij.codeHighlighting.Pass
import com.intellij.codeHighlighting.TextEditorHighlightingPass
import com.intellij.codeHighlighting.TextEditorHighlightingPassFactory
import com.intellij.codeHighlighting.TextEditorHighlightingPassFactoryRegistrar
import com.intellij.codeHighlighting.TextEditorHighlightingPassRegistrar
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.MarkupModel
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiFile
import io.github.alibi85.bladerunner.ui.BladeRunnerGlowService
import java.awt.Color
import java.awt.Font
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * Registers Blade Runner's background keyword-balance highlighting pass for verbose
 * modifier-heavy languages (TypeScript/JavaScript, PHP, C/C++/Objective-C, and C#).
 *
 * Go, Rust, Python, Ruby, SQL, and all other languages are skipped completely.
 */
class KeywordBalanceHighlightingPassFactory :
    TextEditorHighlightingPassFactory,
    TextEditorHighlightingPassFactoryRegistrar,
    DumbAware {

    override fun registerHighlightingPassFactory(
        registrar: TextEditorHighlightingPassRegistrar,
        project: Project,
    ) {
        registrar.registerTextEditorHighlightingPass(
            this,
            intArrayOf(Pass.UPDATE_ALL, Pass.LOCAL_INSPECTIONS),
            null,
            false,
            -1,
        )
    }

    override fun createHighlightingPass(
        psiFile: PsiFile,
        editor: Editor,
    ): TextEditorHighlightingPass? {
        if (editor.isDisposed || editor.editorKind == EditorKind.CONSOLE) return null
        val ext = psiFile.virtualFile?.extension ?: psiFile.name.substringAfterLast('.', "")
        val family = KeywordBalanceHighlightingPass.familyForExtension(ext) ?: return null
        return KeywordBalanceHighlightingPass(psiFile.project, editor, family)
    }
}

/**
 * Re-balances keyword color density in modifier-heavy languages (JS/TS, PHP, C/C++, C#)
 * to match Go's visual rhythm using exclusively canonical Blade Runner palette colors.
 */
class KeywordBalanceHighlightingPass(
    project: Project,
    private val editor: Editor,
    private val family: LangFamily,
) : TextEditorHighlightingPass(project, editor.document, false), DumbAware {

    enum class LangFamily { JS_TS, PHP, C_CPP, CSHARP }

    enum class TokenRole(val attributes: TextAttributes) {
        MODIFIER(TextAttributes(Color(0x55, 0xA2, 0xFF), null, null, null, Font.PLAIN)),
        LITERAL(TextAttributes(Color(0xFE, 0xF9, 0x98), null, null, null, Font.PLAIN)),
        RECEIVER(TextAttributes(Color(0xAE, 0xE6, 0xFC), null, null, null, Font.ITALIC)),
        PRIMITIVE(TextAttributes(Color(0xFF, 0x87, 0x6D), null, null, null, Font.PLAIN)),
    }

    @Volatile
    private var collectedSpans: LongArray = EMPTY_SPANS

    private var seen = LongArray(0)
    private var seenMask = 0
    private var seenSize = 0
    private var bufSpans = LongArray(0)
    private var bufCount = 0
    private var overrideRanges = LongArray(0)
    private var overrideCount = 0

    private fun resetCollector() {
        seen = LongArray(64) { EMPTY_LONG_KEY }
        seenMask = 63
        seenSize = 0
        bufSpans = LongArray(32)
        bufCount = 0
        overrideRanges = EMPTY_SPANS
        overrideCount = 0
    }

    private fun addOverrideRange(start: Int, end: Int) {
        if (overrideCount == overrideRanges.size) {
            overrideRanges = if (overrideRanges.isEmpty()) LongArray(16) else overrideRanges.copyOf(overrideRanges.size * 2)
        }
        overrideRanges[overrideCount++] = (start.toLong() shl 32) or (end.toLong() and 0xFFFFFFFFL)
    }

    private fun filterOverriddenLexerSpans(lexerSpanCount: Int) {
        if (lexerSpanCount == 0 || overrideCount == 0) return
        val ov = overrideRanges
        java.util.Arrays.sort(ov, 0, overrideCount)
        // Merge overlapping/adjacent semantic override intervals in place.
        var mCount = 0
        var curS = (ov[0] ushr 32).toInt()
        var curE = ov[0].toInt()
        for (i in 1 until overrideCount) {
            val s = (ov[i] ushr 32).toInt()
            val e = ov[i].toInt()
            if (s <= curE) {
                if (e > curE) curE = e
            } else {
                ov[mCount++] = (curS.toLong() shl 32) or (curE.toLong() and 0xFFFFFFFFL)
                curS = s
                curE = e
            }
        }
        ov[mCount++] = (curS.toLong() shl 32) or (curE.toLong() and 0xFFFFFFFFL)

        // Step-1 lexer spans are strictly ordered by start offset; sweep in O(lexerSpanCount + mCount).
        val spans = bufSpans
        var write = 0
        var oi = 0
        for (i in 0 until lexerSpanCount) {
            val packed = spans[i]
            val s = (packed ushr 12).toInt()
            val e = s + ((packed ushr 4).toInt() and 0xFF)
            while (oi < mCount && ov[oi].toInt() < e) {
                // Only advance past intervals whose end is strictly before span start (or cannot enclose [s, e)).
                if (ov[oi].toInt() <= s) {
                    oi++
                } else {
                    break
                }
            }
            val covered = oi < mCount && (ov[oi] ushr 32).toInt() <= s && ov[oi].toInt() >= e
            if (!covered) {
                spans[write++] = packed
            }
        }
        if (write != lexerSpanCount) {
            val tail = bufCount - lexerSpanCount
            if (tail > 0) System.arraycopy(spans, lexerSpanCount, spans, write, tail)
            bufCount = write + tail
        }
    }

    private fun finishCollector(): LongArray {
        val out = if (bufCount == 0) EMPTY_SPANS else bufSpans.copyOf(bufCount)
        seen = EMPTY_SPANS
        bufSpans = EMPTY_SPANS
        overrideRanges = EMPTY_SPANS
        bufCount = 0
        seenSize = 0
        overrideCount = 0
        return out
    }

    private fun mixLong(x: Long): Int {
        val h = x xor (x ushr 32)
        return ((h * -1640531527L) ushr 16).toInt()
    }

    private fun containsRange(rangeKey: Long): Boolean {
        var i = mixLong(rangeKey) and seenMask
        while (true) {
            val k = seen[i]
            if (k == rangeKey) return true
            if (k == EMPTY_LONG_KEY) return false
            i = (i + 1) and seenMask
        }
    }

    private fun addSpanIfNew(start: Int, end: Int, roleOrd: Int) {
        val rangeKey = RainbowBracketHighlightingPass.packRange(start, end)
        if ((seenSize + 1) * 2 >= seen.size) {
            val old = seen
            val nt = LongArray(old.size shl 1) { EMPTY_LONG_KEY }
            val nm = nt.size - 1
            for (k in old) {
                if (k != EMPTY_LONG_KEY) {
                    var i = mixLong(k) and nm
                    while (nt[i] != EMPTY_LONG_KEY) i = (i + 1) and nm
                    nt[i] = k
                }
            }
            seen = nt
            seenMask = nm
        }
        var i = mixLong(rangeKey) and seenMask
        while (true) {
            val k = seen[i]
            if (k == rangeKey) return
            if (k == EMPTY_LONG_KEY) {
                seen[i] = rangeKey
                seenSize++
                break
            }
            i = (i + 1) and seenMask
        }
        if (bufCount == bufSpans.size) bufSpans = bufSpans.copyOf(bufSpans.size * 2)
        bufSpans[bufCount++] = (start.toLong() shl 12) or ((end - start).toLong() shl 4) or (roleOrd.toLong() and 0xFL)
    }

    override fun doCollectInformation(progress: ProgressIndicator) {
        if (myProject.isDisposed || editor.isDisposed) {
            collectedSpans = EMPTY_SPANS
            return
        }

        val textLength = myDocument.textLength
        if (!BladeRunnerGlowService.getInstance().isKeywordBalanceActive() ||
            textLength == 0 ||
            textLength > RainbowBracketScanner.MAX_DOCUMENT_LENGTH
        ) {
            collectedSpans = EMPTY_SPANS
            return
        }

        val text = myDocument.charsSequence
        resetCollector()
        val famOrd = family.ordinal
        val allowUpper = famOrd == 1

        // 1. Lexer keyword tokens (editor.highlighter)
        val iterator = try {
            editor.highlighter.createIterator(0)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (iterator != null) {
            var steps = 0
            while (!iterator.atEnd()) {
                if ((steps++ and 1023) == 0) ProgressManager.checkCanceled()
                val start = iterator.start
                val end = iterator.end
                if (start >= textLength) break
                val len = end - start
                if (len in MIN_TOKEN_LEN..MAX_TOKEN_LEN && end <= textLength && isCandidateFirstChar(text[start], allowUpper)) {
                    val roleOrd = lookupKeywordRoleOrdinal(text, start, end, famOrd)
                    if (roleOrd >= 0) {
                        val fg = try {
                            iterator.textAttributes.foregroundColor
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (fg != null && (fg.rgb and 0xFFFFFF) == KEYWORD_PINK_RGB) {
                            addSpanIfNew(start, end, roleOrd)
                        }
                    }
                }
                iterator.advance()
            }
        }

        val lexerSpanCount = bufCount

        // 2. Semantic syntax highlighters: add pink contextual keywords (e.g. TS/PHP `readonly`,
        //    PHP `true`/`false`/`null`) and record non-pink semantic overrides (e.g. `z.null()`,
        //    PHP keyword-named methods, C/C++/C# `#if 0` inactive blocks) so Step-1 spans don't clobber them.
        val scheme = editor.colorsScheme
        DocumentMarkupModel.forDocument(myDocument, myProject, false)?.let {
            collectFromMarkupModel(it, scheme, text, textLength, famOrd, lexerSpanCount > 0)
        }
        collectFromMarkupModel(editor.markupModel, scheme, text, textLength, famOrd, lexerSpanCount > 0)
        filterOverriddenLexerSpans(lexerSpanCount)

        collectedSpans = finishCollector()
    }

    override fun doApplyInformationToEditor() {
        if (myProject.isDisposed || editor.isDisposed) return
        val spans = collectedSpans
        RainbowBracketHighlightingPass.reconcileRangeHighlighters(
            editor = editor,
            storageKey = HIGHLIGHTERS_KEY,
            layer = KW_LAYER,
            spans = spans,
            attrTable = ROLE_ATTRS,
        )
    }

    private fun isCandidateFirstChar(ch: Char, allowUpper: Boolean): Boolean =
        ch in 'a'..'z' || (allowUpper && ch in 'A'..'Z')

    private fun collectFromMarkupModel(
        markup: MarkupModel,
        scheme: EditorColorsScheme,
        text: CharSequence,
        textLength: Int,
        famOrd: Int,
        trackOverrides: Boolean,
    ) {
        val highlighters = try {
            markup.allHighlighters
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return
        }
        val allowUpper = famOrd == 1
        var steps = 0
        for (hl in highlighters) {
            if ((steps++ and 1023) == 0) ProgressManager.checkCanceled()
            val layer = hl.layer
            if (!hl.isValid || layer > HighlighterLayer.ADDITIONAL_SYNTAX) continue
            val start = hl.startOffset
            val end = hl.endOffset
            val len = end - start
            if (start < 0 || end > textLength || len <= 0) continue
            val canOverride = trackOverrides && layer > HighlighterLayer.SYNTAX
            val isKeywordCandidate = len in MIN_TOKEN_LEN..MAX_TOKEN_LEN && isCandidateFirstChar(text[start], allowUpper)
            if (!canOverride && !isKeywordCandidate) continue
            val roleOrd = if (isKeywordCandidate) lookupKeywordRoleOrdinal(text, start, end, famOrd) else -1
            if (!canOverride && roleOrd < 0) continue
            val rgb = try {
                val attrs = hl.getTextAttributes(scheme)
                if (attrs === TextAttributes.ERASE_MARKER) {
                    -2
                } else {
                    val fg = attrs?.foregroundColor
                        ?: hl.textAttributesKey?.let { scheme.getAttributes(it)?.foregroundColor }
                    if (fg == null) -1 else fg.rgb and 0xFFFFFF
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                -1
            }
            if (rgb == -1) continue
            if (rgb == KEYWORD_PINK_RGB) {
                if (roleOrd >= 0 && !containsRange(RainbowBracketHighlightingPass.packRange(start, end))) {
                    addSpanIfNew(start, end, roleOrd)
                }
            } else if (canOverride) {
                addOverrideRange(start, end)
            }
        }
    }

    companion object {
        private const val KEYWORD_PINK_RGB: Int = 0xFF83A8
        private const val MIN_TOKEN_LEN: Int = 2
        private const val MAX_TOKEN_LEN: Int = 9
        private const val KW_LAYER: Int = HighlighterLayer.ADDITIONAL_SYNTAX + 1
        private const val EMPTY_LONG_KEY: Long = -1L
        private val EMPTY_SPANS = LongArray(0)
        private const val KW_TABLE_SIZE = 256
        private const val KW_TABLE_MASK = KW_TABLE_SIZE - 1

        // Compact encoded table: "<hexByte>:<word1> <word2>;..."
        // High nibble = TokenRole ordinal (0=MODIFIER, 1=LITERAL, 2=RECEIVER, 3=PRIMITIVE)
        // Low nibble  = LangFamily bitmask (1=JS_TS, 2=PHP, 4=C_CPP, 8=CSHARP)
        private const val KW_SPEC =
            "0F:public private protected static const;" +
                "0B:readonly abstract;" +
                "0D:override;" +
                "03:declare;" +
                "01:export;" +
                "06:final;" +
                "0C:extern virtual volatile;" +
                "04:constexpr consteval constinit inline explicit mutable noexcept friend typename;" +
                "08:internal sealed partial unsafe ref out params required;" +
                "1F:true false;" +
                "1B:null;" +
                "11:undefined;" +
                "14:nullptr;" +
                "2D:this;" +
                "25:super;" +
                "28:base;" +
                "3E:int float bool void;" +
                "3A:string object;" +
                "3C:long short char double;" +
                "32:array mixed callable iterable never;" +
                "34:auto signed unsigned wchar_t char8_t char16_t char32_t;" +
                "38:uint ulong ushort byte sbyte decimal nint nuint dynamic"

        private val kwWords = arrayOfNulls<String>(KW_TABLE_SIZE)
        private val kwPacked = ByteArray(KW_TABLE_SIZE)

        private val kwInit: Boolean = run {
            var i = 0
            val n = KW_SPEC.length
            while (i < n) {
                val code = (Character.digit(KW_SPEC[i], 16) shl 4) or Character.digit(KW_SPEC[i + 1], 16)
                i += 3 // skip "XX:"
                while (i < n) {
                    var end = i
                    while (end < n && KW_SPEC[end] != ' ' && KW_SPEC[end] != ';') end++
                    val w = KW_SPEC.substring(i, end)
                    var slot = hashRange(w, 0, w.length, false) and KW_TABLE_MASK
                    while (kwWords[slot] != null) slot = (slot + 1) and KW_TABLE_MASK
                    kwWords[slot] = w
                    kwPacked[slot] = code.toByte()
                    if (end >= n || KW_SPEC[end] == ';') {
                        i = end + 1
                        break
                    }
                    i = end + 1
                }
            }
            true
        }

        @JvmStatic
        private fun hashRange(text: CharSequence, start: Int, end: Int, foldCase: Boolean): Int {
            val len = end - start
            var c0 = text[start].code
            var c1 = text[start + 1].code
            var c2 = text[end - 1].code
            if (foldCase) {
                if (c0 in 'A'.code..'Z'.code) c0 += 32
                if (c1 in 'A'.code..'Z'.code) c1 += 32
                if (c2 in 'A'.code..'Z'.code) c2 += 32
            }
            val h = (c0 * 31 + c1) * 31 + c2 + len * 131
            return h xor (h ushr 7)
        }

        @JvmStatic
        private fun equalsRange(word: String, text: CharSequence, start: Int, len: Int, foldCase: Boolean): Boolean {
            if (word.length != len) return false
            if (!foldCase) {
                if (text is String && start == 0) return word == text
                for (i in 0 until len) if (word[i] != text[start + i]) return false
                return true
            }
            for (i in 0 until len) {
                var c = text[start + i].code
                if (c in 'A'.code..'Z'.code) c += 32
                if (word[i].code != c) return false
            }
            return true
        }

        /** Zero-allocation open-addressed lookup directly over a `CharSequence` slice. */
        @JvmStatic
        private fun lookupKeywordRoleOrdinal(text: CharSequence, start: Int, end: Int, familyOrd: Int): Int {
            val len = end - start
            if (len < MIN_TOKEN_LEN || len > MAX_TOKEN_LEN) return -1
            @Suppress("UNUSED_VARIABLE")
            val ready = kwInit
            val fold = familyOrd == 1 // PHP is case-insensitive
            var slot = hashRange(text, start, end, fold) and KW_TABLE_MASK
            val words = kwWords
            while (true) {
                val w = words[slot] ?: return -1
                if (equalsRange(w, text, start, len, fold)) {
                    val packed = kwPacked[slot].toInt() and 0xFF
                    return if ((packed and (1 shl familyOrd)) != 0) packed ushr 4 else -1
                }
                slot = (slot + 1) and KW_TABLE_MASK
            }
        }


        private val ROLES = TokenRole.entries.toTypedArray()
        private val ROLE_ATTRS = Array(ROLES.size) { ROLES[it].attributes }

        internal val HIGHLIGHTERS_KEY: Key<List<RangeHighlighter>> =
            Key.create("io.github.alibi85.bladerunner.keywordBalanceHighlighters")

        @JvmStatic
        internal fun familyForExtension(ext: String): LangFamily? =
            when (ext.lowercase(Locale.ROOT)) {
                "ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs" -> LangFamily.JS_TS
                "php", "phtml" -> LangFamily.PHP
                "c", "cc", "cpp", "cxx", "h", "hh", "hpp", "hxx", "m", "mm" -> LangFamily.C_CPP
                "cs" -> LangFamily.CSHARP
                else -> null
            }

        @JvmStatic
        internal fun classifyKeyword(word: String, family: LangFamily): TokenRole? {
            val ord = lookupKeywordRoleOrdinal(word, 0, word.length, family.ordinal)
            return if (ord >= 0) ROLES[ord] else null
        }

        @JvmStatic
        fun clearAllEditors() = RainbowBracketHighlightingPass.clearAllEditorsForKey(HIGHLIGHTERS_KEY)
    }
}
