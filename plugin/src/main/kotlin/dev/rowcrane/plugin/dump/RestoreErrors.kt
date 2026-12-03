package dev.rowcrane.plugin.dump

import dev.rowcrane.engine.core.dump.RestoreFormatException
import dev.rowcrane.engine.core.dump.RestoreMessages
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.datagrip.ConnectionNotEstablishedException
import dev.rowcrane.plugin.direct.DirectConnectionException
import java.sql.SQLException

/**
 * The user-visible text of a restore failure before the restore runs. Built from the data source name, the SQLState,
 * the line and reason of a format error and the exception class only: the message of a driver error can carry a value
 * and is never shown.
 */
internal object RestoreErrors {
    /** The text for a dump file that is refused: its line and the bundle text of its reason. */
    fun format(e: RestoreFormatException): String {
        val text = RestoreMessages.failure(e)
        val reason = RowcraneBundle.message("restore.format.reason." + e.reason.name.lowercase().replace('_', '.'))
        return RowcraneBundle.message(text.key, *text.args.dropLast(1).toTypedArray(), reason)
    }

    fun readFailed(e: Throwable, file: String): String =
        RowcraneBundle.message("error.restore.read.failed", file, e.javaClass.simpleName)

    fun databasesFailed(e: Throwable, dataSourceName: String): String = when (e) {
        is ConnectionNotEstablishedException -> e.message
        is SQLException -> RowcraneBundle.message("error.restore.databases.sql", dataSourceName, e.sqlState ?: "-")
        else -> RowcraneBundle.message("error.restore.databases.failed", dataSourceName, e.javaClass.simpleName)
    }

    fun checkFailed(e: Throwable, dataSourceName: String): String = when (e) {
        is DirectConnectionException -> e.message.orEmpty()
        is SQLException -> RowcraneBundle.message("error.restore.check.sql", dataSourceName, e.sqlState ?: "-")
        else -> RowcraneBundle.message("error.restore.check.failed", dataSourceName, e.javaClass.simpleName)
    }

    fun runFailed(e: Throwable, dataSourceName: String): String = when (e) {
        is DirectConnectionException -> e.message.orEmpty()
        is SQLException -> RowcraneBundle.message("error.restore.run.sql", dataSourceName, e.sqlState ?: "-")
        else -> RowcraneBundle.message("error.restore.run.failed", dataSourceName, e.javaClass.simpleName)
    }
}
