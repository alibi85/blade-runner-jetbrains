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
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiFile
import io.github.alibi85.bladerunner.ui.BladeRunnerGlowService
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
        if (editor.isDisposed || !isEligibleEditor(editor)) return null
        return RainbowBracketHighlightingPass(psiFile.project, editor)
    }

    companion object {
        fun isEligibleEditor(editor: Editor): Boolean {
            if (editor.isDisposed) return false
            return editor.editorKind != EditorKind.CONSOLE
        }
    }
}

/**
 * Background, cancellable, dumb-aware [TextEditorHighlightingPass] that scans nested
 * brackets off the EDT and incrementally reconciles [RangeHighlighter]s on the editor's
 * [com.intellij.openapi.editor.markup.MarkupModel] during [doApplyInformationToEditor].
 *
 * Uses exclusively stable, public IntelliJ Platform APIs (zero experimental, internal,
 * or deprecated calls) and yields automatically when a third-party Rainbow Brackets plugin
 * is enabled.
 */
class RainbowBracketHighlightingPass(
    project: Project,
    private val editor: Editor,
) : TextEditorHighlightingPass(project, editor.document, false), DumbAware {

    @Volatile
    private var collectedSpans: List<RainbowBracketScanner.BracketSpan> = emptyList()

    override fun doCollectInformation(progress: ProgressIndicator) {
        if (myProject.isDisposed || editor.isDisposed) {
            collectedSpans = emptyList()
            return
        }

        val textLength = myDocument.textLength
        if (!BladeRunnerGlowService.getInstance().isRainbowBracketsActive() ||
            textLength == 0 ||
            textLength > RainbowBracketScanner.MAX_DOCUMENT_LENGTH
        ) {
            collectedSpans = emptyList()
            return
        }

        val text = myDocument.charsSequence
        val skipRanges = collectSkipRanges(editor, textLength)
        var rangeIdx = 0
        collectedSpans = RainbowBracketScanner.computeBracketSpans(
            text = text,
            checkCanceled = { ProgressManager.checkCanceled() },
        ) { offset ->
            while (rangeIdx < skipRanges.size && skipRanges[rangeIdx].second <= offset) {
                rangeIdx++
            }
            rangeIdx < skipRanges.size &&
                offset >= skipRanges[rangeIdx].first &&
                offset < skipRanges[rangeIdx].second
        }
    }

    override fun doApplyInformationToEditor() {
        if (myProject.isDisposed || editor.isDisposed) return
        applySpansToEditor(editor, collectedSpans)
    }

    private fun collectSkipRanges(editor: Editor, textLength: Int): List<Pair<Int, Int>> {
        if (textLength == 0) return emptyList()
        val iterator = try {
            editor.highlighter.createIterator(0)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return emptyList()
        }
        val ranges = ArrayList<Pair<Int, Int>>()
        var steps = 0
        while (!iterator.atEnd()) {
            if ((steps++ and 1023) == 0) ProgressManager.checkCanceled()
            val start = iterator.start
            val end = iterator.end
            if (start >= textLength) break
            val tokenName = iterator.tokenType?.toString()
            val fg = try {
                iterator.textAttributes.foregroundColor?.rgb
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (RainbowBracketScanner.shouldSkipToken(tokenName, fg)) {
                ranges.add(start to end.coerceAtMost(textLength))
            }
            iterator.advance()
        }
        return ranges
    }

    companion object {
        internal val HIGHLIGHTERS_KEY: Key<List<RangeHighlighter>> =
            Key.create("io.github.alibi85.bladerunner.rainbowBracketHighlighters")

        private const val LAYER: Int = HighlighterLayer.ADDITIONAL_SYNTAX + 1

        /**
         * Reconciles [spans] against existing Blade Runner bracket highlighters on [editor],
         * reusing valid highlighters whose offset and attributes are unchanged to minimize
         * markup churn on edits.
         */
        internal fun applySpansToEditor(
            editor: Editor,
            spans: List<RainbowBracketScanner.BracketSpan>,
        ) {
            if (editor.isDisposed) return
            val markup = editor.markupModel
            val existing = editor.getUserData(HIGHLIGHTERS_KEY).orEmpty()

            if (spans.isEmpty()) {
                for (hl in existing) {
                    if (hl.isValid) markup.removeHighlighter(hl)
                }
                if (existing.isNotEmpty()) {
                    editor.putUserData(HIGHLIGHTERS_KEY, null)
                }
                return
            }

            // Index reusable valid highlighters by startOffset (only 1-char exact-range highlighters)
            val textLength = editor.document.textLength
            val reusableByOffset = HashMap<Int, RangeHighlighter>(existing.size * 2)
            for (hl in existing) {
                if (!hl.isValid) continue
                if (hl.endOffset - hl.startOffset == 1) {
                    val prev = reusableByOffset.put(hl.startOffset, hl)
                    if (prev != null) markup.removeHighlighter(prev)
                } else {
                    markup.removeHighlighter(hl)
                }
            }

            val fresh = ArrayList<RangeHighlighter>(spans.size)
            for (span in spans) {
                if (span.offset < 0 || span.offset + 1 > textLength) continue
                val attrs = RainbowBracketScanner.attributesFor(span)
                val reused = reusableByOffset[span.offset]
                if (reused != null && reused.getTextAttributes(editor.colorsScheme) == attrs) {
                    reusableByOffset.remove(span.offset)
                    fresh.add(reused)
                } else {
                    if (reused != null) {
                        reusableByOffset.remove(span.offset)
                        markup.removeHighlighter(reused)
                    }
                    fresh.add(
                        markup.addRangeHighlighter(
                            span.offset,
                            span.offset + 1,
                            LAYER,
                            attrs,
                            HighlighterTargetArea.EXACT_RANGE,
                        ),
                    )
                }
            }

            for (stale in reusableByOffset.values) {
                if (stale.isValid) markup.removeHighlighter(stale)
            }
            editor.putUserData(HIGHLIGHTERS_KEY, fresh)
        }

        fun clearEditor(editor: Editor) {
            applySpansToEditor(editor, emptyList())
        }

        fun clearAllEditors() {
            for (editor in EditorFactory.getInstance().allEditors) {
                if (!editor.isDisposed) {
                    clearEditor(editor)
                }
            }
        }
    }
}
