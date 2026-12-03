package dev.rowcrane.plugin.dump

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.dump.DumpMessages
import dev.rowcrane.engine.core.dump.RestoreConfirmation
import dev.rowcrane.engine.core.dump.RestoreUiRules
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.sync.SyncCatalogs
import dev.rowcrane.plugin.sync.SyncSelection

/**
 * Restores a Rowcrane PostgreSQL or MySQL dump: [RestoreDialog], a wizard, reads the file the user picks, shows its
 * header, asks for the target and the mode and checks the choice, then the confirmation the target requires
 * is asked. The selection is a data source or a database.
 * After the confirmation, [RestoreTask] runs the restore in the background.
 */
class RestoreDatabaseAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val selection = if (e.project == null) null else SyncSelection.of(e)
        e.presentation.isEnabled = selection != null &&
            (selection.target.engine == Engine.POSTGRESQL || selection.target.engine == Engine.MYSQL) &&
            selection.tables.isEmpty() && (selection.schema == null || selection.target.engine == Engine.MYSQL)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val selection = SyncSelection.of(e) ?: return
        val ownDatabase = DumpMessages.dumpDatabase(selection.target.engine, selection.target.database, selection.schema) {
            SyncCatalogs.urlDatabaseOf(project, selection.resolved.dbDataSource)
        }
        if (ownDatabase == null) {
            RowcraneNotifier.error(project, RowcraneBundle.message("error.restore.no.database", selection.target.displayName))
            return
        }
        val target = selection.target.copy(database = ownDatabase)
        val dialog = RestoreDialog(project, target, ownDatabase)
        if (!dialog.showAndGet()) return
        val result = dialog.result()
        if (!confirmed(project, result)) return
        RestoreTask(project, result).queue()
    }

    /** Asks what the target requires: nothing, a yes, or the database name typed in full. */
    private fun confirmed(project: Project, result: RestoreDialogResult): Boolean {
        val environment = result.target.safety.environment
        val confirmation = RestoreUiRules.confirmation(environment, result.mode)
        if (confirmation == RestoreConfirmation.NONE) return true
        val message = RowcraneBundle.message(
            RestoreUiRules.confirmationKey(result.mode),
            result.database,
            result.target.displayName,
            RowcraneBundle.message("environment.${environment.name}"),
            result.inventory.header.database,
        )
        val title = RowcraneBundle.message("dialog.restore.confirm.title")
        // OK of the dialog stays disabled until the typed name matches, so a wrong name cannot be confirmed.
        val typedName = if (confirmation == RestoreConfirmation.TYPED_NAME) result.database else null
        return ConfirmDialog(project, title, message, typedName).showAndGet()
    }
}
