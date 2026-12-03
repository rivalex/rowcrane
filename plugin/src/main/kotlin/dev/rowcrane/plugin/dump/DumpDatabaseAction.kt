package dev.rowcrane.plugin.dump

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.dump.DumpMessages
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.sync.SyncCatalogs
import dev.rowcrane.plugin.sync.SyncSelection

/**
 * Dumps a PostgreSQL or MySQL database into a new compressed file: the dialog asks for the content, the tables, the tables
 * without data and the file name, then [DumpTask] runs in the background. The selection rules are those of the sync
 * dialog: a data source, a database, a schema or tables of one schema.
 */
class DumpDatabaseAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && SyncSelection.of(e)?.target?.engine in setOf(Engine.POSTGRESQL, Engine.MYSQL)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val selection = SyncSelection.of(e) ?: return
        val database = DumpMessages.dumpDatabase(selection.target.engine, selection.target.database, selection.schema) {
            SyncCatalogs.urlDatabaseOf(project, selection.resolved.dbDataSource)
        }
        if (database == null) {
            RowcraneNotifier.error(project, RowcraneBundle.message("error.dump.no.database", selection.target.displayName))
            return
        }
        val target = selection.target.copy(database = database)
        val dialog = DumpDialog(project, selection, target, database)
        if (!dialog.showAndGet()) return
        val result = dialog.result()
        DumpTask(project, target.copy(database = result.database), result.database, result.options, result.path).queue()
    }
}
