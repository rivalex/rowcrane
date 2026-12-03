package dev.rowcrane.plugin.diagnostics

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.direct.RemoteAcceptance
import dev.rowcrane.plugin.direct.RowcraneCredentials

/**
 * Forgets the password and the remote host confirmation Rowcrane kept for the selected data sources.
 */
class ForgetDirectConnectionAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && DataSourceResolver.fromEvent(e).isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val ids = DataSourceResolver.fromEvent(e).map { it.dbDataSource.uniqueId }.distinct()
        if (ids.isEmpty()) return
        // The password safe can block: never call it on the event dispatch thread.
        ApplicationManager.getApplication().executeOnPooledThread {
            for (id in ids) {
                RowcraneCredentials(id).forget()
                RemoteAcceptance(id).forget()
            }
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.direct.forget", ids.size.toString()))
        }
    }
}
