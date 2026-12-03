package dev.rowcrane.plugin.diagnostics

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.RowSink
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.postgres.PostgresIdentifiers
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datagrip.ConnectionNotEstablishedException
import dev.rowcrane.plugin.datagrip.DataGripSessionFactory
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.TargetMapping
import java.rmi.RemoteException
import java.sql.SQLException

/**
 * Streams every row of the selected PostgreSQL table through [dev.rowcrane.plugin.datagrip.RemoteDbSession]
 * and reports rows, characters read and throughput.
 */
class RemoteReadAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && DataSourceResolver.selectedTables(e).size == 1
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val (resolved, table) = DataSourceResolver.selectedTables(e).singleOrNull() ?: return
        val target = TargetMapping.targetOf(resolved)
        if (target == null || target.engine != Engine.POSTGRESQL) {
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.remote.read.postgres.only"))
            return
        }
        ReadTask(project, target, table).queue()
    }

    private class ReadTask(
        private val project: Project,
        private val target: Target,
        private val table: TableRef,
    ) : Task.Backgroundable(project, RowcraneBundle.message("task.remote.read.title"), true) {

        override fun run(indicator: ProgressIndicator) {
            try {
                DataGripSessionFactory(project).open(target).use { session ->
                    var rows = 0L
                    var characters = 0L
                    val sink = RowSink { row ->
                        indicator.checkCanceled()
                        rows++
                        for (value in row) {
                            if (value != null) characters += value.toString().length
                        }
                    }
                    val start = System.nanoTime()
                    session.query("SELECT * FROM ${PostgresIdentifiers.qualified(table)}", sink = sink)
                    val seconds = (System.nanoTime() - start) / 1_000_000_000.0
                    val rowsPerSecond = if (seconds > 0) rows / seconds else 0.0
                    RowcraneNotifier.info(
                        project,
                        RowcraneBundle.message(
                            "notification.remote.read.result",
                            table.name,
                            rows.toString(),
                            characters.toString(),
                            String.format("%.2f", seconds),
                            String.format("%.0f", rowsPerSecond),
                        ),
                    )
                }
            } catch (ex: ConnectionNotEstablishedException) {
                RowcraneNotifier.error(project, ex.message)
            } catch (ex: RemoteException) {
                RowcraneNotifier.error(project, ex.message ?: ex.toString())
            } catch (ex: SQLException) {
                RowcraneNotifier.error(project, ex.message ?: ex.toString())
            }
        }

        override fun onCancel() {
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
        }
    }
}
