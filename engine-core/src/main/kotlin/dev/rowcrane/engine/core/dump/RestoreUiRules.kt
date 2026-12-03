package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Environment
import dev.rowcrane.engine.core.TableRef
import java.time.Duration
import java.time.ZonedDateTime

/** What the user must do before a restore starts. */
public enum class RestoreConfirmation { NONE, CONFIRM, TYPED_NAME }

/** The choice a check was made for. */
public data class CheckedChoice(
    public val mode: RestoreMode,
    public val dataSourceId: String,
    public val database: String,
)

/** Rules of the restore dialog that decide what is enabled and what is asked. */
public object RestoreUiRules {
    /** After this time the orphan dialog aborts the restore by itself. */
    public val ORPHAN_DIALOG_TIMEOUT: Duration = Duration.ofMinutes(5)

    /**
     * A new database needs a yes only on a target with production safeguards. An empty database or replace mode needs
     * a yes, and the database name typed in full on a target with production safeguards.
     */
    public fun confirmation(environment: Environment, mode: RestoreMode): RestoreConfirmation {
        val safeguards = environment.requiresProductionSafeguards
        return when (mode) {
            RestoreMode.NEW_DATABASE -> if (safeguards) RestoreConfirmation.CONFIRM else RestoreConfirmation.NONE
            RestoreMode.EMPTY_DATABASE, RestoreMode.REPLACE_TABLES ->
                if (safeguards) RestoreConfirmation.TYPED_NAME else RestoreConfirmation.CONFIRM
        }
    }

    /** Whether [typed] is exactly [database]. */
    public fun typedMatches(typed: String?, database: String): Boolean = typed != null && typed == database

    /** A read-only data source is refused before any check. */
    public fun refusedReadOnly(readOnly: Boolean): Boolean = readOnly

    /** OK is enabled only for the choice that was checked, and only when the check found no blocker. */
    public fun canConfirm(checked: CheckedChoice?, current: CheckedChoice, blockers: List<RestoreBlocker>?): Boolean =
        checked != null && checked == current && blockers != null && blockers.isEmpty()

    /** Name of the backup file of a replace restore, with seconds so that two restores never share a name. */
    public fun backupFileName(database: String, connection: String, at: ZonedDateTime): String {
        val stamp = DumpFileName.pad(at.year, 4) + DumpFileName.pad(at.monthValue, 2) + DumpFileName.pad(at.dayOfMonth, 2) +
            "-" + DumpFileName.pad(at.hour, 2) + DumpFileName.pad(at.minute, 2) + DumpFileName.pad(at.second, 2)
        return DumpFileName.sanitize(database) + "_" + DumpFileName.sanitize(connection) + "_backup_" + stamp +
            DumpFileName.SUFFIX
    }

    /** The choices the engine allows for [key], in the order skip, keep not valid, delete rows, abort. */
    public fun orphanChoices(key: OrphanForeignKey): List<OrphanChoice> =
        listOf(OrphanChoice.SKIP_FOREIGN_KEY, OrphanChoice.NOT_VALID, OrphanChoice.DELETE_ROWS, OrphanChoice.ABORT)
            .filter { it in key.allowedChoices }

    /**
     * Bundle key of the note of the orphan dialog. Both notes take the timeout in minutes and say that the restore is
     * aborted when no choice is made within it. PostgreSQL: its tables are locked while the dialog is open. MySQL: the
     * existing tables of the target are neither locked nor changed while the dialog is open.
     */
    public fun orphanNoteKey(engine: Engine): String = when (engine) {
        Engine.POSTGRESQL -> "dialog.orphan.locked"
        Engine.MYSQL -> "dialog.orphan.before_move"
    }

    /** Longest database name PostgreSQL accepts, in UTF-8 bytes. */
    private const val MAX_NAME_BYTES = 63

    /** Bundle key of the question that asks for the confirmation of a restore in [mode]. */
    public fun confirmationKey(mode: RestoreMode): String = when (mode) {
        RestoreMode.NEW_DATABASE -> "dialog.restore.confirm.new"
        RestoreMode.EMPTY_DATABASE -> "dialog.restore.confirm.empty"
        RestoreMode.REPLACE_TABLES -> "dialog.restore.confirm.replace"
    }

    /**
     * A free name for a new database: `<db>_copy`, then `<db>_copy_2`, `_3` and so on, never one of [existing]. The
     * database part is shortened, by whole characters, so that the name stays within 63 UTF-8 bytes.
     */
    public fun defaultNewName(dumpDatabase: String, existing: Collection<String>): String {
        var n = 1
        while (true) {
            val suffix = if (n == 1) "_copy" else "_copy_$n"
            val name = cut(dumpDatabase, MAX_NAME_BYTES - suffix.length) + suffix
            if (name !in existing) return name
            n++
        }
    }

    /** The database to preselect: [own] when it is among the [listed] ones, else the first of them. */
    public fun defaultTargetDatabase(listed: List<String>, own: String): String =
        if (own in listed) own else listed.firstOrNull() ?: own

    /**
     * The row count of a table for the check result. A negative count is unknown (a table the server never analysed).
     * The count is the single argument and the bundle text picks singular or plural with a choice format, so the host
     * must pass it as a number.
     */
    public fun rowsText(rows: Long, exact: Boolean): MessageText = when {
        rows < 0 -> MessageText("dialog.restore.rows.unknown", emptyList())
        exact -> MessageText("dialog.restore.rows", listOf(rows.toString()))
        else -> MessageText("dialog.restore.rows.about", listOf(rows.toString()))
    }

    /**
     * Bundle key of what a replace does to a foreign key. A key between two replaced tables is added again by the
     * dump itself; another key is added again by the restore when [addedAgain]; the rest are only dropped.
     */
    public fun foreignKeyAction(addedAgain: Boolean, bothReplaced: Boolean): String = when {
        bothReplaced -> "dialog.restore.key.dump"
        addedAgain -> "dialog.restore.key.again"
        else -> "dialog.restore.key.dropped"
    }

    /** [foreignKeyAction] for [key] of a replace that replaces the tables [replaced]. */
    public fun foreignKeyAction(key: ReplaceForeignKey, replaced: Set<TableRef>): String =
        foreignKeyAction(key.addedAgain, key.table in replaced && key.referenced in replaced)

    private fun cut(text: String, maxBytes: Int): String {
        val out = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val size = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
            if (bytes + size > maxBytes) break
            out.appendCodePoint(cp)
            bytes += size
            i += Character.charCount(cp)
        }
        return out.toString()
    }
}
