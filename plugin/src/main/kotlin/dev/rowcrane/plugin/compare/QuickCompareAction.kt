package dev.rowcrane.plugin.compare

import com.intellij.database.psi.DbPsiFacade
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.ContentFactory
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datasource.TargetMapping
import dev.rowcrane.plugin.sync.SyncSelection

private const val TOOL_WINDOW_ID = "Rowcrane"

/**
 * Starts a Quick Compare: the dialog reads the lists on the DataGrip connection and asks for the two sides, the compare
 * runs in the background ([QuickCompareTask]) and the result is shown in the Rowcrane tool window. Nothing is written.
 */
class QuickCompareAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && SyncSelection.of(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val selection = SyncSelection.of(e) ?: return
        val dataSources = DbPsiFacade.getInstance(project).dataSources.filter { TargetMapping.engineOf(it.dbms) != null }
        val dialog = QuickCompareDialog(project, selection, dataSources)
        if (!dialog.showAndGet()) return
        val choice = dialog.result()
        if (choice == null) {
            RowcraneNotifier.error(project, RowcraneBundle.message("error.sync.target.unavailable"))
            return
        }
        QuickCompareTask(project, choice, onResult = { showResult(project, choice, it) }).queue()
    }
}

private fun showResult(project: Project, choice: QuickCompareChoice, result: QuickCompareResult) {
    val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
    toolWindow.show {
        val title = RowcraneBundle.message("compare.title", choice.a.target.displayName, choice.b.target.displayName)
        val content = ContentFactory.getInstance().createContent(QuickComparePanel(project, choice, result), title, false)
        content.isCloseable = true
        toolWindow.contentManager.addContent(content)
        toolWindow.contentManager.setSelectedContent(content)
    }
}
