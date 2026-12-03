package dev.rowcrane.plugin.diagnostics

import com.intellij.database.psi.DbElement
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.Target
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datagrip.ConnectionNotEstablishedException
import dev.rowcrane.plugin.datagrip.DataGripSessionFactory
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.TargetMapping
import java.rmi.RemoteException
import java.sql.SQLException

/**
 * Opens one session per selected supported data source, all at the same time, and runs `SELECT 1` on each.
 */
class OpenSessionsAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val elements = e.getData(LangDataKeys.PSI_ELEMENT_ARRAY).orEmpty()
        e.presentation.isEnabled = e.project != null && elements.any {
            it is DbElement && TargetMapping.engineOf(it.dataSource.dbms) != null
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val targets = DataSourceResolver.fromEvent(e).mapNotNull { TargetMapping.targetOf(it) }
        if (targets.isEmpty()) return
        OpenSessionsTask(project, targets).queue()
    }

    private class OpenSessionsTask(
        private val project: Project,
        private val targets: List<Target>,
    ) : Task.Backgroundable(project, RowcraneBundle.message("task.open.sessions.title"), true) {

        override fun run(indicator: ProgressIndicator) {
            val factory = DataGripSessionFactory(project)
            val sessions = mutableListOf<DbSession>()
            try {
                for (target in targets) {
                    indicator.checkCanceled()
                    sessions += factory.open(target)
                }
                for (session in sessions) {
                    indicator.checkCanceled()
                    session.query("SELECT 1") { }
                    val displayName = session.target.database
                        ?.let {
                            RowcraneBundle.message(
                                "notification.sessions.name.database",
                                session.target.displayName,
                                it,
                            )
                        }
                        ?: session.target.displayName
                    RowcraneNotifier.info(
                        project,
                        RowcraneBundle.message(
                            "notification.sessions.version",
                            displayName,
                            session.serverVersion.toString(),
                        ),
                    )
                }
                RowcraneNotifier.info(
                    project,
                    RowcraneBundle.message("notification.sessions.open", sessions.size.toString()),
                )
            } catch (ex: ConnectionNotEstablishedException) {
                RowcraneNotifier.error(project, ex.message)
            } catch (ex: RemoteException) {
                RowcraneNotifier.error(project, ex.message ?: ex.toString())
            } catch (ex: SQLException) {
                RowcraneNotifier.error(project, ex.message ?: ex.toString())
            } finally {
                closeAll(sessions)
            }
        }

        override fun onCancel() {
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
        }

        private fun closeAll(sessions: List<DbSession>) {
            for (session in sessions) {
                try {
                    session.close()
                } catch (ex: Exception) {
                    RowcraneNotifier.error(project, ex.message ?: ex.toString())
                }
            }
        }
    }
}
