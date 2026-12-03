package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import java.util.Locale

/** A message key of the host's bundle and its arguments, all taken from fields of the engine, never from values. */
public data class MessageText(public val key: String, public val args: List<String>)

/** Builds the messages shown for restore blockers, failures and results. */
public object RestoreMessages {
    /** Key `restore.blocker.<kind in lower case with dots>`; the single argument is the names joined by `, `. */
    public fun blocker(b: RestoreBlocker): MessageText =
        MessageText("restore.blocker." + b.kind.name.lowercase().replace('_', '.'), listOf(b.names.joinToString(", ")))

    /**
     * One key per failure class. Arguments come only from the fields of the class: a data error never uses its
     * message, and only a statement error uses the server message. A missing optional field is an empty argument.
     */
    public fun failure(e: RestoreException): MessageText = when (e) {
        is RestoreFormatException ->
            if (e.line == 0L) {
                MessageText("restore.failure.format.no.line", listOf(e.reason.name))
            } else {
                MessageText("restore.failure.format", listOf(e.line.toString(), e.reason.name))
            }
        is RestoreBlockedException ->
            MessageText(
                "restore.failure.blocked",
                listOf(
                    e.blockers.joinToString("; ") {
                        it.kind.name + if (it.names.isEmpty()) "" else " (" + it.names.joinToString(", ") + ")"
                    },
                ),
            )
        is RestoreCancelledException -> MessageText("restore.failure.cancelled", emptyList())
        is RestoreAbortedException -> MessageText("restore.failure.aborted", emptyList())
        is RestoreLockTimeoutException ->
            MessageText("restore.failure.lock.timeout", listOf(e.tables.joinToString(", ") { name(it) }))
        is RestoreStatementException ->
            MessageText(
                if (e.line == 0L) "restore.failure.statement.no.line" else "restore.failure.statement",
                listOfNotNull(
                    e.line.toString().takeIf { e.line != 0L },
                    e.kind,
                    e.objectName.orEmpty(),
                    e.sqlState.orEmpty(),
                    e.condition.orEmpty(),
                    e.constraint.orEmpty(),
                    e.serverMessage.orEmpty(),
                ),
            )
        is RestoreDataException ->
            MessageText(
                "restore.failure.data",
                listOf(
                    name(e.table),
                    e.row?.toString().orEmpty(),
                    e.fileLine?.toString().orEmpty(),
                    e.column.orEmpty(),
                    e.sqlState.orEmpty(),
                    e.condition.orEmpty(),
                    e.constraint.orEmpty(),
                ),
            )
        is RestoreBackupMismatchException ->
            MessageText(
                "restore.failure.backup.mismatch",
                listOf(name(e.table), e.backupRows.toString(), e.targetRows.toString()),
            )
        is RestoreCommitUncertainException -> MessageText("restore.failure.commit.uncertain", emptyList())
        is RestoreSwapUncertainException ->
            MessageText(
                "restore.error.swap_uncertain",
                listOf(e.tables.joinToString(", ") { name(it) }, e.databases.joinToString(", ")),
            )
    }

    /** Key `restore.format.reason.<reason in lower case with dots>`, the text of a [FormatReason]; it has no arguments. */
    public fun formatReason(reason: FormatReason): MessageText =
        MessageText("restore.format.reason." + reason.name.lowercase().replace('_', '.'), emptyList())

    /**
     * The lines of a failure: one for every class, and for a blocked restore the header followed by one [blocker] line
     * per blocker.
     */
    public fun failureLines(e: RestoreException): List<MessageText> = when (e) {
        is RestoreBlockedException ->
            listOf(MessageText("restore.failure.blocked.header", emptyList())) + e.blockers.map { blocker(it) }
        else -> listOf(failure(e))
    }

    /** Cancelled, aborted and blocked restores changed nothing and are warnings; the rest are errors. */
    public fun severity(e: Throwable): Severity = when (e) {
        is RestoreCancelledException, is RestoreAbortedException, is RestoreBlockedException -> Severity.WARNING
        else -> Severity.ERROR
    }

    /**
     * A restore that committed is information, and a warning when a connection could not be closed afterwards or the
     * result carries [warnings].
     */
    public fun successSeverity(closeError: Boolean, warnings: Boolean): Severity =
        if (closeError || warnings) Severity.WARNING else Severity.INFO

    /**
     * The backup a failure notice may name. The backup the engine reports wins. Else the [chosen] file, only when it
     * did not exist before this restore ([chosenExistedBefore] false) and exists now: a file that was already there
     * is not a backup of this restore. Else null.
     */
    public fun backupToName(
        engineBackup: String?,
        chosen: String?,
        chosenExistedBefore: Boolean,
        chosenExistsNow: Boolean,
    ): String? = engineBackup ?: chosen?.takeIf { !chosenExistedBefore && chosenExistsNow }

    /**
     * The lines of a finished restore. First the summary: database, tables created ([totalTables]; in replace mode,
     * recognised by its backup, the tables replaced or created), tables with data
     * (`result.tables`), rows and seconds. Then one line for every orphan choice of [orphans] that was used, with its
     * count, and the backup path on its own line.
     */
    public fun success(
        result: RestoreResult,
        totalTables: Int,
        orphans: List<OrphanOutcome> = result.orphans,
    ): List<MessageText> {
        val seconds = String.format(Locale.ROOT, "%.1f", result.millis / 1000.0)
        val lines = mutableListOf(
            MessageText(
                if (result.backup != null) "restore.success.summary.replace" else "restore.success.summary",
                listOf(result.database, totalTables.toString(), result.tablesWithData.toString(), result.rows.toString(), seconds),
            ),
        )
        val counts = orphans.groupingBy { it.choice }.eachCount()
        ORPHAN_LINES.forEach { (choice, key) ->
            counts[choice]?.let { lines += MessageText(key, listOf(it.toString())) }
        }
        result.backup?.let { lines += MessageText("restore.success.backup.line", listOf(it.toString())) }
        result.warnings.forEach { lines += MessageText(WARNING_KEYS.getValue(it.kind), listOf(it.name)) }
        return lines
    }

    /** The database a new-database restore created was dropped again. */
    public fun newDatabaseDropped(name: String): MessageText = MessageText("restore.new.database.dropped", listOf(name))

    /** The database a new-database restore created is still there. */
    public fun newDatabaseLeft(name: String): MessageText = MessageText("restore.new.database.left", listOf(name))

    /**
     * What to tell about the database of a new-database restore after a failure or a cancel. [created] tells whether the
     * restore created it. A [leftOver] database could not be removed; a created one with no leftover was dropped again;
     * a database the restore never created needs no notice (null).
     */
    public fun newDatabaseNotice(name: String, created: Boolean, leftOver: String?): MessageText? = when {
        leftOver != null -> newDatabaseLeft(leftOver)
        created -> newDatabaseDropped(name)
        else -> null
    }

    /** Bundle key of the text of a restore phase; a host without that key shows the raw [name]. */
    public fun phase(name: String): String = "restore.phase.$name"

    private val WARNING_KEYS = mapOf(
        RestoreWarningKind.VIEW_NOT_CREATED to "restore.warning.view_not_created",
        RestoreWarningKind.SCRATCH_DATABASE_LEFT to "restore.warning.scratch_database_left",
    )

    private val ORPHAN_LINES = listOf(
        OrphanChoice.SKIP_FOREIGN_KEY to "restore.success.orphans.skipped",
        OrphanChoice.NOT_VALID to "restore.success.orphans.not.valid",
        OrphanChoice.DELETE_ROWS to "restore.success.orphans.deleted",
    )

    private fun name(table: TableRef): String = (table.schema?.let { "$it." } ?: "") + table.name
}
