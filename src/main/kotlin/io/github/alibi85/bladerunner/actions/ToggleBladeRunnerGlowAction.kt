package io.github.alibi85.bladerunner.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAware
import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import io.github.alibi85.bladerunner.ui.BladeRunnerGlowService

class ToggleBladeRunnerGlowAction : ToggleAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun isSelected(e: AnActionEvent): Boolean =
        BladeRunnerSettings.getInstance().state.enabled

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        BladeRunnerSettings.getInstance().update { enabled = state }
        BladeRunnerGlowService.getInstance().ensureInstalled()
        BladeRunnerGlowService.getInstance().refresh()
    }
}
