package dev.rowcrane.plugin.compare

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.compare.QuickCompareRun
import dev.rowcrane.engine.core.compare.TableComparison
import dev.rowcrane.engine.core.sync.PREVIEW_ROW_LIMIT
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.direct.DirectConnectionCancelledException
import dev.rowcrane.plugin.direct.DirectConnectionException
import dev.rowcrane.plugin.direct.DirectSessionFactory
import dev.rowcrane.plugin.sync.SyncEngines
import dev.rowcrane.plugin.sync.SyncErrors
import java.util.concurrent.CancellationException

/** The compared tables of one run, with when it ended ([finishedAt], epoch milliseconds) and how long it took. */
internal class QuickCompareResult(val tables: List<TableComparison>, val finishedAt: Long, val elapsedMillis: Long)

/**
 * Compares side A with side B of [choice] (read-only): opens both direct connections, runs [QuickCompareRun] and closes
 * both in every outcome. [onResult] runs on the event dispatch thread; [onDone] runs after it or after a failure or a cancel.
 */
internal class QuickCompareTask(
    private val project: Project,
    private val choice: QuickCompareChoice,
    private val onResult: (QuickCompareResult) -> Unit,
    private val onDone: () -> Unit = {},
) : Task.Backgroundable(project, RowcraneBundle.message("task.compare.title"), true) {

    private var result: QuickCompareResult? = null

    override fun run(indicator: ProgressIndicator) {
        indicator.isIndeterminate = true
        val a = choice.a
        val b = choice.b
        val started = System.nanoTime()
        // The data source a SQLException is about: A while it is opened, then B, then both.
        var failingName = a.target.displayName
        try {
            val tables = DirectSessionFactory(project).openConnection(a.target).use { connectionA ->
                failingName = b.target.displayName
                DirectSessionFactory(project).openConnection(b.target).use { connectionB ->
                    failingName = "${a.target.displayName} / ${b.target.displayName}"
                    indicator.checkCanceled()
                    QuickCompareRun(SyncEngines.dialectOf(a.target.engine), SyncEngines.dialectOf(b.target.engine)).run(
                        connectionA.connection,
                        connectionB.connection,
                        a.defs,
                        b.defs,
                        a.target.engine == b.target.engine,
                        listLimit = PREVIEW_ROW_LIMIT,
                        checkCanceled = indicator::checkCanceled,
                    )
                }
            }
            result = QuickCompareResult(tables, System.currentTimeMillis(), (System.nanoTime() - started) / 1_000_000)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: DirectConnectionCancelledException) {
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
        } catch (e: Exception) {
            val message = SyncErrors.describe(e, failingName, failingName)
            val refusal = e is DirectConnectionException && e.refusal
            if (refusal) RowcraneNotifier.warning(project, message) else RowcraneNotifier.error(project, message)
        }
    }

    override fun onSuccess() {
        result?.let(onResult)
    }

    override fun onCancel() {
        RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
    }

    override fun onFinished() {
        onDone()
    }
}
