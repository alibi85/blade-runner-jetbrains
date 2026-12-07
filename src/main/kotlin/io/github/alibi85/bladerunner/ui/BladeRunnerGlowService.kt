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
import io.github.alibi85.bladerunner.highlighting.KeywordBalanceHighlightingPass
import io.github.alibi85.bladerunner.highlighting.RainbowBracketHighlightingPass
import io.github.alibi85.bladerunner.highlighting.RainbowBracketScanner
import io.github.alibi85.bladerunner.render.GlowMaskRenderer
import io.github.alibi85.bladerunner.render.GlyphGlowAtlas
import io.github.alibi85.bladerunner.render.MacDisplayGamutDetector
import io.github.alibi85.bladerunner.render.MacEditorP3LayerManager
import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import java.awt.Component
import java.awt.Window
import javax.swing.SwingUtilities
import kotlin.math.ceil

@Service(Service.Level.APP)
class BladeRunnerGlowService : Disposable, DocumentListener {

    val atlas: GlyphGlowAtlas = GlyphGlowAtlas()
    private val p3LayerManager: MacEditorP3LayerManager? = if (SystemInfo.isMac) MacEditorP3LayerManager() else null

    private val lock = Any()
    private var installed = false
    @Volatile
    private var disposed = false
    @Volatile
    private var cachedSchemeMatched = false
    @Volatile
    private var cachedPowerSave = false
    @Volatile
    private var flagsPrimed = false
    private var hookDisposable: Disposable? = null

    // Singleton lambdas avoid allocating 3 closures per Swing component paint.
    private val settingsProvider: () -> BladeRunnerSettings.State = { BladeRunnerSettings.cachedState }
    private val glowActiveProvider: () -> Boolean = {
        !disposed && cachedSchemeMatched && !cachedPowerSave && BladeRunnerSettings.cachedState.enabled
    }
    private val schemeActiveProvider: () -> Boolean = { !disposed && cachedSchemeMatched }

    override fun documentChanged(event: DocumentEvent) {
        if (disposed || !glowActiveProvider()) return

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

    private fun refreshCachedFlags() {
        val app = ApplicationManager.getApplication() ?: return
        if (app.isDisposed) return
        cachedSchemeMatched = BladeRunnerPalette.isBladeRunnerScheme(EditorColorsManager.getInstance().globalScheme.name)
        cachedPowerSave = PowerSaveMode.isEnabled()
        BladeRunnerSettings.cachedState = BladeRunnerSettings.getInstance().state
        flagsPrimed = true
    }

    fun ensureInstalled(syncNativeP3: Boolean = true) {
        val app = ApplicationManager.getApplication() ?: return
        if (app.isHeadlessEnvironment) return

        synchronized(lock) {
            if (installed || disposed) return
            installed = true
            refreshCachedFlags()
            val parent = Disposer.newDisposable("BladeRunnerGlowHook")
            hookDisposable = parent

            val cgDisposable = JBSwingUtilities.addGlobalCGTransform { component, graphics ->
                if (disposed || !cachedSchemeMatched) {
                    val existing = BladeRunnerGlowGraphics2D.find(graphics)
                    existing?.delegate ?: graphics
                } else {
                    val target = classifyTarget(component)
                    if (target == GlowTarget.UI) {
                        val existing = BladeRunnerGlowGraphics2D.find(graphics)
                        existing?.delegate ?: graphics
                    } else {
                        BladeRunnerGlowGraphics2D.wrapOrRetarget(
                            graphics = graphics,
                            atlas = atlas,
                            settings = settingsProvider,
                            isActive = glowActiveProvider,
                            target = target,
                            isSchemeActive = schemeActiveProvider,
                            componentConfig = component.graphicsConfiguration,
                            isNativeP3 = p3LayerManager?.isNativeP3ActiveFor(component) == true,
                        )
                    }
                }
            }
            Disposer.register(parent, cgDisposable)
            EditorFactory.getInstance().eventMulticaster.addDocumentListener(this, parent)
            p3LayerManager?.install(parent, initialSync = syncNativeP3) { isNativeP3Active() }
        }
    }

    fun isSchemeMatched(): Boolean {
        val matched = BladeRunnerPalette.isBladeRunnerScheme(EditorColorsManager.getInstance().globalScheme.name)
        cachedSchemeMatched = matched
        return matched
    }

    fun isGlowActive(): Boolean {
        if (disposed) return false
        ApplicationManager.getApplication() ?: return false
        if (!flagsPrimed) refreshCachedFlags()
        val powerSave = PowerSaveMode.isEnabled().also { cachedPowerSave = it }
        if (powerSave) return false
        val st = BladeRunnerSettings.getInstance().state.also { BladeRunnerSettings.cachedState = it }
        if (!st.enabled) return false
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
        val powerSave = PowerSaveMode.isEnabled().also { cachedPowerSave = it }
        if (powerSave) return false
        val st = BladeRunnerSettings.getInstance().state.also { BladeRunnerSettings.cachedState = it }
        if (!st.nativeP3) return false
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

    fun isKeywordBalanceActive(): Boolean {
        if (disposed) return false
        ApplicationManager.getApplication() ?: return false
        return isSchemeMatched()
    }

    fun refresh(clearAtlas: Boolean = false) {
        if (clearAtlas) atlas.clear()
        if (SystemInfo.isMac) MacDisplayGamutDetector.invalidateCache()
        val app = ApplicationManager.getApplication() ?: return
        if (app.isDisposed) return
        refreshCachedFlags()
        val clearRainbow = !isRainbowBracketsActive()
        val clearKw = !isKeywordBalanceActive()
        if (clearRainbow || clearKw) {
            val task = Runnable {
                if (clearRainbow && !isRainbowBracketsActive()) RainbowBracketHighlightingPass.clearAllEditors()
                if (clearKw && !isKeywordBalanceActive()) KeywordBalanceHighlightingPass.clearAllEditors()
            }
            if (app.isDispatchThread) task.run() else app.invokeLater(task)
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
        for (project in ProjectManager.getInstance().openProjects) {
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
            cachedSchemeMatched = false
            hookDisposable?.let { Disposer.dispose(it) }
            hookDisposable = null
            installed = false
            atlas.clear()
        }
        val app = ApplicationManager.getApplication()
        if (app != null && !app.isDisposed) {
            val clear = Runnable {
                RainbowBracketHighlightingPass.clearAllEditors()
                KeywordBalanceHighlightingPass.clearAllEditors()
                BladeRunnerGlowGraphics2D.clearThreadScratch()
                GlowMaskRenderer.clearThreadWorkspace()
            }
            if (app.isDispatchThread) clear.run() else app.invokeLater(clear)
        } else {
            BladeRunnerGlowGraphics2D.clearThreadScratch()
            GlowMaskRenderer.clearThreadWorkspace()
        }
        restartHighlightingPasses("BladeRunnerDispose")
    }

    companion object {
        @JvmStatic
        fun getInstance(): BladeRunnerGlowService =
            ApplicationManager.getApplication().getService(BladeRunnerGlowService::class.java)

        @JvmStatic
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
