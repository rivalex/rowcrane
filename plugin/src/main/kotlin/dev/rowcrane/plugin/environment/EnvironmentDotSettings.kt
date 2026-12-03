package dev.rowcrane.plugin.environment

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import dev.rowcrane.engine.core.Environment
import dev.rowcrane.engine.core.EnvironmentDot
import dev.rowcrane.engine.core.EnvironmentDots

/**
 * The dot the user chose for each environment tag, kept at application level. A missing or unknown stored name
 * reads as the default dot of the tag.
 */
@State(name = "RowcraneEnvironmentDots", storages = [Storage("rowcrane.xml")])
class EnvironmentDotSettings : PersistentStateComponent<EnvironmentDotSettings.DotState> {
    class DotState {
        /** Chosen dot name by environment name. */
        var dots: MutableMap<String, String> = HashMap()
    }

    private var current = DotState()

    override fun getState(): DotState = current

    override fun loadState(state: DotState) {
        current = state
    }

    /** The dot to show for [environment]; null for UNKNOWN. */
    fun dot(environment: Environment): EnvironmentDot? = EnvironmentDots.decode(current.dots[environment.name], environment)

    fun setDot(environment: Environment, dot: EnvironmentDot) {
        if (environment == Environment.UNKNOWN) return
        current.dots[environment.name] = dot.name
    }

    companion object {
        fun getInstance(): EnvironmentDotSettings =
            ApplicationManager.getApplication().getService(EnvironmentDotSettings::class.java)
    }
}
