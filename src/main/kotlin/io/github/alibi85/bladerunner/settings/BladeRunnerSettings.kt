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

    class State(
        var enabled: Boolean = true,
        var nativeP3: Boolean = true,
    ) {
        fun copy(enabled: Boolean = this.enabled, nativeP3: Boolean = this.nativeP3): State =
            State(enabled, nativeP3)
    }

    @Volatile
    private var currentState: State = State()

    override fun getState(): State = currentState

    override fun loadState(state: State) {
        val copy = state.copy()
        currentState = copy
        cachedState = copy
    }

    fun update(transform: State.() -> Unit) {
        val next = currentState.copy()
        next.transform()
        currentState = next
        cachedState = next
    }

    companion object {
        @Volatile
        internal var cachedState: State = State()

        @JvmStatic
        fun getInstance(): BladeRunnerSettings =
            ApplicationManager.getApplication().getService(BladeRunnerSettings::class.java)
    }
}
