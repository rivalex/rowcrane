package dev.rowcrane.plugin.diagnostics

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.postgres.PostgresCopy
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.TargetMapping
import dev.rowcrane.plugin.direct.CountingOutputStream
import dev.rowcrane.plugin.direct.DirectConnectionCancelledException
import dev.rowcrane.plugin.direct.DirectConnectionException
import dev.rowcrane.plugin.direct.DirectSessionFactory
import java.sql.SQLException

/**
 * Streams the selected PostgreSQL table with `COPY ... TO STDOUT` over a direct JDBC connection
 * and reports rows, megabytes and throughput.
 */
class CopyOutAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && DataSourceResolver.selectedTables(e).size == 1
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val (resolved, table) = DataSourceResolver.selectedTables(e).singleOrNull() ?: return
        val target = TargetMapping.targetOf(resolved)
        if (target == null || target.engine != Engine.POSTGRESQL) {
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.copy.out.postgres.only"))
            return
        }
        CopyTask(project, target, table).queue()
    }

    private class CopyTask(
        private val project: Project,
        private val target: Target,
        private val table: TableRef,
    ) : Task.Backgroundable(project, RowcraneBundle.message("task.copy.out.title"), true) {

        override fun run(indicator: ProgressIndicator) {
            try {
                DirectSessionFactory(project).openConnection(target).use { direct ->
                    indicator.checkCanceled()
                    val connection = direct.connection
                    val counter = CountingOutputStream()
                    val start = System.nanoTime()
                    val rows = PostgresCopy.copyOut(connection, table, counter)
                    val seconds = (System.nanoTime() - start) / 1_000_000_000.0
                    val megabytes = counter.count / 1_048_576.0
                    val megabytesPerSecond = if (seconds > 0) megabytes / seconds else 0.0
                    RowcraneNotifier.info(
                        project,
                        RowcraneBundle.message(
                            "notification.copy.out.result",
                            table.name,
                            rows.toString(),
                            String.format("%.2f", megabytes),
                            String.format("%.2f", seconds),
                            String.format("%.2f", megabytesPerSecond),
                        ),
                    )
                }
            } catch (ex: DirectConnectionCancelledException) {
                RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
            } catch (ex: DirectConnectionException) {
                val message = ex.message ?: ex.toString()
                if (ex.refusal) RowcraneNotifier.warning(project, message) else RowcraneNotifier.error(project, message)
            } catch (ex: SQLException) {
                RowcraneNotifier.error(
                    project,
                    RowcraneBundle.message("error.direct.copy.failed", target.displayName, ex.sqlState ?: "-"),
                )
            }
        }

        override fun onCancel() {
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
        }
    }
}
