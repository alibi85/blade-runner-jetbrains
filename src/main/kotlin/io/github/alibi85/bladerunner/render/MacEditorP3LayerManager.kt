package io.github.alibi85.bladerunner.render

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.impl.EditorComponentImpl
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.mac.foundation.Foundation
import com.intellij.ui.mac.foundation.ID
import com.intellij.ui.mac.foundation.MacUtil
import java.awt.AWTEvent
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.AWTEventListener
import java.awt.event.ComponentEvent
import java.awt.event.ContainerEvent
import java.awt.event.WindowEvent
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JComponent
import javax.swing.JLayeredPane
import javax.swing.JRootPane
import javax.swing.JScrollBar
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.RootPaneContainer
import javax.swing.SwingUtilities

/**
 * Enables native Display P3 rendering exclusively inside visible JetBrains editor viewports
 * on macOS wide-gamut displays, while keeping all surrounding IDE chrome, icons, images,
 * gutters, webviews, and overlapping lightweight popups in exact sRGB colorimetry.
 *
 * Uses only public Apple AppKit / QuartzCore / CoreImage APIs via IntelliJ's bundled
 * [Foundation] bridge (zero native `.dylib`, zero Objective-C swizzling):
 *  1. Tags the window's `CAMetalLayer` (`MTLLayer`) with `NSColorSpace.displayP3ColorSpace`.
 *  2. Enables `contentView.layerUsesCoreImageFilters = true`.
 *  3. Attaches a non-interactive overlay `CALayer` with `backgroundFilters = [CIColorMatrix]`
 *     carrying the exact D65 linear `sRGB -> Display P3` matrix (CoreImage operates in linear
 *     floating-point space automatically).
 *  4. Masks that overlay to the exact non-overlapping complement of visible editor viewports
 *     (re-including any overlapping lightweight Swing popups, floating editor toolbars, and
 *     inlay child widgets).
 *
 * If any platform condition is unmet or an AppKit call fails, the window stays on (or cleanly
 * reverts to) native sRGB and [BladeRunnerGlowGraphics2D] falls back automatically to
 * [DisplayP3ColorMapper].
 */
class MacEditorP3LayerManager {

    internal enum class ApplyOutcome {
        /** Attach/update committed and became active for the first time (repaint needed). */
        BECAME_ACTIVE,
        /** Attach/update committed while already active. */
        STAYED_ACTIVE,
        /** State was torn down, failed, or manager disposed concurrently — detach native handles. */
        DETACH_NOW,
    }

    internal class WindowState(val window: Window) {
        @Volatile var active: Boolean = false
        @Volatile var failed: Boolean = false
        @Volatile var activeEditors: Set<EditorComponentImpl> = emptySet()
        val syncPending = AtomicBoolean(false)

        // Guarded by synchronized(this)
        var wantActive: Boolean = false
        var attachInFlight: Boolean = false
        var lastWidth: Int = -1
        var lastHeight: Int = -1
        var lastMaskRects: List<Rectangle> = emptyList()
        val generation = AtomicLong(0L)

        // AppKit main-thread-only native handles (retained while attached)
        var attachedContentView: ID = ID.NIL
        var attachedMtlLayer: ID = ID.NIL
        var savedColorspace: ID = ID.NIL
        var savedColorspaceRetained: Boolean = false
        var overlayLayer: ID = ID.NIL
        var maskRootLayer: ID = ID.NIL
        val maskPieceLayers = ArrayList<ID>(8)
        var disabledActionsDict: ID = ID.NIL
        var whiteCgColor: ID = ID.NIL
    }

    private val states = ConcurrentHashMap<Window, WindowState>()
    internal val activeWindowCount = AtomicInteger(0)

    @Volatile private var isEnabledProvider: () -> Boolean = { false }
    @Volatile private var installed: Boolean = false
    @Volatile private var disposed: Boolean = false

    private val awtListener = AWTEventListener { event ->
        if (disposed || !installed) return@AWTEventListener
        val window = resolveEventWindow(event) ?: return@AWTEventListener
        when (event.id) {
            WindowEvent.WINDOW_CLOSED -> teardownWindow(window, repaint = false, removeState = true)
            ComponentEvent.COMPONENT_MOVED,
            ComponentEvent.COMPONENT_RESIZED -> {
                if (!shouldIgnoreGeometryEvent(event, window)) {
                    scheduleSync(window)
                }
            }
            WindowEvent.WINDOW_OPENED,
            WindowEvent.WINDOW_ACTIVATED,
            WindowEvent.WINDOW_DEICONIFIED,
            WindowEvent.WINDOW_STATE_CHANGED,
            ComponentEvent.COMPONENT_SHOWN,
            ComponentEvent.COMPONENT_HIDDEN,
            ContainerEvent.COMPONENT_ADDED,
            ContainerEvent.COMPONENT_REMOVED -> scheduleSync(window)
        }
    }

    fun install(parentDisposable: Disposable, initialSync: Boolean = true, isEnabled: () -> Boolean) {
        if (!isPlatformEligible()) return
        isEnabledProvider = isEnabled
        if (installed) return
        installed = true
        disposed = false

        val mask = AWTEvent.COMPONENT_EVENT_MASK or
            AWTEvent.CONTAINER_EVENT_MASK or
            AWTEvent.WINDOW_EVENT_MASK
        Toolkit.getDefaultToolkit().addAWTEventListener(awtListener, mask)

        EditorFactory.getInstance().addEditorFactoryListener(
            object : EditorFactoryListener {
                override fun editorCreated(event: EditorFactoryEvent) {
                    val w = SwingUtilities.getWindowAncestor(event.editor.contentComponent)
                    if (w != null) scheduleSync(w) else syncAllWindows()
                }

                override fun editorReleased(event: EditorFactoryEvent) {
                    val w = SwingUtilities.getWindowAncestor(event.editor.contentComponent)
                    if (w != null) scheduleSync(w) else syncAllWindows()
                }
            },
            parentDisposable,
        )

        Disposer.register(parentDisposable) {
            dispose()
        }

        if (initialSync) {
            syncAllWindows()
        }
    }

    fun syncAllWindows() {
        if (!installed || disposed) return
        val app = ApplicationManager.getApplication() ?: return
        if (app.isHeadlessEnvironment || app.isDisposed) return
        val action = Runnable {
            if (disposed) return@Runnable
            val openWindows = Window.getWindows()
            val openSet = Collections.newSetFromMap(IdentityHashMap<Window, Boolean>())
            for (w in openWindows) {
                openSet.add(w)
                if (w.isDisplayable) {
                    syncWindowOnEdt(w)
                } else {
                    teardownWindow(w, repaint = false, removeState = true)
                }
            }
            for (tracked in states.keys.toList()) {
                if (!openSet.contains(tracked)) {
                    teardownWindow(tracked, repaint = false, removeState = true)
                }
            }
        }
        if (SwingUtilities.isEventDispatchThread()) {
            action.run()
        } else {
            SwingUtilities.invokeLater(action)
        }
    }

    /**
     * Fast check invoked on the Swing paint path. Returns `true` strictly for components
     * inside an [EditorComponentImpl] whose owning [Window] currently has the native
     * Display P3 layer + sRGB chrome mask attached.
     */
    fun isNativeP3ActiveFor(component: Component): Boolean {
        if (activeWindowCount.get() == 0 || disposed) return false
        val targetEditor = component as? EditorComponentImpl ?: return false
        val window = SwingUtilities.getWindowAncestor(targetEditor) ?: return false
        val state = states[window] ?: return false
        if (!state.active) return false
        return state.activeEditors.contains(targetEditor)
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        installed = false
        try {
            Toolkit.getDefaultToolkit().removeAWTEventListener(awtListener)
        } catch (_: Throwable) {
        }
        val windowsToRepaint = ArrayList<Window>()
        for (window in states.keys.toList()) {
            // Repaint directly on EDT instead of posting a PluginClassLoader lambda from AppKit after unload.
            val wasActive = teardownWindow(window, repaint = false, removeState = true)
            if (wasActive && window.isDisplayable) {
                windowsToRepaint.add(window)
            }
        }
        if (windowsToRepaint.isNotEmpty()) {
            if (SwingUtilities.isEventDispatchThread()) {
                for (window in windowsToRepaint) {
                    repaintWindowAndEditors(window)
                }
            } else {
                for (window in windowsToRepaint) {
                    window.repaint()
                }
            }
        }
    }

    private fun scheduleSync(window: Window) {
        if (disposed || !installed || !window.isDisplayable) return
        if (window !is RootPaneContainer) return
        if (!window.isShowing && !states.containsKey(window)) return
        val state = states.computeIfAbsent(window) { WindowState(it) }
        if (state.failed) return
        if (!state.syncPending.compareAndSet(false, true)) return
        SwingUtilities.invokeLater {
            state.syncPending.set(false)
            if (!disposed && installed) {
                syncWindowOnEdt(window)
            }
        }
    }

    private fun syncWindowOnEdt(window: Window) {
        val existing = states[window]
        if (disposed || !window.isDisplayable || !window.isShowing || window !is RootPaneContainer) {
            if (existing != null) {
                // Drop hidden non-failed windows/heavyweight popups so states does not prevent GC.
                teardownWindow(window, repaint = false, removeState = !window.isDisplayable || !existing.failed)
            }
            return
        }
        if (existing != null && existing.failed) return

        val enabled = try {
            isEnabledProvider()
        } catch (_: Throwable) {
            false
        }
        if (!enabled || !MacDisplayGamutDetector.isWideGamut(window.graphicsConfiguration, null)) {
            if (existing != null && isActiveOrPending(existing)) {
                teardownWindow(window, repaint = true, removeState = false)
            }
            return
        }

        val rootPane = window.rootPane
        val rootW = rootPane.width
        val rootH = rootPane.height
        if (rootW <= 0 || rootH <= 0) {
            if (existing != null && isActiveOrPending(existing)) {
                teardownWindow(window, repaint = false, removeState = false)
            }
            return
        }

        val visibleEditors = ArrayList<EditorComponentImpl>(4)
        val p3Cutouts = ArrayList<Rectangle>(4)
        val srgbExclusions = ArrayList<Rectangle>(4)

        collectEditorCutouts(window, rootPane, visibleEditors, p3Cutouts, srgbExclusions)
        if (p3Cutouts.isEmpty()) {
            if (existing != null && isActiveOrPending(existing)) {
                teardownWindow(window, repaint = true, removeState = false)
            }
            return
        }

        collectPopupExclusions(rootPane, srgbExclusions)
        val maskRects = computeMaskRects(rootW, rootH, p3Cutouts, srgbExclusions)

        val state = existing ?: states.computeIfAbsent(window) { WindowState(it) }
        val editorSet = Collections.newSetFromMap(IdentityHashMap<EditorComponentImpl, Boolean>(visibleEditors.size))
        editorSet.addAll(visibleEditors)

        var editorsChanged = false
        var shouldRepaintNow = false
        val gen = beginApplyLocked(state, editorSet, rootW, rootH, maskRects) { changed, activeNow ->
            editorsChanged = changed
            shouldRepaintNow = changed && activeNow
        }
        if (gen < 0L) {
            if (shouldRepaintNow) repaintWindowAndEditors(window)
            return
        }

        val rectsSnapshot = maskRects
        // Zero early returns between generation increment and executeOnMainThread so a pending teardown is never skipped.
        Foundation.executeOnMainThread(false, false) {
            applyOnAppKitThread(state, gen, rootW, rootH, rectsSnapshot, editorsChanged)
        }
    }

    private fun isActiveOrPending(state: WindowState): Boolean = synchronized(state) {
        state.active || state.attachInFlight || state.wantActive
    }

    /**
     * Records desired geometry and returns a new generation if an AppKit apply must be queued,
     * or `-1L` if the state is disposed/failed or identical geometry is already active / in flight.
     */
    internal fun beginApplyLocked(
        state: WindowState,
        editorSet: Set<EditorComponentImpl>,
        rootW: Int,
        rootH: Int,
        maskRects: List<Rectangle>,
        onEditorsEvaluated: (editorsChanged: Boolean, isActiveNow: Boolean) -> Unit = { _, _ -> },
    ): Long = synchronized(state) {
        if (disposed || state.failed) return -1L
        val editorsChanged = editorSet != state.activeEditors
        state.activeEditors = editorSet
        onEditorsEvaluated(editorsChanged, state.active)

        if (state.wantActive &&
            (state.active || state.attachInFlight) &&
            state.lastWidth == rootW &&
            state.lastHeight == rootH &&
            state.lastMaskRects == maskRects
        ) {
            return -1L
        }

        state.wantActive = true
        state.attachInFlight = true
        state.lastWidth = rootW
        state.lastHeight = rootH
        state.lastMaskRects = maskRects
        return state.generation.incrementAndGet()
    }

    internal fun completeApplyLocked(state: WindowState, gen: Long): ApplyOutcome = synchronized(state) {
        if (disposed || state.failed || !state.wantActive) {
            state.attachInFlight = false
            if (state.active) {
                state.active = false
                decrementActiveWindowCount()
            }
            return ApplyOutcome.DETACH_NOW
        }
        if (state.generation.get() == gen) {
            state.attachInFlight = false
        }
        val becameActive = !state.active
        if (becameActive) {
            state.active = true
            activeWindowCount.incrementAndGet()
            return ApplyOutcome.BECAME_ACTIVE
        }
        return ApplyOutcome.STAYED_ACTIVE
    }

    internal fun abortApplyNoNativeLayerLocked(state: WindowState, gen: Long) {
        synchronized(state) {
            if (state.generation.get() == gen) {
                state.attachInFlight = false
                state.lastWidth = -1
                state.lastHeight = -1
                state.lastMaskRects = emptyList()
            }
        }
    }

    internal fun beginTeardownLocked(state: WindowState): Pair<Long, Boolean> = synchronized(state) {
        val gen = state.generation.incrementAndGet()
        state.wantActive = false
        state.attachInFlight = false
        val wasActive = state.active
        if (wasActive) {
            state.active = false
            decrementActiveWindowCount()
        }
        state.activeEditors = emptySet()
        state.lastWidth = -1
        state.lastHeight = -1
        state.lastMaskRects = emptyList()
        return gen to wasActive
    }

    internal fun markFailedLocked(state: WindowState): Boolean = synchronized(state) {
        state.failed = true
        state.wantActive = false
        state.attachInFlight = false
        state.generation.incrementAndGet()
        state.activeEditors = emptySet()
        state.lastWidth = -1
        state.lastHeight = -1
        state.lastMaskRects = emptyList()
        val wasActive = state.active
        if (wasActive) {
            state.active = false
            decrementActiveWindowCount()
        }
        return wasActive
    }

    private fun decrementActiveWindowCount() {
        activeWindowCount.updateAndGet { prev -> if (prev > 0) prev - 1 else 0 }
    }

    private fun applyOnAppKitThread(
        state: WindowState,
        gen: Long,
        rootW: Int,
        rootH: Int,
        maskRects: List<Rectangle>,
        needsRepaintIfAlreadyActive: Boolean,
    ) {
        if (disposed || state.generation.get() != gen) return

        // Resolve NSWindow* on the AppKit thread itself: CFRetainedResource.ptr is volatile,
        // zeroed before nativeCFRelease posts to AppKit, and CFRelease runs on this same thread,
        // guaranteeing a non-NIL pointer stays alive for the duration of this block.
        val nsWin = try {
            MacUtil.getWindowFromJavaWindow(state.window)
        } catch (t: Throwable) {
            markFailed(state, "MacUtil.getWindowFromJavaWindow failed", t)
            return
        }
        if (nsWin == null || nsWin == ID.NIL) {
            abortApplyNoNativeLayerLocked(state, gen)
            return
        }

        val pool = Foundation.invoke("NSAutoreleasePool", "new")
        try {
            val contentView = Foundation.invoke(nsWin, "contentView")
            if (contentView == ID.NIL) {
                abortApplyNoNativeLayerLocked(state, gen)
                return
            }
            val rootLayer = Foundation.invoke(contentView, "layer")
            val mtlLayer = findMetalLayer(rootLayer)
            if (mtlLayer == ID.NIL) {
                abortApplyNoNativeLayerLocked(state, gen)
                return
            }

            // If JBR recreated the contentView or MTLLayer (display switch / fullscreen), detach old handles first.
            if (state.attachedMtlLayer != ID.NIL &&
                (state.attachedMtlLayer != mtlLayer || state.attachedContentView != contentView)
            ) {
                detachNativeHandlesOnAppKitThread(state)
            }

            Foundation.invoke("CATransaction", "begin")
            Foundation.invoke("CATransaction", "setDisableActions:", true)
            try {
                if (state.attachedMtlLayer == ID.NIL) {
                    val origCs = Foundation.invoke(mtlLayer, "colorspace")
                    // If user already disabled colorMatching (-Dsun.java2d.metal.colorMatching=false), origCs is nil.
                    state.savedColorspace = origCs
                    if (origCs != ID.NIL) {
                        Foundation.cfRetain(origCs)
                        state.savedColorspaceRetained = true
                    } else {
                        state.savedColorspaceRetained = false
                    }

                    val p3Ns = Foundation.invoke("NSColorSpace", "displayP3ColorSpace")
                    val p3Cg = Foundation.invoke(p3Ns, "CGColorSpace")
                    if (p3Cg == ID.NIL) {
                        detachNativeHandlesOnAppKitThread(state)
                        markFailed(state, "displayP3ColorSpace CGColorSpace returned NIL", null)
                        return
                    }

                    val mat = Foundation.invoke("CIFilter", "filterWithName:", Foundation.nsString("CIColorMatrix"))
                    if (mat == ID.NIL) {
                        detachNativeHandlesOnAppKitThread(state)
                        markFailed(state, "CIColorMatrix CIFilter unavailable", null)
                        return
                    }
                    Foundation.invoke(mat, "setDefaults")
                    Foundation.invoke(
                        mat,
                        "setValue:forKey:",
                        Foundation.invoke("CIVector", "vectorWithX:Y:Z:W:", M00, M01, M02, 0.0),
                        Foundation.nsString("inputRVector"),
                    )
                    Foundation.invoke(
                        mat,
                        "setValue:forKey:",
                        Foundation.invoke("CIVector", "vectorWithX:Y:Z:W:", M10, M11, M12, 0.0),
                        Foundation.nsString("inputGVector"),
                    )
                    Foundation.invoke(
                        mat,
                        "setValue:forKey:",
                        Foundation.invoke("CIVector", "vectorWithX:Y:Z:W:", M20, M21, M22, 0.0),
                        Foundation.nsString("inputBVector"),
                    )
                    Foundation.invoke(
                        mat,
                        "setValue:forKey:",
                        Foundation.invoke("CIVector", "vectorWithX:Y:Z:W:", 0.0, 0.0, 0.0, 1.0),
                        Foundation.nsString("inputAVector"),
                    )
                    val filters = Foundation.invoke("NSArray", "arrayWithObject:", mat)

                    val noAnim = buildDisabledActionsDict()
                    if (noAnim == ID.NIL) {
                        detachNativeHandlesOnAppKitThread(state)
                        markFailed(state, "Failed to allocate disabled actions dictionary", null)
                        return
                    }
                    Foundation.invoke(noAnim, "retain")
                    state.disabledActionsDict = noAnim

                    val whiteCg = Foundation.invoke(Foundation.invoke("NSColor", "whiteColor"), "CGColor")
                    if (whiteCg == ID.NIL) {
                        detachNativeHandlesOnAppKitThread(state)
                        markFailed(state, "NSColor.whiteColor CGColor returned NIL", null)
                        return
                    }
                    Foundation.cfRetain(whiteCg)
                    state.whiteCgColor = whiteCg

                    val overlay = Foundation.invoke("CALayer", "layer")
                    if (overlay == ID.NIL) {
                        detachNativeHandlesOnAppKitThread(state)
                        markFailed(state, "CALayer.layer returned NIL for overlay", null)
                        return
                    }
                    Foundation.invoke(overlay, "retain")
                    state.overlayLayer = overlay
                    Foundation.invoke(overlay, "setActions:", noAnim)
                    Foundation.invoke(overlay, "setMasksToBounds:", true)
                    Foundation.invoke(overlay, "setOpaque:", false)
                    Foundation.invoke(overlay, "setZPosition:", OVERLAY_Z_POSITION)
                    Foundation.invoke(overlay, "setAutoresizingMask:", AUTORESIZE_WIDTH_HEIGHT)
                    Foundation.invoke(overlay, "setBackgroundFilters:", filters)

                    val maskRoot = Foundation.invoke("CALayer", "layer")
                    if (maskRoot == ID.NIL) {
                        detachNativeHandlesOnAppKitThread(state)
                        markFailed(state, "CALayer.layer returned NIL for maskRoot", null)
                        return
                    }
                    Foundation.invoke(maskRoot, "retain")
                    state.maskRootLayer = maskRoot
                    Foundation.invoke(maskRoot, "setActions:", noAnim)
                    Foundation.invoke(maskRoot, "setGeometryFlipped:", true)
                    Foundation.invoke(overlay, "setMask:", maskRoot)

                    Foundation.invoke(contentView, "retain")
                    state.attachedContentView = contentView
                    Foundation.invoke(contentView, "setLayerUsesCoreImageFilters:", true)

                    Foundation.invoke(mtlLayer, "retain")
                    state.attachedMtlLayer = mtlLayer
                    Foundation.invoke(mtlLayer, "setColorspace:", p3Cg)
                    Foundation.invoke(mtlLayer, "addSublayer:", overlay)
                }

                val fullRect = Foundation.NSRect(0.0, 0.0, rootW.toDouble(), rootH.toDouble())
                Foundation.invoke(state.overlayLayer, "setFrame:", fullRect)
                Foundation.invoke(state.maskRootLayer, "setFrame:", fullRect)
                updateMaskPieceLayers(state, maskRects)
            } finally {
                Foundation.invoke("CATransaction", "commit")
            }

            when (completeApplyLocked(state, gen)) {
                ApplyOutcome.DETACH_NOW -> {
                    detachNativeHandlesOnAppKitThread(state)
                }
                ApplyOutcome.BECAME_ACTIVE -> {
                    SwingUtilities.invokeLater {
                        repaintWindowAndEditors(state.window)
                    }
                }
                ApplyOutcome.STAYED_ACTIVE -> {
                    if (needsRepaintIfAlreadyActive) {
                        SwingUtilities.invokeLater {
                            repaintWindowAndEditors(state.window)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            try {
                detachNativeHandlesOnAppKitThread(state)
            } catch (_: Throwable) {
            }
            markFailed(state, "Failed to configure native Display P3 editor layer", t)
        } finally {
            if (pool != ID.NIL) Foundation.invoke(pool, "drain")
        }
    }

    private fun updateMaskPieceLayers(state: WindowState, maskRects: List<Rectangle>) {
        val pool = state.maskPieceLayers
        val count = maskRects.size
        while (pool.size < count) {
            val piece = Foundation.invoke("CALayer", "layer")
            if (piece == ID.NIL) error("CALayer.layer returned NIL for mask piece")
            Foundation.invoke(piece, "retain")
            pool.add(piece)
            Foundation.invoke(piece, "setActions:", state.disabledActionsDict)
            Foundation.invoke(piece, "setBackgroundColor:", state.whiteCgColor)
            Foundation.invoke(state.maskRootLayer, "addSublayer:", piece)
        }
        while (pool.size > count) {
            val removed = pool.removeAt(pool.size - 1)
            Foundation.invoke(removed, "removeFromSuperlayer")
            Foundation.invoke(removed, "release")
        }
        for (i in 0 until count) {
            val r = maskRects[i]
            Foundation.invoke(
                pool[i],
                "setFrame:",
                Foundation.NSRect(r.x.toDouble(), r.y.toDouble(), r.width.toDouble(), r.height.toDouble()),
            )
        }
    }

    private fun teardownWindow(window: Window, repaint: Boolean, removeState: Boolean): Boolean {
        val state = if (removeState) states.remove(window) else states[window]
        if (state == null) return false
        val (gen, wasActive) = beginTeardownLocked(state)

        Foundation.executeOnMainThread(false, false) {
            if (!removeState && !disposed && state.generation.get() != gen) return@executeOnMainThread
            val pool = Foundation.invoke("NSAutoreleasePool", "new")
            try {
                detachNativeHandlesOnAppKitThread(state)
            } catch (t: Throwable) {
                LOG.debug("Error tearing down native P3 layer", t)
            } finally {
                if (pool != ID.NIL) Foundation.invoke(pool, "drain")
            }
            if (repaint && wasActive) {
                SwingUtilities.invokeLater {
                    repaintWindowAndEditors(window)
                }
            }
        }
        return wasActive
    }

    private fun detachNativeHandlesOnAppKitThread(state: WindowState) {
        if (state.attachedMtlLayer == ID.NIL &&
            state.attachedContentView == ID.NIL &&
            state.overlayLayer == ID.NIL &&
            state.maskRootLayer == ID.NIL &&
            state.whiteCgColor == ID.NIL &&
            state.disabledActionsDict == ID.NIL &&
            !state.savedColorspaceRetained &&
            state.savedColorspace == ID.NIL &&
            state.maskPieceLayers.isEmpty()
        ) {
            return
        }
        Foundation.invoke("CATransaction", "begin")
        Foundation.invoke("CATransaction", "setDisableActions:", true)
        try {
            for (piece in state.maskPieceLayers) {
                Foundation.invoke(piece, "removeFromSuperlayer")
                Foundation.invoke(piece, "release")
            }
            state.maskPieceLayers.clear()

            if (state.overlayLayer != ID.NIL) {
                Foundation.invoke(state.overlayLayer, "setMask:", ID.NIL)
                Foundation.invoke(state.overlayLayer, "setBackgroundFilters:", ID.NIL)
                Foundation.invoke(state.overlayLayer, "removeFromSuperlayer")
                Foundation.invoke(state.overlayLayer, "release")
                state.overlayLayer = ID.NIL
            }
            if (state.maskRootLayer != ID.NIL) {
                Foundation.invoke(state.maskRootLayer, "release")
                state.maskRootLayer = ID.NIL
            }
            if (state.attachedMtlLayer != ID.NIL) {
                val restoreCs = if (state.savedColorspace != ID.NIL) {
                    state.savedColorspace
                } else {
                    Foundation.invoke(Foundation.invoke("NSColorSpace", "sRGBColorSpace"), "CGColorSpace")
                }
                Foundation.invoke(state.attachedMtlLayer, "setColorspace:", restoreCs)
                Foundation.invoke(state.attachedMtlLayer, "release")
                state.attachedMtlLayer = ID.NIL
            }
            if (state.savedColorspaceRetained && state.savedColorspace != ID.NIL) {
                Foundation.cfRelease(state.savedColorspace)
            }
            state.savedColorspace = ID.NIL
            state.savedColorspaceRetained = false

            if (state.attachedContentView != ID.NIL) {
                Foundation.invoke(state.attachedContentView, "setLayerUsesCoreImageFilters:", false)
                Foundation.invoke(state.attachedContentView, "release")
                state.attachedContentView = ID.NIL
            }
            if (state.whiteCgColor != ID.NIL) {
                Foundation.cfRelease(state.whiteCgColor)
                state.whiteCgColor = ID.NIL
            }
            if (state.disabledActionsDict != ID.NIL) {
                Foundation.invoke(state.disabledActionsDict, "release")
                state.disabledActionsDict = ID.NIL
            }
        } finally {
            Foundation.invoke("CATransaction", "commit")
        }
    }

    private fun markFailed(state: WindowState, message: String, error: Throwable?) {
        val wasActive = markFailedLocked(state)
        LOG.info("Blade Runner native Display P3 layer unavailable ($message); falling back to software P3 mapping.", error)
        if (wasActive) {
            SwingUtilities.invokeLater {
                repaintWindowAndEditors(state.window)
            }
        }
    }

    private fun collectEditorCutouts(
        window: Window,
        rootPane: JRootPane,
        outEditors: MutableList<EditorComponentImpl>,
        outCutouts: MutableList<Rectangle>,
        outExclusions: MutableList<Rectangle>,
    ) {
        val editors = EditorFactory.getInstance().allEditors
        for (editor in editors) {
            if (!isEligibleEditor(editor)) continue
            val comp = editor.contentComponent as? EditorComponentImpl ?: continue
            if (!comp.isShowing || comp.width <= 0 || comp.height <= 0) continue
            if (SwingUtilities.getWindowAncestor(comp) !== window) continue
            if (isInsideExcludedEditorContainer(comp, rootPane)) continue

            val clipped = clippedBoundsInRootPane(comp, rootPane) ?: continue
            outEditors.add(comp)
            outCutouts.add(clipped)

            // Re-include any embedded Swing child components inside the editor (inline AI prompt,
            // inlay panels, embedded controls) so they remain accurate sRGB.
            val childCount = comp.componentCount
            for (i in 0 until childCount) {
                val child = comp.getComponent(i)
                if (!child.isShowing || child.width <= 0 || child.height <= 0) continue
                val childRect = SwingUtilities.convertRectangle(
                    comp,
                    Rectangle(child.x, child.y, child.width, child.height),
                    rootPane,
                )
                val inter = childRect.intersection(clipped)
                if (inter.width > 0 && inter.height > 0) {
                    outExclusions.add(inter)
                }
            }

            // Re-include floating toolbars / inspection traffic-light widgets in EditorImpl.myLayeredPane.
            collectEditorLayeredOverlays(editor.component, comp, clipped, rootPane, outExclusions)
        }
    }

    private fun collectPopupExclusions(rootPane: JRootPane, outExclusions: MutableList<Rectangle>) {
        val rootW = rootPane.width
        val rootH = rootPane.height
        val rootClip = Rectangle(0, 0, rootW, rootH)
        val layered = rootPane.layeredPane
        if (layered != null) {
            val count = layered.componentCount
            for (i in 0 until count) {
                val child = layered.getComponent(i)
                if (!child.isShowing || child.width <= 0 || child.height <= 0) continue
                if (layered.getLayer(child) < JLayeredPane.PALETTE_LAYER) continue
                addExclusionIfNotFullTransparentWrapper(child, layered, rootPane, rootW, rootH, rootClip, outExclusions)
            }
        }

        val glass = rootPane.glassPane
        if (glass != null && glass.isShowing && glass is Container) {
            val count = glass.componentCount
            for (i in 0 until count) {
                val child = glass.getComponent(i)
                if (!child.isShowing || child.width <= 0 || child.height <= 0) continue
                addExclusionIfNotFullTransparentWrapper(child, glass, rootPane, rootW, rootH, rootClip, outExclusions)
            }
        }
    }

    private fun clippedBoundsInRootPane(component: JComponent, rootPane: JRootPane): Rectangle? {
        val rootW = rootPane.width
        val rootH = rootPane.height
        if (rootW <= 0 || rootH <= 0) return null
        val visible = component.visibleRect
        if (visible.width <= 0 || visible.height <= 0) return null
        val rect = SwingUtilities.convertRectangle(component, visible, rootPane)
        var x0 = rect.x.coerceIn(0, rootW)
        var y0 = rect.y.coerceIn(0, rootH)
        var x1 = clampEnd(rect.x, rect.width, rootW)
        var y1 = clampEnd(rect.y, rect.height, rootH)
        if (x1 <= x0 || y1 <= y0) return null

        var ancestor: Component? = component.parent
        while (ancestor != null && ancestor !== rootPane) {
            if (ancestor is JComponent) {
                val av = ancestor.visibleRect
                if (av.width <= 0 || av.height <= 0) return null
                val ar = SwingUtilities.convertRectangle(ancestor, av, rootPane)
                x0 = maxOf(x0, ar.x)
                y0 = maxOf(y0, ar.y)
                x1 = minOf(x1, clampEnd(ar.x, ar.width, rootW))
                y1 = minOf(y1, clampEnd(ar.y, ar.height, rootH))
                if (x1 <= x0 || y1 <= y0) return null
            }
            ancestor = ancestor.parent
        }
        return Rectangle(x0, y0, x1 - x0, y1 - y0)
    }

    private fun shouldIgnoreGeometryEvent(event: AWTEvent, window: Window): Boolean {
        val src = event.source as? Component ?: return false
        if (src === window || src is JRootPane) return false
        val viewport = src.parent as? JViewport ?: return false
        if (viewport.view !== src) return false

        if (src is EditorComponentImpl) {
            // Smooth scrolling an editor with no embedded Swing children does not change its viewport clip.
            return event.id == ComponentEvent.COMPONENT_MOVED && src.componentCount == 0
        }
        val rootPane = (window as? RootPaneContainer)?.rootPane
        if (rootPane != null && isInsidePopupOrGlass(src, rootPane)) return false
        val factory = try {
            EditorFactory.getInstance()
        } catch (_: Throwable) {
            return false
        }
        for (editor in factory.allEditors) {
            if (!editor.isDisposed && SwingUtilities.isDescendingFrom(editor.contentComponent, src)) {
                return false
            }
        }
        return true
    }

    private fun isEligibleEditor(editor: Editor): Boolean =
        !editor.isDisposed && !editor.isOneLineMode && editor.editorKind != EditorKind.UNTYPED

    private fun resolveEventWindow(event: AWTEvent): Window? {
        val src = event.source as? Component ?: return null
        return if (src is Window) src else SwingUtilities.getWindowAncestor(src)
    }

    private fun findMetalLayer(layer: ID): ID {
        if (layer == ID.NIL) return ID.NIL
        val clsName = Foundation.toStringViaUTF8(
            Foundation.invoke(Foundation.invoke(layer, "class"), "description"),
        )
        if (clsName != null && (clsName.contains("MTLLayer") || clsName.contains("CAMetalLayer"))) {
            return layer
        }
        val subs = Foundation.invoke(layer, "sublayers")
        if (subs != ID.NIL) {
            val count = Foundation.invoke(subs, "count").toInt()
            for (i in 0 until count) {
                val found = findMetalLayer(Foundation.invoke(subs, "objectAtIndex:", i))
                if (found != ID.NIL) return found
            }
        }
        return ID.NIL
    }

    private fun buildDisabledActionsDict(): ID {
        val nul = Foundation.invoke("NSNull", "null")
        val dict = Foundation.invoke("NSMutableDictionary", "dictionary")
        if (dict == ID.NIL) return ID.NIL
        for (key in DISABLED_ACTION_KEYS) {
            Foundation.invoke(dict, "setObject:forKey:", nul, Foundation.nsString(key))
        }
        return dict
    }

    companion object {
        private val LOG = Logger.getInstance(MacEditorP3LayerManager::class.java)

        // Exact CSS Color 4 D65 linear sRGB -> linear Display P3 matrix (SMPTE RP 431-2).
        // CoreImage CIColorMatrix operates in linear floating-point working space automatically.
        private const val M00 = 0.8224619687166702
        private const val M01 = 0.1775380312833298
        private const val M02 = 0.0
        private const val M10 = 0.0331941988565789
        private const val M11 = 0.9668058011434211
        private const val M12 = 0.0
        private const val M20 = 0.0170826307211203
        private const val M21 = 0.0723974406639619
        private const val M22 = 0.9105199286149178

        // kCALayerWidthSizable (2) | kCALayerHeightSizable (16)
        private const val AUTORESIZE_WIDTH_HEIGHT = 18
        private const val OVERLAY_Z_POSITION = 10_000.0

        private val DISABLED_ACTION_KEYS = arrayOf(
            "bounds",
            "position",
            "frame",
            "sublayers",
            "contents",
            "hidden",
            "backgroundFilters",
            "mask",
            "backgroundColor",
            "onOrderIn",
            "onOrderOut",
        )

        fun isPlatformEligible(): Boolean {
            if (!SystemInfo.isMac) return false
            if ("false".equals(System.getProperty("bladerunner.nativeP3"), ignoreCase = true)) return false
            if ("false".equals(System.getProperty("sun.java2d.metal"), ignoreCase = true)) return false
            if ("false".equals(System.getProperty("sun.java2d.metal.colorMatching"), ignoreCase = true)) return false
            val app = ApplicationManager.getApplication()
            if (app != null && app.isHeadlessEnvironment) return false
            return true
        }

        /**
         * Repaints [window] and explicitly invokes `repaint()` on each showing editor's
         * `contentComponent` inside [window] so GoLand `2026.3`'s `EditorPainterCache`
         * invalidates cached line-band tiles when `isNativeP3` or glow state changes.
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

        /**
         * Returns `true` when [component] lives inside a lightweight popup (`layeredPane` at
         * `layer >= PALETTE_LAYER`), `rootPane.glassPane`, or another editor (`ComponentInlay`).
         * Such editors are covered by `srgbExclusions` and must remain on `isNativeP3 = false`.
         */
        internal fun isInsideExcludedEditorContainer(
            component: Component,
            rootPane: JRootPane,
            isEditorHost: (Component) -> Boolean = { it is EditorComponentImpl },
        ): Boolean {
            val layered = rootPane.layeredPane
            val glass = rootPane.glassPane
            var current: Component? = component.parent
            while (current != null && current !== rootPane) {
                if (isEditorHost(current)) return true
                if (glass != null && current === glass) return true
                val parent = current.parent
                if (layered != null && parent === layered && layered.getLayer(current) >= JLayeredPane.PALETTE_LAYER) {
                    return true
                }
                current = parent
            }
            return false
        }

        private fun isInsidePopupOrGlass(component: Component, rootPane: JRootPane): Boolean {
            val layered = rootPane.layeredPane
            val glass = rootPane.glassPane
            var current: Component? = component
            while (current != null && current !== rootPane) {
                if (glass != null && current === glass) return true
                val parent = current.parent
                if (layered != null && parent === layered && layered.getLayer(current) >= JLayeredPane.PALETTE_LAYER) {
                    return true
                }
                current = parent
            }
            return false
        }

        /**
         * Adds sRGB exclusion rectangles for visible floating overlays (e.g. `EditorFloatingToolbar`,
         * top-right inspection traffic-light widget) mounted as siblings of `myScrollPane` inside
         * `EditorImpl.myLayeredPane`, while keeping `JScrollPane`, `JScrollBar`, `StickyLinesPanel`,
         * and full-size transparent custom overlay containers unmasked (unwrapping the latter's children).
         */
        internal fun collectEditorLayeredOverlays(
            editorRoot: Component,
            editorComp: Component,
            editorClipped: Rectangle,
            rootPane: JRootPane,
            outExclusions: MutableList<Rectangle>,
            requireShowing: Boolean = true,
        ) {
            var prev: Component = editorComp
            var current: Component? = editorComp.parent
            while (current != null && current !== rootPane) {
                if (current is JLayeredPane && current !== rootPane.layeredPane) {
                    val contentLayer = current.getLayer(prev)
                    val lw = current.width
                    val lh = current.height
                    val count = current.componentCount
                    for (i in 0 until count) {
                        val sibling = current.getComponent(i)
                        if (sibling === prev) continue
                        val visible = if (requireShowing) sibling.isShowing else sibling.isVisible
                        if (!visible || sibling.width <= 0 || sibling.height <= 0) continue
                        if (current.getLayer(sibling) < contentLayer) continue
                        if (sibling is JScrollPane || sibling is JScrollBar) continue
                        if (sibling.javaClass.name.endsWith(".StickyLinesPanel")) continue
                        addExclusionIfNotFullTransparentWrapper(
                            child = sibling,
                            parent = current,
                            rootPane = rootPane,
                            containerW = lw,
                            containerH = lh,
                            clipTo = editorClipped,
                            outExclusions = outExclusions,
                            requireShowing = requireShowing,
                        )
                    }
                    break
                }
                if (current === editorRoot) break
                prev = current
                current = current.parent
            }
        }

        private fun addExclusionIfNotFullTransparentWrapper(
            child: Component,
            parent: Container,
            rootPane: JRootPane,
            containerW: Int,
            containerH: Int,
            clipTo: Rectangle,
            outExclusions: MutableList<Rectangle>,
            requireShowing: Boolean = true,
        ) {
            val fullTransparent = child.width >= containerW && child.height >= containerH && !child.isOpaque
            if (fullTransparent) {
                if (child is Container) {
                    for (j in 0 until child.componentCount) {
                        val grand = child.getComponent(j)
                        val visible = if (requireShowing) grand.isShowing else grand.isVisible
                        if (!visible || grand.width <= 0 || grand.height <= 0) continue
                        addExclusionIfNotFullTransparentWrapper(
                            child = grand,
                            parent = child,
                            rootPane = rootPane,
                            containerW = containerW,
                            containerH = containerH,
                            clipTo = clipTo,
                            outExclusions = outExclusions,
                            requireShowing = requireShowing,
                        )
                    }
                }
                return
            }
            val r = SwingUtilities.convertRectangle(parent, Rectangle(child.x, child.y, child.width, child.height), rootPane)
            val clamped = r.intersection(clipTo)
            if (clamped.width > 0 && clamped.height > 0) {
                outExclusions.add(clamped)
            }
        }

        private fun clampEnd(start: Int, size: Int, limit: Int): Int =
            (start.toLong() + size.toLong()).coerceIn(0L, limit.toLong()).toInt()

        /**
         * Computes the minimal set of non-overlapping axis-aligned rectangles representing
         * `([0, windowWidth) x [0, windowHeight)) \ (p3Cutouts \ srgbExclusions)`.
         *
         * Every pixel inside a returned rectangle is filtered `sRGB -> Display P3` by CoreImage;
         * every pixel outside passes through verbatim as raw Display P3.
         */
        internal fun computeMaskRects(
            windowWidth: Int,
            windowHeight: Int,
            p3Cutouts: List<Rectangle>,
            srgbExclusions: List<Rectangle>,
        ): List<Rectangle> {
            if (windowWidth <= 0 || windowHeight <= 0) return emptyList()
            if (p3Cutouts.isEmpty()) return listOf(Rectangle(0, 0, windowWidth, windowHeight))

            val maxPoints = 2 + (p3Cutouts.size + srgbExclusions.size) * 2
            val rawXs = IntArray(maxPoints)
            val rawYs = IntArray(maxPoints)
            var nx = 0
            var ny = 0
            rawXs[nx++] = 0
            rawXs[nx++] = windowWidth
            rawYs[ny++] = 0
            rawYs[ny++] = windowHeight

            val clampedCutouts = ArrayList<Rectangle>(p3Cutouts.size)
            for (r in p3Cutouts) {
                if (r.width <= 0 || r.height <= 0) continue
                val x0 = r.x.coerceIn(0, windowWidth)
                val y0 = r.y.coerceIn(0, windowHeight)
                val x1 = clampEnd(r.x, r.width, windowWidth)
                val y1 = clampEnd(r.y, r.height, windowHeight)
                if (x1 > x0 && y1 > y0) {
                    clampedCutouts.add(Rectangle(x0, y0, x1 - x0, y1 - y0))
                    rawXs[nx++] = x0
                    rawXs[nx++] = x1
                    rawYs[ny++] = y0
                    rawYs[ny++] = y1
                }
            }
            if (clampedCutouts.isEmpty()) return listOf(Rectangle(0, 0, windowWidth, windowHeight))

            val clampedExclusions = ArrayList<Rectangle>(srgbExclusions.size)
            for (r in srgbExclusions) {
                if (r.width <= 0 || r.height <= 0) continue
                val x0 = r.x.coerceIn(0, windowWidth)
                val y0 = r.y.coerceIn(0, windowHeight)
                val x1 = clampEnd(r.x, r.width, windowWidth)
                val y1 = clampEnd(r.y, r.height, windowHeight)
                if (x1 > x0 && y1 > y0) {
                    clampedExclusions.add(Rectangle(x0, y0, x1 - x0, y1 - y0))
                    rawXs[nx++] = x0
                    rawXs[nx++] = x1
                    rawYs[ny++] = y0
                    rawYs[ny++] = y1
                }
            }

            rawXs.sort(0, nx)
            rawYs.sort(0, ny)
            val ux = dedupeSorted(rawXs, nx)
            val uy = dedupeSorted(rawYs, ny)

            val result = ArrayList<Rectangle>(8)
            var activePrev = ArrayList<Rectangle>(4)
            var activeCurr = ArrayList<Rectangle>(4)

            for (yi in 0 until uy - 1) {
                val y0 = rawYs[yi]
                val y1 = rawYs[yi + 1]
                val bandH = y1 - y0
                activeCurr.clear()

                var runStart = -1
                for (xi in 0 until ux - 1) {
                    val x0 = rawXs[xi]
                    val x1 = rawXs[xi + 1]
                    val masked = !containsCell(clampedCutouts, x0, y0) ||
                        containsCell(clampedExclusions, x0, y0)
                    if (masked) {
                        if (runStart < 0) runStart = x0
                    } else if (runStart >= 0) {
                        emitOrExtendBand(runStart, x0 - runStart, y0, bandH, activePrev, activeCurr, result)
                        runStart = -1
                    }
                }
                if (runStart >= 0) {
                    emitOrExtendBand(runStart, rawXs[ux - 1] - runStart, y0, bandH, activePrev, activeCurr, result)
                }

                val swap = activePrev
                activePrev = activeCurr
                activeCurr = swap
            }
            return result
        }

        private fun dedupeSorted(arr: IntArray, len: Int): Int {
            if (len <= 1) return len
            var out = 1
            for (i in 1 until len) {
                if (arr[i] != arr[out - 1]) {
                    arr[out++] = arr[i]
                }
            }
            return out
        }

        private fun containsCell(rects: List<Rectangle>, x0: Int, y0: Int): Boolean {
            for (i in rects.indices) {
                val r = rects[i]
                if (x0 >= r.x && x0 < r.x + r.width && y0 >= r.y && y0 < r.y + r.height) {
                    return true
                }
            }
            return false
        }

        private fun emitOrExtendBand(
            x: Int,
            w: Int,
            y: Int,
            h: Int,
            prev: List<Rectangle>,
            curr: MutableList<Rectangle>,
            out: MutableList<Rectangle>,
        ) {
            for (i in prev.indices) {
                val p = prev[i]
                if (p.x == x && p.width == w && p.y + p.height == y) {
                    p.height += h
                    curr.add(p)
                    return
                }
            }
            val rect = Rectangle(x, y, w, h)
            out.add(rect)
            curr.add(rect)
        }
    }
}
