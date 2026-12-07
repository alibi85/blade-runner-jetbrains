package io.github.alibi85.bladerunner.service

import com.intellij.ide.PowerSaveMode
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.testFramework.TestActionEvent
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.DumbAware
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.alibi85.bladerunner.BladeRunnerPalette
import io.github.alibi85.bladerunner.actions.ToggleBladeRunnerGlowAction
import io.github.alibi85.bladerunner.listeners.BladeRunnerAppListener
import io.github.alibi85.bladerunner.render.GlowMaskRenderer
import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import io.github.alibi85.bladerunner.ui.BladeRunnerGlowService
import java.awt.Font
import java.awt.font.FontRenderContext
import java.awt.geom.AffineTransform
import java.lang.reflect.Proxy

class ServiceListenersActionSettingsTest : BasePlatformTestCase() {

    private lateinit var originalState: BladeRunnerSettings.State
    private lateinit var originalScheme: EditorColorsScheme
    private lateinit var bladeRunnerScheme: EditorColorsScheme
    private var originalPowerSave: Boolean = false

    override fun setUp() {
        super.setUp()
        val cm = EditorColorsManager.getInstance()
        originalState = BladeRunnerSettings.getInstance().state.copy()
        originalScheme = cm.globalScheme
        originalPowerSave = PowerSaveMode.isEnabled()
        bladeRunnerScheme = cm.getScheme("Blade Runner")
            ?: (originalScheme.clone() as EditorColorsScheme).also {
                it.name = "Blade Runner"
                cm.addColorScheme(it)
            }
    }

    override fun tearDown() {
        try {
            PowerSaveMode.setEnabled(originalPowerSave)
            EditorColorsManager.getInstance().setGlobalScheme(originalScheme)
            BladeRunnerSettings.getInstance().loadState(originalState)
            BladeRunnerGlowService.getInstance().refresh()
        } finally {
            super.tearDown()
        }
    }

    private fun fakeDescriptor(id: String): IdeaPluginDescriptor =
        Proxy.newProxyInstance(
            IdeaPluginDescriptor::class.java.classLoader,
            arrayOf(IdeaPluginDescriptor::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getPluginId" -> PluginId.getId(id)
                "toString" -> "FakeDescriptor($id)"
                "hashCode" -> id.hashCode()
                "equals" -> false
                else -> null
            }
        } as IdeaPluginDescriptor

    fun testSettingsDefaultsUpdateLoadStateAndVolatileCacheCoherence() {
        val settings = BladeRunnerSettings()
        assertTrue(settings.state.enabled)
        assertTrue(settings.state.nativeP3)

        settings.update { enabled = false }
        assertFalse(settings.state.enabled)
        assertTrue(settings.state.nativeP3)
        assertFalse(BladeRunnerSettings.cachedState.enabled)

        // Mutating original input object passed to loadState must NOT mutate stored state (defensive copy)
        val input = BladeRunnerSettings.State(enabled = true, nativeP3 = false)
        settings.loadState(input)
        input.enabled = false
        assertTrue(settings.state.enabled)
        assertFalse(settings.state.nativeP3)
        assertTrue(BladeRunnerSettings.cachedState.enabled)
        assertFalse(BladeRunnerSettings.cachedState.nativeP3)
    }

    fun testToggleActionThreadingContractAndStatePersistence() {
        val action = ToggleBladeRunnerGlowAction()
        assertTrue("ToggleAction must be DumbAware", DumbAware::class.java.isInstance(action))
        assertEquals(ActionUpdateThread.BGT, action.actionUpdateThread)

        val event = TestActionEvent.createTestEvent(action)
        BladeRunnerSettings.getInstance().loadState(BladeRunnerSettings.State(enabled = true))
        assertTrue(action.isSelected(event))

        action.setSelected(event, false)
        assertFalse(action.isSelected(event))
        assertFalse(BladeRunnerSettings.getInstance().state.enabled)
        assertFalse(BladeRunnerSettings.cachedState.enabled)

        action.setSelected(event, true)
        assertTrue(action.isSelected(event))
        assertTrue(BladeRunnerSettings.getInstance().state.enabled)
    }

    fun testGlowServiceFlagsRefreshAtlasClearAndStandaloneDispose() {
        val svc = BladeRunnerGlowService.getInstance()
        val cm = EditorColorsManager.getInstance()
        val other = cm.allSchemes.first { !it.name.contains("Blade Runner", ignoreCase = true) }

        PowerSaveMode.setEnabled(false)
        cm.setGlobalScheme(bladeRunnerScheme)
        BladeRunnerSettings.getInstance().loadState(BladeRunnerSettings.State(enabled = true, nativeP3 = true))
        svc.refresh()
        assertTrue(svc.isSchemeMatched())
        assertTrue(svc.isGlowActive())
        assertTrue(svc.isNativeP3Active())
        assertTrue(svc.isRainbowBracketsActive())
        assertTrue(svc.isKeywordBalanceActive())

        // Disabled glow keeps rainbow + keyword balance + nativeP3
        BladeRunnerSettings.getInstance().update { enabled = false }
        assertFalse(svc.isGlowActive())
        assertTrue(svc.isNativeP3Active())
        assertTrue(svc.isKeywordBalanceActive())

        // PowerSaveMode pauses both glow and nativeP3
        BladeRunnerSettings.getInstance().update { enabled = true }
        PowerSaveMode.setEnabled(true)
        assertFalse(svc.isGlowActive())
        assertFalse(svc.isNativeP3Active())
        PowerSaveMode.setEnabled(false)

        // Switching to another scheme disables everything
        cm.setGlobalScheme(other)
        assertFalse(svc.isSchemeMatched())
        assertFalse(svc.isGlowActive())
        assertFalse(svc.isNativeP3Active())
        assertFalse(svc.isRainbowBracketsActive())
        assertFalse(svc.isKeywordBalanceActive())

        // Populate atlas and verify refresh(clearAtlas = true) clears it
        val font = Font(Font.MONOSPACED, Font.PLAIN, 14)
        val gv = font.createGlyphVector(FontRenderContext(AffineTransform(), true, true), "X")
        svc.atlas.getOrRender(gv.getGlyphCode(0), font, 0x72E7CC, BladeRunnerPalette.GlowTier.WIDEST, 1f, 100, 100, null) {
            gv.getGlyphOutline(0)
        }
        assertTrue(svc.atlas.size > 0)
        svc.refresh(clearAtlas = true)
        assertEquals(0, svc.atlas.size)

        // Standalone service instance tests dispose() idempotency & ThreadLocal cleanup without disposing app singleton
        val standalone = BladeRunnerGlowService()
        assertNotNull(GlowMaskRenderer.render(gv.getGlyphOutline(0), 14f, BladeRunnerPalette.GlowTier.WIDEST, 0x72E7CC, 1f))
        val tlField = GlowMaskRenderer::class.java.getDeclaredField("threadWorkspace").apply { isAccessible = true }
        val tl = tlField.get(GlowMaskRenderer) as ThreadLocal<*>
        assertNotNull(tl.get())
        standalone.dispose()
        assertNull("dispose() on EDT must remove GlowMaskRenderer.threadWorkspace", tl.get())
        assertFalse(standalone.isGlowActive())
        assertFalse(standalone.isKeywordBalanceActive())
        // Second dispose() must be a safe no-op
        standalone.dispose()

        // Verify documentChanged executes cleanly on an edit
        myFixture.configureByText("edit.txt", "hello")
        cm.setGlobalScheme(bladeRunnerScheme)
        svc.refresh()
        WriteCommandAction.runWriteCommandAction(project) {
            myFixture.editor.document.insertString(5, " world")
        }
    }

    fun testAppListenerHandlesLifecycleEventsSafely() {
        val listener = BladeRunnerAppListener()
        val cm = EditorColorsManager.getInstance()
        cm.setGlobalScheme(bladeRunnerScheme)

        listener.globalSchemeChange(bladeRunnerScheme)
        listener.powerSaveStateChanged()
        listener.pluginLoaded(fakeDescriptor("io.github.alibi85.bladerunner"))
        listener.pluginLoaded(fakeDescriptor("izhangzhihao.rainbow.brackets"))
        listener.pluginLoaded(fakeDescriptor("some.other.plugin"))
        listener.pluginUnloaded(fakeDescriptor("izhangzhihao.rainbow.brackets"), false)
        // Unrelated plugin beforePluginUnload must NOT dispose our service
        listener.beforePluginUnload(fakeDescriptor("some.other.plugin"), false)
        assertTrue(BladeRunnerGlowService.getInstance().isKeywordBalanceActive())
    }
}
