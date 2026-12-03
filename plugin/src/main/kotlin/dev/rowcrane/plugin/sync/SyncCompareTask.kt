package dev.rowcrane.plugin.sync

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.sync.Preview
import dev.rowcrane.engine.core.sync.SyncRun
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datagrip.DataGripSessionFactory
import dev.rowcrane.plugin.direct.DirectConnectionCancelledException
import dev.rowcrane.plugin.direct.DirectConnectionException
import dev.rowcrane.plugin.direct.DirectSessionFactory
import java.util.concurrent.CancellationException

private const val INTROSPECT_TIMEOUT_SECONDS = 60

/**
 * Compares the source with the target of [setup]: reads the structure of the target on the
 * DataGrip connection, opens both direct connections, runs [SyncRun.compare] and closes both in every outcome.
 * [onResult] runs on the event dispatch thread; [onDone] runs after it or after a failure or a cancel.
 */
internal class SyncCompareTask(
    private val project: Project,
    private val setup: SyncSetup,
    private val onResult: (Preview) -> Unit,
    private val onDone: () -> Unit = {},
) : Task.Backgroundable(project, RowcraneBundle.message("task.sync.compare.title"), true) {

    private var preview: Preview? = null

    override fun run(indicator: ProgressIndicator) {
        indicator.isIndeterminate = true
        // The data source a SQLException is about: the target while its structure is read, then both.
        var failingName = setup.target.displayName
        try {
            val dialect = SyncEngines.dialectOf(setup.source.engine)
            val targetTables = DataGripSessionFactory(project, INTROSPECT_TIMEOUT_SECONDS).open(setup.target).use {
                SyncEngines.targetTables(it, setup)
            }
            indicator.checkCanceled()
            val request = setup.request()
            failingName = setup.source.displayName
            val result = DirectSessionFactory(project).openConnection(setup.source).use { source ->
                failingName = setup.target.displayName
                DirectSessionFactory(project).openConnection(setup.target).use { target ->
                    failingName = "${setup.source.displayName} / ${setup.target.displayName}"
                    indicator.checkCanceled()
                    SyncRun(dialect).compare(
                        source.connection, target.connection, request, targetTables, setup.target.safety.readOnly,
                    )
                }
            }
            preview = result
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: DirectConnectionCancelledException) {
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
        } catch (e: Exception) {
            val message = SyncErrors.describe(e, failingName, setup.target.displayName)
            val refusal = e is DirectConnectionException && e.refusal
            if (refusal) RowcraneNotifier.warning(project, message) else RowcraneNotifier.error(project, message)
        }
    }

    override fun onSuccess() {
        preview?.let(onResult)
    }

    override fun onCancel() {
        RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
    }

    override fun onFinished() {
        onDone()
    }
}
