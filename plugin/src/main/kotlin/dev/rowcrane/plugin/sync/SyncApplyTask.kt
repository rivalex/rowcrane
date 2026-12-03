package dev.rowcrane.plugin.sync

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.sync.ApplyOutcomeText
import dev.rowcrane.engine.core.sync.ApplyResult
import dev.rowcrane.engine.core.sync.OutcomeSeverity
import dev.rowcrane.engine.core.sync.SyncApplyRules
import dev.rowcrane.engine.core.sync.SyncPreviewRules
import dev.rowcrane.engine.core.sync.SyncRequest
import dev.rowcrane.engine.core.sync.SyncRun
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datagrip.DataGripSessionFactory
import dev.rowcrane.plugin.direct.DirectConnectionCancelledException
import dev.rowcrane.plugin.direct.DirectConnectionException
import dev.rowcrane.plugin.direct.DirectSessionFactory
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.CancellationException

private const val INTROSPECT_TIMEOUT_SECONDS = 60

/** Where the undo scripts go: `<user home>/.rowcrane/undo`. */
private fun undoDir(): Path = Path.of(System.getProperty("user.home"), ".rowcrane", "undo")

/**
 * Writes the changes of the approved preview: reads the structure of the target on the DataGrip
 * connection, opens both direct connections, runs [SyncRun.apply] bound to [approvedFingerprint] and closes both in
 * every outcome. A cancel before the commit writes nothing. [onApplied], [onChanged] and [onUncertain] run on the event dispatch
 * thread after the notification; [onDone] runs last in every outcome. Closing the Sync tab does not cancel the task: the
 * task is not tied to the tab, so the notification still arrives.
 */
internal class SyncApplyTask(
    private val project: Project,
    private val setup: SyncSetup,
    private val request: SyncRequest,
    private val approvedFingerprint: String,
    private val onApplied: (ApplyOutcomeText) -> Unit,
    private val onChanged: (ApplyResult.Changed) -> Unit,
    private val onUncertain: (ApplyOutcomeText) -> Unit,
    private val onDone: () -> Unit,
) : Task.Backgroundable(project, RowcraneBundle.message("task.sync.apply.title"), true) {

    private var result: ApplyResult? = null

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
            failingName = setup.source.displayName
            DirectSessionFactory(project).openConnection(setup.source).use { source ->
                failingName = setup.target.displayName
                DirectSessionFactory(project).openConnection(setup.target).use { target ->
                    failingName = "${setup.source.displayName} / ${setup.target.displayName}"
                    // Last point where a cancel is honoured: nothing is written yet.
                    indicator.checkCanceled()
                    result = SyncRun(dialect).apply(
                        source.connection, target.connection, request, targetTables, setup.target.safety.readOnly,
                        approvedFingerprint, undoDir(), Clock.systemDefaultZone(),
                    )
                }
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: DirectConnectionCancelledException) {
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
        } catch (e: Exception) {
            // Once an outcome exists (the apply returned), a failure while closing changes nothing: onFinished reports it.
            if (result != null) return
            val message = SyncErrors.describe(e, failingName, setup.target.displayName)
            val refusal = e is DirectConnectionException && e.refusal
            if (refusal) RowcraneNotifier.warning(project, message) else RowcraneNotifier.error(project, message)
        }
    }

    override fun onCancel() {
        // A cancel after the apply returned does not undo it: its outcome is reported in onFinished.
        if (result == null) RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
    }

    override fun onFinished() {
        try {
            when (val done = result) {
                null -> Unit
                else -> {
                    val text = SyncApplyRules.outcome(done)
                    val message = RowcraneBundle.message(text.key, *text.args.toTypedArray())
                    when (text.severity) {
                        OutcomeSeverity.INFO -> RowcraneNotifier.info(project, message)
                        OutcomeSeverity.WARNING -> RowcraneNotifier.warning(project, message)
                        OutcomeSeverity.ERROR -> RowcraneNotifier.error(project, message)
                    }
                    val line = SyncPreviewRules.resultLine(done)
                    if (done is ApplyResult.Applied && line != null) onApplied(line)
                    if (done is ApplyResult.Changed) onChanged(done)
                    if (done is ApplyResult.CommitUncertain && line != null) onUncertain(line)
                }
            }
        } finally {
            onDone()
        }
    }
}
