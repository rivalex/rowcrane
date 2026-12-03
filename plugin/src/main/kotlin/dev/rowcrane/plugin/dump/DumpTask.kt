package dev.rowcrane.plugin.dump

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpCancelledException
import dev.rowcrane.engine.core.dump.DumpMessages
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpProgress
import dev.rowcrane.engine.core.dump.MessageText
import dev.rowcrane.engine.core.dump.ProgressText
import dev.rowcrane.engine.core.dump.Severity
import dev.rowcrane.engine.mysql.dump.MysqlDump
import dev.rowcrane.engine.postgres.dump.PostgresDump
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.direct.DirectConnectionCancelledException
import dev.rowcrane.plugin.direct.DirectConnectionException
import dev.rowcrane.plugin.direct.DirectSessionFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.CancellationException

/**
 * Writes a dump of [database] into the new file [path]: opens the direct connection, runs [PostgresDump.dump] or
 * [MysqlDump.dump] by the engine of the target and closes the connection in every outcome. The file is never
 * overwritten: an existing name is reported. A cancel deletes the partial file (the engine does it) and is reported
 * as cancelled.
 */
internal class DumpTask(
    private val project: Project,
    private val target: Target,
    private val database: String,
    private val options: DumpOptions,
    private val path: Path,
) : Task.Backgroundable(project, RowcraneBundle.message("task.dump.title"), true) {

    /** True once an outcome was shown, so a cancel that arrives afterwards does not show a second one. */
    @Volatile
    private var reported = false

    override fun run(indicator: ProgressIndicator) {
        indicator.isIndeterminate = true
        try {
            val result = DirectSessionFactory(project).openConnection(target).use { direct ->
                indicator.checkCanceled()
                when (target.engine) {
                    Engine.POSTGRESQL -> PostgresDump.dump(
                        direct.connection, database, options, path,
                        IndicatorProgress(indicator), IndicatorCancel(indicator), Clock.systemDefaultZone(), RowcraneVersion.value,
                    )
                    Engine.MYSQL -> MysqlDump.dump(
                        direct.connection, database, options, path,
                        IndicatorProgress(indicator), IndicatorCancel(indicator), Clock.systemDefaultZone(), RowcraneVersion.value,
                    )
                }
            }
            // The size of the file on disk, not the uncompressed size the engine counts; null when it cannot be read.
            val fileBytes = try {
                Files.size(result.path)
            } catch (_: IOException) {
                null
            }
            val lines = DumpMessages.successLines(
                database, result.path.toString(), fileBytes, result.tables, result.tablesWithData, result.rows, result.millis, result.warnings,
            )
            val text = lines.joinToString("\n") { format(it) }
            report {
                when (DumpMessages.successSeverity(result.warnings.isNotEmpty())) {
                    Severity.INFO -> RowcraneNotifier.info(project, text)
                    Severity.WARNING -> RowcraneNotifier.warning(project, text)
                    Severity.ERROR -> RowcraneNotifier.error(project, text)
                }
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: DirectConnectionCancelledException) {
            failed(DumpCancelledException())
        } catch (e: DirectConnectionException) {
            // The text of this error is built by the connection layer from the data source, not from a driver message.
            report { RowcraneNotifier.error(project, e.message.orEmpty()) }
        } catch (e: Exception) {
            failed(e)
        }
    }

    override fun onCancel() {
        if (!reported) failed(DumpCancelledException())
    }

    private fun failed(e: Throwable) {
        val text = format(DumpMessages.failure(e, database))
        report {
            when (DumpMessages.severity(e)) {
                Severity.INFO -> RowcraneNotifier.info(project, text)
                Severity.WARNING -> RowcraneNotifier.warning(project, text)
                Severity.ERROR -> RowcraneNotifier.error(project, text)
            }
        }
    }

    private fun report(show: () -> Unit) {
        reported = true
        show()
    }

    private fun format(text: MessageText): String = RowcraneBundle.message(text.key, *text.args.toTypedArray())
}

/** The cancel button of the progress, read by the dump. */
private class IndicatorCancel(private val indicator: ProgressIndicator) : CancelToken {
    override val cancelled: Boolean get() = indicator.isCanceled
}

/** Shows the line of `ProgressText.dump`: the phase, the table i of n and the rows; the bar follows the tables. */
private class IndicatorProgress(private val indicator: ProgressIndicator) : DumpProgress {
    private var phase = ""
    private var table: String? = null
    private var index = 0
    private var total = 0
    private var rows = 0L

    override fun phase(name: String) {
        phase = name
        refresh()
    }

    override fun table(name: String, index: Int, total: Int) {
        table = name
        this.index = index
        this.total = total
        indicator.isIndeterminate = false
        indicator.fraction = (index - 1).toDouble() / total
        refresh()
    }

    override fun rows(count: Long) {
        rows += count
        refresh()
    }

    override fun bytes(count: Long) {}

    private fun refresh() {
        val text = ProgressText.dump(phase, table, index, total, rows)
        indicator.text = RowcraneBundle.message(text.key, *text.args.toTypedArray())
    }
}
