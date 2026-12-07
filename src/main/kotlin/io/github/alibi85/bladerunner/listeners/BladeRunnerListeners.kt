package io.github.alibi85.bladerunner.listeners

import com.intellij.ide.PowerSaveMode
import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.wm.IdeFrame
import io.github.alibi85.bladerunner.highlighting.RainbowBracketScanner
import io.github.alibi85.bladerunner.render.MacDisplayGamutDetector
import io.github.alibi85.bladerunner.ui.BladeRunnerGlowService

private const val PLUGIN_ID = "io.github.alibi85.bladerunner"

class BladeRunnerAppListener :
    ProjectActivity,
    ApplicationActivationListener,
    EditorColorsListener,
    PowerSaveMode.Listener,
    DynamicPluginListener {

    override suspend fun execute(project: Project) {
        val svc = BladeRunnerGlowService.getInstance()
        svc.ensureInstalled(syncNativeP3 = false)
        svc.refresh()
    }

    override fun applicationActivated(ideFrame: IdeFrame) {
        if (SystemInfo.isMac) MacDisplayGamutDetector.invalidateCache()
        val svc = BladeRunnerGlowService.getInstance()
        svc.ensureInstalled(syncNativeP3 = false)
        svc.syncNativeP3()
    }

    override fun globalSchemeChange(scheme: EditorColorsScheme?) {
        val svc = BladeRunnerGlowService.getInstance()
        svc.ensureInstalled(syncNativeP3 = false)
        svc.refresh(clearAtlas = true)
    }

    override fun powerSaveStateChanged() {
        BladeRunnerGlowService.getInstance().refresh()
    }

    override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) {
        val id = pluginDescriptor.pluginId.idString
        if (id == PLUGIN_ID) {
            val svc = BladeRunnerGlowService.getInstance()
            svc.ensureInstalled(syncNativeP3 = false)
            svc.refresh(clearAtlas = true)
        } else if (id in RainbowBracketScanner.THIRD_PARTY_RAINBOW_PLUGIN_IDS) {
            BladeRunnerGlowService.getInstance().refresh()
        }
    }

    override fun beforePluginUnload(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        if (pluginDescriptor.pluginId.idString == PLUGIN_ID) {
            BladeRunnerGlowService.getInstance().dispose()
        }
    }

    override fun pluginUnloaded(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        if (pluginDescriptor.pluginId.idString in RainbowBracketScanner.THIRD_PARTY_RAINBOW_PLUGIN_IDS) {
            BladeRunnerGlowService.getInstance().refresh()
        }
    }
}
