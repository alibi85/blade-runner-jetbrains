package io.github.alibi85.bladerunner.listeners

import com.intellij.ide.PowerSaveMode
import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.IdeFrame
import io.github.alibi85.bladerunner.highlighting.RainbowBracketScanner
import io.github.alibi85.bladerunner.render.MacDisplayGamutDetector
import io.github.alibi85.bladerunner.ui.BladeRunnerGlowService

private const val PLUGIN_ID = "io.github.alibi85.bladerunner"

class BladeRunnerStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        BladeRunnerGlowService.getInstance().ensureInstalled(syncNativeP3 = false)
        BladeRunnerGlowService.getInstance().refresh()
    }
}

class BladeRunnerAppActivationListener : ApplicationActivationListener {
    override fun applicationActivated(ideFrame: IdeFrame) {
        if (SystemInfo.isMac) MacDisplayGamutDetector.invalidateCache()
        BladeRunnerGlowService.getInstance().ensureInstalled(syncNativeP3 = false)
        BladeRunnerGlowService.getInstance().syncNativeP3()
    }
}

class BladeRunnerColorsListener : EditorColorsListener {
    override fun globalSchemeChange(scheme: EditorColorsScheme?) {
        BladeRunnerGlowService.getInstance().ensureInstalled(syncNativeP3 = false)
        BladeRunnerGlowService.getInstance().refresh(clearAtlas = true)
    }
}

class BladeRunnerPowerSaveListener : PowerSaveMode.Listener {
    override fun powerSaveStateChanged() {
        BladeRunnerGlowService.getInstance().refresh()
    }
}

class BladeRunnerDynamicPluginListener : DynamicPluginListener {
    override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) {
        val id = pluginDescriptor.pluginId.idString
        if (id == PLUGIN_ID) {
            BladeRunnerGlowService.getInstance().ensureInstalled(syncNativeP3 = false)
            BladeRunnerGlowService.getInstance().refresh(clearAtlas = true)
        } else if (id in RainbowBracketScanner.THIRD_PARTY_RAINBOW_PLUGIN_IDS) {
            BladeRunnerGlowService.getInstance().refresh()
        }
    }

    override fun beforePluginUnload(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        val id = pluginDescriptor.pluginId.idString
        if (id == PLUGIN_ID) {
            BladeRunnerGlowService.getInstance().dispose()
        }
    }

    override fun pluginUnloaded(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        val id = pluginDescriptor.pluginId.idString
        if (id in RainbowBracketScanner.THIRD_PARTY_RAINBOW_PLUGIN_IDS) {
            BladeRunnerGlowService.getInstance().refresh()
        }
    }
}
