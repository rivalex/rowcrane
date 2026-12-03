package dev.rowcrane.plugin.environment

import com.intellij.database.psi.DbDataSource
import com.intellij.database.psi.DbPsiFacade
import com.intellij.database.view.DatabaseColorManager
import com.intellij.database.view.DatabaseView
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import dev.rowcrane.engine.core.EnvironmentColours
import dev.rowcrane.plugin.sync.EnvironmentTags

/**
 * Colours each tagged data source with the IDE colour of its environment, through the data source colour of the IDE.
 * The rules (palette names, never replacing a colour chosen by hand) are in `EnvironmentColours`. The colour is set on
 * the data source itself, in the local workspace of the project (never in the files shared through VCS), and written
 * even when it equals an inherited one.
 */
internal object EnvironmentColouring {
    const val ENABLED_KEY = "dev.rowcrane.environment.colour.enabled"
    private const val OWNED_PREFIX = "dev.rowcrane.environment.colour.owned."

    fun enabled(): Boolean = PropertiesComponent.getInstance().getBoolean(ENABLED_KEY, true)

    fun setEnabled(value: Boolean) = PropertiesComponent.getInstance().setValue(ENABLED_KEY, value, true)

    /** Applies the rules to every data source of every open project and refreshes the Database views. */
    fun applyAll() {
        for (project in ProjectManager.getInstance().openProjects) {
            DbPsiFacade.getInstance(project).dataSources.forEach { apply(project, it) }
            DatabaseView.refreshViewNicely(project)
        }
    }

    /** Applies the rules to the data sources of [project] only: used when the project opens. */
    fun applyTo(project: Project) {
        DbPsiFacade.getInstance(project).dataSources.forEach { apply(project, it) }
        DatabaseView.refreshViewNicely(project)
    }

    /** Third argument of setColorId: false keeps the colours a user gave to schemas and tables below the data source. */
    private const val CLEAR_CHILDREN = false

    /** Fourth argument of setColorId: false stores the colour in the workspace, never in the files shared through VCS. */
    private const val SHARED = false

    private fun apply(project: Project, dataSource: DbDataSource) {
        try {
            val properties = PropertiesComponent.getInstance()
            val ownedKey = OWNED_PREFIX + dataSource.uniqueId
            val dot = EnvironmentDotSettings.getInstance().dot(EnvironmentTags.get(dataSource.uniqueId))
            val change = EnvironmentColours.change(
                enabled = enabled(),
                declared = DatabaseColorManager.getDeclaredColorId(project, dataSource),
                owned = properties.getValue(ownedKey),
                wanted = dot?.let { EnvironmentColours.ideColour(it) },
            )
            when (change) {
                is EnvironmentColours.Change.Set -> {
                    DatabaseColorManager.setColorId(dataSource, change.id, CLEAR_CHILDREN, SHARED)
                    properties.setValue(ownedKey, change.id)
                }
                EnvironmentColours.Change.Clear -> {
                    DatabaseColorManager.setColorId(dataSource, null, CLEAR_CHILDREN, SHARED)
                    properties.unsetValue(ownedKey)
                }
                EnvironmentColours.Change.Keep -> Unit
            }
        } catch (_: LinkageError) {
            // The colour API of the IDE changed: the colour is cosmetic, safety never depends on it.
        }
    }
}
