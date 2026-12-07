package io.github.alibi85.bladerunner.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

@Service(Service.Level.APP)
@State(
    name = "BladeRunnerSettings",
    storages = [Storage("blade-runner.xml")],
)
class BladeRunnerSettings : PersistentStateComponent<BladeRunnerSettings.State> {

    data class State(
        var enabled: Boolean = true,
        var nativeP3: Boolean = true,
    )

    @Volatile
    private var currentState: State = State()

    override fun getState(): State = currentState

    override fun loadState(state: State) {
        currentState = state.copy()
    }

    fun update(transform: State.() -> Unit) {
        val next = currentState.copy()
        next.transform()
        currentState = next
    }

    companion object {
        fun getInstance(): BladeRunnerSettings =
            ApplicationManager.getApplication().getService(BladeRunnerSettings::class.java)
    }
}
