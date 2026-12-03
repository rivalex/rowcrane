package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import java.nio.file.Path

/**
 * Base of every restore failure. A message is built only from the fields of its class: never from a value of the
 * dump, the server or the driver exception.
 *
 * @property backup the backup file written before the failure, when there is one.
 * @property leftOverDatabase a database created by the restore that could not be removed.
 */
public sealed class RestoreException(message: String) : RuntimeException(message) {
    public var backup: Path? = null
    public var leftOverDatabase: String? = null
}

/** Why a dump file is refused. */
public enum class FormatReason {
    NOT_GZIP,
    NOT_A_ROWCRANE_DUMP,
    WRONG_ENGINE,
    TRUNCATED,
    UNTERMINATED_STATEMENT,
    UNTERMINATED_COPY,
    PSQL_META_COMMAND,
    UNSUPPORTED_STATEMENT,
    NOT_ALLOWED_FOR_CONTENT,
    COPY_TARGET_NOT_IN_DUMP,

    /** A statement of a dump with structure names an object that the file does not create earlier. */
    REFERENCE_OUTSIDE_DUMP,

    /** A statement, or the comments and blank lines before it, is longer than the reader accepts. */
    STATEMENT_TOO_LARGE,
    FILE_CHANGED,

    /** A statement names an object with a database qualifier, which the restore does not accept. */
    QUALIFIED_NAME,

    /** The file holds an executable comment (`/*! ... */`), which the restore does not accept. */
    EXECUTABLE_COMMENT,

    /** The file holds a client command of the `mysql` program, which is not SQL. */
    CLIENT_COMMAND,
}

/**
 * The dump file is not acceptable.
 *
 * @property line line of the file where the problem starts, 0 when it is not known.
 * @property detail at most the first 80 characters of the statement, control characters replaced by `?`; never a data line.
 */
public class RestoreFormatException(
    public val line: Long,
    public val reason: FormatReason,
    detail: String?,
) : RestoreException(
    "Dump refused: $reason" + (if (line > 0) " at line $line" else "") + (sanitize(detail)?.let { ", near: $it" } ?: ""),
) {
    public val detail: String? = sanitize(detail)

    public companion object {
        /** Longest [detail] kept. */
        public const val MAX_DETAIL: Int = 80

        private fun sanitize(text: String?): String? =
            text?.take(MAX_DETAIL)?.map { if (Character.isISOControl(it)) '?' else it }?.joinToString("")
    }
}

/** The restore cannot start. */
public class RestoreBlockedException(public val blockers: List<RestoreBlocker>) :
    RestoreException(
        "Restore blocked: " + blockers.joinToString("; ") { it.kind.name + if (it.names.isEmpty()) "" else " (" + it.names.joinToString(", ") + ")" },
    )

/** The user cancelled the restore. It was rolled back. */
public class RestoreCancelledException : RestoreException("Restore cancelled")

/** The user chose to abort the restore when asked about orphan foreign keys. It was rolled back. */
public class RestoreAbortedException : RestoreException("Restore aborted")

/** Tables could not be locked in time. */
public class RestoreLockTimeoutException(public val tables: List<TableRef>) :
    RestoreException("Restore stopped, lock timeout on: " + tables.joinToString(", ") { name(it) })

/**
 * A statement of the dump failed. A data condition (SQLState class 22 or 23) carries no [serverMessage]: it names the
 * [condition] and the [constraint] instead, because the server message can hold a value.
 */
public class RestoreStatementException(
    public val line: Long,
    public val kind: String,
    public val objectName: String?,
    public val sqlState: String?,
    public val serverMessage: String?,
    public val condition: String? = null,
    public val constraint: String? = null,
) : RestoreException(
    "Restore stopped at line $line, $kind" + (objectName?.let { " $it" } ?: "") +
        (sqlState?.let { ", SQLState $it" } ?: "") + (condition?.let { " ($it)" } ?: "") +
        (constraint?.let { ", constraint $it" } ?: "") + (serverMessage?.let { ": $it" } ?: ""),
)

/** A data row was refused. It names where, never the value. */
public class RestoreDataException(
    public val table: TableRef,
    public val row: Long?,
    public val fileLine: Long?,
    public val column: String?,
    public val sqlState: String?,
    public val condition: String?,
    public val constraint: String?,
) : RestoreException(
    "Restore stopped, data error in ${name(table)}" + (row?.let { ", row $it" } ?: "") + (fileLine?.let { ", file line $it" } ?: "") +
        (column?.let { ", column $it" } ?: "") + (sqlState?.let { ", SQLState $it" } ?: "") +
        (condition?.let { " ($it)" } ?: "") + (constraint?.let { ", constraint $it" } ?: ""),
)

/** The backup of a replaced table and the table itself disagree on the number of rows. */
public class RestoreBackupMismatchException(
    public val table: TableRef,
    public val backupRows: Long,
    public val targetRows: Long,
) : RestoreException(
    "Restore stopped, backup of ${name(table)} has $backupRows rows but the table has $targetRows",
)

/**
 * The rename back after a failed move failed too: the [tables] may be in the scratch [databases] and not in their own.
 */
public class RestoreSwapUncertainException(public val tables: List<TableRef>, public val databases: List<String>) :
    RestoreException(
        "Restore outcome unknown: the tables " + tables.joinToString(", ") { name(it) } +
            " may be in the databases " + databases.joinToString(", "),
    )

/** The commit was sent but its outcome is not known. */
public class RestoreCommitUncertainException :
    RestoreException("Restore outcome unknown: the connection failed while committing")

private fun name(table: TableRef): String = (table.schema?.let { "$it." } ?: "") + table.name
