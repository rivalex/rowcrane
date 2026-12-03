package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.core.dump.RestoreBlocker
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreDataException
import dev.rowcrane.engine.core.dump.RestoreException
import dev.rowcrane.engine.core.dump.RestoreLockTimeoutException
import dev.rowcrane.engine.core.dump.RestoreStatementException
import org.postgresql.util.PSQLException
import java.sql.SQLException

/**
 * Maps the failures of a restore to the exceptions of the engine. Pure: it reads exceptions and statements, never a
 * connection. A data error keeps the place of the failure (table, row, column) and never the server message, its
 * detail, its `where` text or the driver exception, because they carry the offending value.
 */
internal object PostgresRestoreErrors {

    const val QUERY_CANCELED = "57014"
    const val LOCK_NOT_AVAILABLE = "55P03"
    const val DUPLICATE_DATABASE = "42P04"
    const val NEW_DATABASE = "NEW_DATABASE"

    private val CONDITIONS = mapOf(
        "22P02" to "invalid_text_representation",
        "22001" to "string_data_right_truncation",
        "22003" to "numeric_value_out_of_range",
        "22007" to "invalid_datetime_format",
        "22008" to "datetime_field_overflow",
        "22021" to "character_not_in_repertoire",
        "23502" to "not_null_violation",
        "23503" to "foreign_key_violation",
        "23505" to "unique_violation",
        "23514" to "check_violation",
        "22P04" to "bad_copy_file_format",
    )

    /** Where in a `COPY` block a data error happened: the row ordinal (1-based) and, when known, the column. */
    data class Location(val row: Long?, val column: String?)

    /** The name of the condition of [sqlState], or null when it is not one of the data conditions. */
    fun condition(sqlState: String?): String? = sqlState?.let { CONDITIONS[it] }

    /** The object a statement is about, as `schema.name` (or the bare name of a schema or an extension). */
    fun objectName(statement: DumpStatement): String? = when (statement.kind) {
        StatementKind.CREATE_SCHEMA -> statement.schema
        StatementKind.CREATE_EXTENSION -> statement.extension?.name
        StatementKind.SET_SEQUENCE_VALUE -> (statement.sequence ?: statement.ownerTable)?.let(::name)
        StatementKind.COMMENT ->
            if (statement.commentOn == CommentTarget.SCHEMA) statement.targetSchema else statement.table?.let(::name)
        else -> statement.table?.let(::name)
    }

    /**
     * Reads the `where` text of a `COPY` error (`COPY <table>, line <n>`, then `, column <name>` when the server names
     * one, then `: "<value>"`). The row is the number after `line`. The column is the longest of [columns] that follows
     * `, column ` and is followed by the end of the text or `: `; everything else, the value included, is dropped.
     * Without [columns] (a `COPY` without a column list) the column is not known.
     */
    fun location(where: String?, table: String, columns: List<String>?): Location {
        val first = where?.lineSequence()?.firstOrNull() ?: return Location(null, null)
        val prefix = "COPY $table, line "
        if (!first.startsWith(prefix)) return Location(null, null)
        var at = prefix.length
        val digits = StringBuilder()
        while (at < first.length && first[at] in '0'..'9') digits.append(first[at++])
        val row = digits.toString().toLongOrNull() ?: return Location(null, null)
        val rest = first.substring(at)
        val marker = ", column "
        if (columns == null || !rest.startsWith(marker)) return Location(row, null)
        val named = rest.substring(marker.length)
        val column = columns
            .filter { named == it || named.startsWith("$it: ") }
            .maxByOrNull { it.length }
        return Location(row, column)
    }

    /**
     * The exception for a failed `COPY` of [table]: cancelled, lock timeout, or a data error. [blockLine] is the line of
     * the `COPY` statement in the file; the rows follow it.
     */
    fun copyFailure(table: TableRef, columns: List<String>?, blockLine: Long, failure: SQLException, cancelled: Boolean): RestoreException {
        interrupted(failure.sqlState, cancelled, listOf(table))?.let { return it }
        val server = (failure as? PSQLException)?.serverErrorMessage
        return dataException(table, columns, blockLine, failure.sqlState, server?.where, server?.constraint)
    }

    /** A data error built from the parts of a server error. Holds none of the text of the error. */
    fun dataException(
        table: TableRef,
        columns: List<String>?,
        blockLine: Long,
        sqlState: String?,
        where: String?,
        constraint: String?,
    ): RestoreDataException {
        val location = location(where, table.name, columns)
        return RestoreDataException(
            table,
            location.row,
            location.row?.let { blockLine + it },
            location.column,
            sqlState,
            condition(sqlState),
            constraint,
        )
    }

    /**
     * The exception for a failed statement: cancelled, lock timeout, or a statement error. For SQLState class 22 or 23
     * it carries the SQLState, the condition name and the constraint name and nothing of the server message or of
     * [failure]; for any other class it carries the structure-only server message and [failure] as its cause.
     */
    fun statementFailure(statement: DumpStatement, failure: SQLException, cancelled: Boolean): RestoreException {
        interrupted(failure.sqlState, cancelled, listOfNotNull(statement.table))?.let { return it }
        return statementException(statement.line, statement.kind.name, objectName(statement), failure)
    }

    /**
     * The exception for a failed step of the orphan foreign key handling (counting, deleting, validating, dropping),
     * which belongs to the foreign key statement at [line]. The same rules as [statementFailure] apply.
     */
    fun orphanFailure(line: Long, kind: String, objectName: String?, tables: List<TableRef>, failure: SQLException, cancelled: Boolean): RestoreException {
        interrupted(failure.sqlState, cancelled, tables)?.let { return it }
        return statementException(line, kind, objectName, failure)
    }

    /**
     * The exception for a failed step of replace mode that is not a statement of the dump (locking, counting, saving
     * and dropping foreign keys, dropping or truncating tables, adding a saved key again). It has no line in the file,
     * so the line is 0. The same rules as [statementFailure] apply.
     */
    fun stepFailure(kind: String, objectName: String?, tables: List<TableRef>, failure: SQLException, cancelled: Boolean): RestoreException =
        orphanFailure(0, kind, objectName, tables, failure, cancelled)

    /** The failure of `CREATE DATABASE [name]`: a database that already exists (42P04) is a blocker, anything else is [failure]. */
    fun createDatabaseFailure(name: String, failure: SQLException): Exception =
        if (failure.sqlState == DUPLICATE_DATABASE) RestoreBlockedException(listOf(RestoreBlocker(BlockerKind.DATABASE_EXISTS, listOf(name)))) else failure

    /**
     * The exception for a restore into a new database that failed with [failure], which is not a [RestoreException],
     * when the database [name] could not be removed. The same rules as [statementFailure] apply to the SQLState and the
     * cause; the line is 0. A [failure] that is not an [SQLException] is the cause as it is, unless an
     * [SQLException] of class 22 or 23 is anywhere in its cause chain: then nothing of it is kept.
     */
    fun newDatabaseFailure(name: String, failure: Throwable): RestoreStatementException {
        dataCondition(failure)?.let { return statementException(0, NEW_DATABASE, name, it) }
        if (failure is SQLException) return statementException(0, NEW_DATABASE, name, failure)
        return RestoreStatementException(0, NEW_DATABASE, name, null, null).also { it.initCause(failure) }
    }

    /** The first `SQLException` of SQLState class 22 or 23 in the cause chain of [failure] (itself included), or null. */
    private fun dataCondition(failure: Throwable): SQLException? {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            if (current is SQLException) {
                val state = current.sqlState
                if (state != null && (state.startsWith("22") || state.startsWith("23"))) return current
            }
            current = current.cause
        }
        return null
    }

    private fun statementException(line: Long, kind: String, objectName: String?, failure: SQLException): RestoreStatementException {
        val state = failure.sqlState
        val server = (failure as? PSQLException)?.serverErrorMessage
        if (state != null && (state.startsWith("22") || state.startsWith("23"))) {
            return RestoreStatementException(line, kind, objectName, state, null, condition(state), server?.constraint)
        }
        return RestoreStatementException(line, kind, objectName, state, server?.message).also { it.initCause(failure) }
    }

    /** Cancelled when the server cancelled the statement and the user asked for it; lock timeout for `55P03`. */
    private fun interrupted(sqlState: String?, cancelled: Boolean, tables: List<TableRef>): RestoreException? = when {
        sqlState == QUERY_CANCELED && cancelled -> RestoreCancelledException()
        sqlState == LOCK_NOT_AVAILABLE -> RestoreLockTimeoutException(tables)
        else -> null
    }

    private fun name(table: TableRef): String = (table.schema?.let { "$it." } ?: "") + table.name
}
