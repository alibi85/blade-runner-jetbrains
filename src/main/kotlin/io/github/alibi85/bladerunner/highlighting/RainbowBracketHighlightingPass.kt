package io.github.alibi85.bladerunner.highlighting

import com.intellij.codeHighlighting.Pass
import com.intellij.codeHighlighting.TextEditorHighlightingPass
import com.intellij.codeHighlighting.TextEditorHighlightingPassFactory
import com.intellij.codeHighlighting.TextEditorHighlightingPassFactoryRegistrar
import com.intellij.codeHighlighting.TextEditorHighlightingPassRegistrar
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import io.github.alibi85.bladerunner.ui.BladeRunnerGlowService
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException

/**
 * Registers Blade Runner's background rainbow-bracket highlighting pass with IntelliJ's
 * [com.intellij.codeInsight.daemon.DaemonCodeAnalyzer].
 */
class RainbowBracketHighlightingPassFactory :
    TextEditorHighlightingPassFactory,
    TextEditorHighlightingPassFactoryRegistrar,
    DumbAware {

    override fun registerHighlightingPassFactory(
        registrar: TextEditorHighlightingPassRegistrar,
        project: Project,
    ) {
        registrar.registerTextEditorHighlightingPass(
            this,
            TextEditorHighlightingPassRegistrar.Anchor.LAST,
            Pass.UPDATE_ALL,
            false,
            false,
        )
    }

    override fun createHighlightingPass(
        psiFile: PsiFile,
        editor: Editor,
    ): TextEditorHighlightingPass? {
        if (editor.isDisposed || editor.editorKind == EditorKind.CONSOLE) return null
        return RainbowBracketHighlightingPass(psiFile.project, editor)
    }
}

/**
 * Background, cancellable, dumb-aware [TextEditorHighlightingPass] that scans nested
 * brackets off the EDT and incrementally reconciles [RangeHighlighter]s on the editor's
 * [com.intellij.openapi.editor.markup.MarkupModel] during [doApplyInformationToEditor].
 */
class RainbowBracketHighlightingPass(
    project: Project,
    private val editor: Editor,
) : TextEditorHighlightingPass(project, editor.document, false), DumbAware {

    @Volatile
    private var collectedSpans: LongArray = EMPTY_LONG_ARRAY

    override fun doCollectInformation(progress: ProgressIndicator) {
        if (myProject.isDisposed || editor.isDisposed) {
            collectedSpans = EMPTY_LONG_ARRAY
            return
        }

        val textLength = myDocument.textLength
        if (!BladeRunnerGlowService.getInstance().isRainbowBracketsActive() ||
            textLength == 0 ||
            textLength > RainbowBracketScanner.MAX_DOCUMENT_LENGTH
        ) {
            collectedSpans = EMPTY_LONG_ARRAY
            return
        }

        val skipRanges = collectPackedSkipRanges(editor, textLength)
        collectedSpans = RainbowBracketScanner.computeBracketSpansPacked(
            text = myDocument.charsSequence,
            skipRanges = skipRanges,
            checkCanceled = CHECK_CANCELED,
        )
    }

    override fun doApplyInformationToEditor() {
        if (myProject.isDisposed || editor.isDisposed) return
        applySpansToEditor(editor, collectedSpans)
    }

    private fun collectPackedSkipRanges(editor: Editor, textLength: Int): LongArray {
        if (textLength == 0) return EMPTY_LONG_ARRAY
        val iterator = try {
            editor.highlighter.createIterator(0)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return EMPTY_LONG_ARRAY
        }
        var ranges = LongArray(64)
        var size = 0
        val tokenDecisionCache = IdentityHashMap<IElementType, Boolean>(32)
        var steps = 0
        while (!iterator.atEnd()) {
            if ((steps++ and 1023) == 0) ProgressManager.checkCanceled()
            val start = iterator.start
            val end = iterator.end
            if (start >= textLength) break
            val fgColor = try {
                iterator.textAttributes.foregroundColor
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            var skip = false
            if (fgColor != null) {
                val rgb = fgColor.rgb and 0xFFFFFF
                skip = rgb == 0x606870 || rgb == 0xFCEEA8
            }
            if (!skip) {
                val tokenType = iterator.tokenType
                if (tokenType != null) {
                    val cached = tokenDecisionCache[tokenType]
                    skip = if (cached != null) {
                        cached
                    } else {
                        RainbowBracketScanner.matchesSkipTokenName(tokenType.toString()).also {
                            tokenDecisionCache[tokenType] = it
                        }
                    }
                }
            }
            if (skip) {
                val clampedEnd = end.coerceAtMost(textLength)
                if (size > 0 && (ranges[size - 1] and 0xFFFFFFFFL).toInt() >= start) {
                    val prevStart = ranges[size - 1] ushr 32
                    ranges[size - 1] = (prevStart shl 32) or (clampedEnd.toLong() and 0xFFFFFFFFL)
                } else {
                    if (size == ranges.size) ranges = ranges.copyOf(ranges.size * 2)
                    ranges[size++] = packRange(start, clampedEnd)
                }
            }
            iterator.advance()
        }
        return if (size == 0) EMPTY_LONG_ARRAY else ranges.copyOf(size)
    }

    companion object {
        private val EMPTY_LONG_ARRAY = LongArray(0)
        private val CHECK_CANCELED: () -> Unit = { ProgressManager.checkCanceled() }

        internal val HIGHLIGHTERS_KEY: Key<List<RangeHighlighter>> =
            Key.create("io.github.alibi85.bladerunner.rainbowBracketHighlighters")

        private const val LAYER: Int = HighlighterLayer.ADDITIONAL_SYNTAX + 1

        @JvmStatic
        internal fun applySpansToEditor(
            editor: Editor,
            spans: LongArray,
        ) {
            reconcileRangeHighlighters(
                editor = editor,
                storageKey = HIGHLIGHTERS_KEY,
                layer = LAYER,
                spans = spans,
                attrTable = RainbowBracketScanner.PACKED_ATTR_TABLE,
            )
        }

        @JvmStatic
        fun clearEditor(editor: Editor) = clearEditorForKey(editor, HIGHLIGHTERS_KEY)

        @JvmStatic
        fun clearAllEditors() = clearAllEditorsForKey(HIGHLIGHTERS_KEY)

        /**
         * Shared incremental range-highlighter reconciliation helper used by both
         * [RainbowBracketHighlightingPass] and [KeywordBalanceHighlightingPass].
         */
        @JvmStatic
        internal fun reconcileRangeHighlighters(
            editor: Editor,
            storageKey: Key<List<RangeHighlighter>>,
            layer: Int,
            spans: LongArray,
            attrTable: Array<TextAttributes>,
        ) {
            if (editor.isDisposed) return
            val markup = editor.markupModel
            val existing = editor.getUserData(storageKey).orEmpty()
            val count = spans.size

            if (count == 0) {
                for (hl in existing) {
                    if (hl.isValid) markup.removeHighlighter(hl)
                }
                if (existing.isNotEmpty()) {
                    editor.putUserData(storageKey, null)
                }
                return
            }

            val textLength = editor.document.textLength
            val scheme = editor.colorsScheme
            val reusable = HashMap<Long, RangeHighlighter>(existing.size * 2)
            for (hl in existing) {
                if (!hl.isValid) continue
                val key = packRange(hl.startOffset, hl.endOffset)
                val prev = reusable.put(key, hl)
                if (prev != null) markup.removeHighlighter(prev)
            }

            val fresh = ArrayList<RangeHighlighter>(count)
            for (i in 0 until count) {
                val packed = spans[i]
                val s = (packed ushr 12).toInt()
                val e = s + ((packed ushr 4).toInt() and 0xFF)
                if (s < 0 || e > textLength || e <= s) continue
                val attrs = attrTable[(packed and 0xFL).toInt()]
                val key = packRange(s, e)
                val reused = reusable.remove(key)
                if (reused != null && reused.getTextAttributes(scheme) == attrs) {
                    fresh.add(reused)
                } else {
                    if (reused != null) markup.removeHighlighter(reused)
                    fresh.add(markup.addRangeHighlighter(s, e, layer, attrs, HighlighterTargetArea.EXACT_RANGE))
                }
            }

            for (stale in reusable.values) {
                if (stale.isValid) markup.removeHighlighter(stale)
            }
            editor.putUserData(storageKey, fresh)
        }

        @JvmStatic
        internal fun packRange(start: Int, end: Int): Long =
            (start.toLong() shl 32) or (end.toLong() and 0xFFFFFFFFL)

        @JvmStatic
        internal fun clearAllEditorsForKey(storageKey: Key<List<RangeHighlighter>>) {
            for (editor in EditorFactory.getInstance().allEditors) {
                if (!editor.isDisposed) {
                    clearEditorForKey(editor, storageKey)
                }
            }
        }

        @JvmStatic
        internal fun clearEditorForKey(editor: Editor, storageKey: Key<List<RangeHighlighter>>) {
            if (editor.isDisposed) return
            val existing = editor.getUserData(storageKey) ?: return
            val markup = editor.markupModel
            for (hl in existing) {
                if (hl.isValid) markup.removeHighlighter(hl)
            }
            editor.putUserData(storageKey, null)
        }

    }
}
