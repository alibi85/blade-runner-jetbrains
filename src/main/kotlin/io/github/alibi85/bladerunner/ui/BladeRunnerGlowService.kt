package io.github.alibi85.bladerunner.ui

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.ide.PowerSaveMode
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.EditorGutterComponentEx
import com.intellij.openapi.editor.impl.EditorComponentImpl
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.ui.JBSwingUtilities
import io.github.alibi85.bladerunner.BladeRunnerPalette
import io.github.alibi85.bladerunner.highlighting.RainbowBracketHighlightingPass
import io.github.alibi85.bladerunner.highlighting.RainbowBracketScanner
import io.github.alibi85.bladerunner.render.GlyphGlowAtlas
import io.github.alibi85.bladerunner.render.MacDisplayGamutDetector
import io.github.alibi85.bladerunner.render.MacEditorP3LayerManager
import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import java.awt.Component
import java.awt.Window
import javax.swing.SwingUtilities
import kotlin.math.ceil

@Service(Service.Level.APP)
class BladeRunnerGlowService : Disposable {

    val atlas: GlyphGlowAtlas = GlyphGlowAtlas()
    private val p3LayerManager: MacEditorP3LayerManager? = if (SystemInfo.isMac) MacEditorP3LayerManager() else null

    private val lock = Any()
    private var installed = false
    private var disposed = false
    private var hookDisposable: Disposable? = null

    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            if (disposed || !isGlowActive()) return

            val doc = event.document
            val startOffset = event.offset.coerceIn(0, doc.textLength)
            val endOffset = (event.offset + maxOf(event.newLength, 1)).coerceIn(startOffset, doc.textLength)
            val startLine = doc.getLineNumber(startOffset)
            val endLine = doc.getLineNumber(endOffset)

            for (editor in EditorFactory.getInstance().getEditors(doc)) {
                val component = editor.contentComponent
                if (!component.isShowing) continue
                val fontSize = editor.colorsScheme.editorFontSize2D
                val pad = ceil(fontSize * BladeRunnerPalette.MAX_OUTER_R * 3.0).toInt() + 2
                val yTop = (editor.logicalPositionToXY(LogicalPosition(startLine, 0)).y - pad).coerceAtLeast(0)
                val yBottom = editor.logicalPositionToXY(LogicalPosition(endLine, 0)).y + editor.lineHeight + pad
                component.repaint(0, yTop, component.width, (yBottom - yTop).coerceAtLeast(editor.lineHeight))
            }
        }
    }

    fun ensureInstalled(syncNativeP3: Boolean = true) {
        val app = ApplicationManager.getApplication() ?: return
        if (app.isHeadlessEnvironment) return

        synchronized(lock) {
            if (installed || disposed) return
            installed = true
            val parent = Disposer.newDisposable("BladeRunnerGlowHook")
            hookDisposable = parent

            val cgDisposable = JBSwingUtilities.addGlobalCGTransform { component, graphics ->
                if (disposed) {
                    graphics
                } else {
                    BladeRunnerGlowGraphics2D.wrapOrRetarget(
                        graphics = graphics,
                        atlas = atlas,
                        settings = { BladeRunnerSettings.getInstance().state },
                        isActive = { isGlowActive() },
                        target = classifyTarget(component),
                        isSchemeActive = { isSchemeMatched() },
                        componentConfig = component.graphicsConfiguration,
                        isNativeP3 = p3LayerManager?.isNativeP3ActiveFor(component) == true,
                    )
                }
            }
            Disposer.register(parent, cgDisposable)
            EditorFactory.getInstance().eventMulticaster.addDocumentListener(documentListener, parent)
            p3LayerManager?.install(parent, initialSync = syncNativeP3) { isNativeP3Active() }
        }
    }

    fun isSchemeMatched(): Boolean {
        val schemeName = EditorColorsManager.getInstance().globalScheme.name
        return BladeRunnerPalette.isBladeRunnerScheme(schemeName)
    }

    fun isGlowActive(): Boolean {
        if (disposed) return false
        ApplicationManager.getApplication() ?: return false
        if (PowerSaveMode.isEnabled()) return false
        if (!BladeRunnerSettings.getInstance().state.enabled) return false
        return isSchemeMatched()
    }

    fun hasThirdPartyRainbowBracketsPlugin(): Boolean =
        RainbowBracketScanner.isAnyPluginEnabled { id ->
            val pluginId = PluginId.getId(id)
            PluginManagerCore.isPluginInstalled(pluginId) && !PluginManagerCore.isDisabled(pluginId)
        }

    fun isNativeP3Active(): Boolean {
        if (disposed) return false
        ApplicationManager.getApplication() ?: return false
        if (PowerSaveMode.isEnabled()) return false
        if (!BladeRunnerSettings.getInstance().state.nativeP3) return false
        return isSchemeMatched()
    }

    fun syncNativeP3() {
        p3LayerManager?.syncAllWindows()
    }

    fun isRainbowBracketsActive(): Boolean {
        if (disposed) return false
        ApplicationManager.getApplication() ?: return false
        if (!isSchemeMatched()) return false
        return !hasThirdPartyRainbowBracketsPlugin()
    }

    fun refresh(clearAtlas: Boolean = false) {
        if (clearAtlas) atlas.clear()
        if (SystemInfo.isMac) MacDisplayGamutDetector.invalidateCache()
        val app = ApplicationManager.getApplication() ?: return
        if (!app.isDisposed && !isRainbowBracketsActive()) {
            if (app.isDispatchThread) {
                RainbowBracketHighlightingPass.clearAllEditors()
            } else {
                app.invokeLater {
                    if (!isRainbowBracketsActive()) {
                        RainbowBracketHighlightingPass.clearAllEditors()
                    }
                }
            }
        }
        p3LayerManager?.syncAllWindows()
        restartHighlightingPasses("BladeRunnerRefresh")
        if (app.isHeadlessEnvironment) return
        app.invokeLater {
            for (window in Window.getWindows()) {
                repaintWindowAndEditors(window)
            }
        }
    }

    fun restartHighlightingPasses(reason: String = "BladeRunnerHighlightingChanged") {
        val app = ApplicationManager.getApplication() ?: return
        if (app.isDisposed) return
        val projects = ProjectManager.getInstance().openProjects
        for (project in projects) {
            if (!project.isDisposed) {
                DaemonCodeAnalyzer.getInstance(project).restart(reason)
            }
        }
    }

    private fun classifyTarget(component: Component): GlowTarget {
        var current: Component? = component
        while (current != null) {
            if (current is EditorComponentImpl) {
                return if (current.editor.editorKind == EditorKind.CONSOLE) GlowTarget.CONSOLE else GlowTarget.EDITOR
            }
            if (current is EditorGutterComponentEx) {
                return GlowTarget.EDITOR
            }
            current = current.parent
        }
        return GlowTarget.UI
    }

    override fun dispose() {
        synchronized(lock) {
            if (disposed) return
            disposed = true
            hookDisposable?.let { Disposer.dispose(it) }
            hookDisposable = null
            installed = false
            atlas.clear()
        }
        val app = ApplicationManager.getApplication()
        if (app != null && !app.isDisposed) {
            if (app.isDispatchThread) {
                RainbowBracketHighlightingPass.clearAllEditors()
            } else {
                app.invokeLater { RainbowBracketHighlightingPass.clearAllEditors() }
            }
        }
        restartHighlightingPasses("BladeRunnerDispose")
    }

    companion object {
        fun getInstance(): BladeRunnerGlowService =
            ApplicationManager.getApplication().getService(BladeRunnerGlowService::class.java)

        /**
         * Repaints [window] and explicitly invokes `repaint()` on each showing editor's
         * `contentComponent` inside [window] so `2026.3`'s `EditorPainterCache` invalidates
         * cached line-band tiles when glow or native Display P3 state changes.
         */
        fun repaintWindowAndEditors(window: Window) {
            if (!window.isDisplayable) return
            window.repaint()
            val factory = try {
                EditorFactory.getInstance()
            } catch (_: Throwable) {
                null
            } ?: return
            for (editor in factory.allEditors) {
                if (editor.isDisposed) continue
                val comp = editor.contentComponent
                if (comp.isShowing && SwingUtilities.getWindowAncestor(comp) === window) {
                    comp.repaint()
                }
            }
        }
    }
}
