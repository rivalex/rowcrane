package dev.rowcrane.plugin.sync

import com.intellij.database.psi.DbElement
import com.intellij.database.view.DatabaseView
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.SimpleListCellRenderer
import dev.rowcrane.engine.core.Environment
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.environment.EnvironmentColouring
import javax.swing.JList

/**
 * Sets the environment tag of the one selected data source from a popup list.
 */
class SetEnvironmentAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val elements = e.getData(LangDataKeys.PSI_ELEMENT_ARRAY).orEmpty()
        e.presentation.isEnabled = e.project != null &&
            elements.filterIsInstance<DbElement>().map { it.dataSource.uniqueId }.distinct().size == 1
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val resolved = DataSourceResolver.fromEvent(e).distinctBy { it.dbDataSource.uniqueId }.singleOrNull() ?: return
        EnvironmentPopup.create(project, resolved.dbDataSource.uniqueId, resolved.dbDataSource.name)
            .showInBestPositionFor(e.dataContext)
    }
}

/** The popup that sets the environment tag of one data source: from the action and from the tag in the Database tree. */
internal object EnvironmentPopup {
    fun create(project: Project, id: String, name: String): JBPopup =
        JBPopupFactory.getInstance()
            .createPopupChooserBuilder(Environment.entries.toList())
            .setTitle(RowcraneBundle.message("popup.environment.title", name))
            .setRenderer(EnvironmentRenderer(EnvironmentTags.get(id)))
            .setSelectedValue(EnvironmentTags.get(id), true)
            .setItemChosenCallback { chosen ->
                EnvironmentTags.set(id, chosen)
                // The tag is kept per application: every open project shows it, with the colour of the tag.
                EnvironmentColouring.applyAll()
                RowcraneNotifier.info(
                    project,
                    RowcraneBundle.message("notification.environment.set", name, RowcraneBundle.message("environment.${chosen.name}")),
                )
            }
            .createPopup()
}

private class EnvironmentRenderer(private val current: Environment) : SimpleListCellRenderer<Environment>() {
    override fun customize(list: JList<out Environment>, value: Environment?, index: Int, selected: Boolean, hasFocus: Boolean) {
        val label = value?.let { RowcraneBundle.message("environment.${it.name}") }.orEmpty()
        text = if (value != null && value == current) "\u2713 $label" else label
    }
}
