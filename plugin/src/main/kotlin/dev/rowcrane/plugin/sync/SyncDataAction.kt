package dev.rowcrane.plugin.sync

import com.intellij.database.psi.DbPsiFacade
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.ContentFactory
import dev.rowcrane.engine.core.sync.Preview
import dev.rowcrane.engine.core.sync.SyncChoices
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.TargetMapping

private const val TOOL_WINDOW_ID = "Rowcrane"

/**
 * Starts a data sync: the dialog reads the lists on the DataGrip connection and asks for the tables, the target and the keys,
 * compares in the background ([SyncCompareTask] runs `SyncRun.compare`) and shows the preview in the Rowcrane tool window. Nothing is written here.
 */
class SyncDataAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && SyncSelection.of(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val selection = SyncSelection.of(e) ?: return
        val engine = selection.target.engine
        val targets = DbPsiFacade.getInstance(project).dataSources
            .filter { TargetMapping.engineOf(it.dbms) == engine }
        val dialog = SyncDialog(project, selection, targets)
        if (!dialog.showAndGet()) return
        val result = dialog.result()
        val source = DataSourceResolver.resolve(project, selection.resolved.dbDataSource, result.sourceDatabase)
            ?.let { TargetMapping.targetOf(it) }
        val resolved = DataSourceResolver.resolve(project, result.targetDataSource, result.targetDatabase)
        val target = resolved?.let { TargetMapping.targetOf(it) }
        if (source == null || target == null) {
            RowcraneNotifier.error(project, RowcraneBundle.message("error.sync.target.unavailable"))
            return
        }
        val dialect = SyncEngines.dialectOf(engine)
        val setup = SyncSetup(
            source = source,
            sourceSchema = result.sourceSchema,
            target = target,
            targetSchema = result.targetSchema,
            operations = result.operations,
            sourceTables = SyncChoices.syncTables(dialect, result.sourceDefs, result.choices),
            choices = result.choices,
        )
        SyncCompareTask(project, setup, onResult = { showPreview(project, setup, it) }).queue()
    }
}

private fun showPreview(project: Project, setup: SyncSetup, preview: Preview) {
    val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
    toolWindow.show {
        val title = RowcraneBundle.message("preview.title", setup.source.displayName, setup.target.displayName)
        val content = ContentFactory.getInstance().createContent(SyncPreviewPanel(project, setup, preview), title, false)
        content.isCloseable = true
        toolWindow.contentManager.addContent(content)
        toolWindow.contentManager.setSelectedContent(content)
    }
}
