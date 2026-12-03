package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreDataException
import dev.rowcrane.engine.core.dump.RestoreException
import dev.rowcrane.engine.core.dump.RestoreLockTimeoutException
import dev.rowcrane.engine.core.dump.RestoreStatementException
import java.sql.SQLException

/**
 * Maps the failures of a MySQL restore to the exceptions of the engine. Pure: it reads exceptions and statements,
 * never a connection. A data error keeps the place of the failure (table, row, column) and never the server message
 * or the driver exception, because they carry the offending value (`Duplicate entry '<value>'`, `Incorrect ...
 * value: '<value>' for column ...`).
 */
internal object MysqlRestoreErrors {

    private val CONDITIONS = mapOf(
        1048 to "column_cannot_be_null",
        1062 to "duplicate_entry",
        1264 to "out_of_range_value",
        1265 to "data_truncated",
        1292 to "truncated_incorrect_value",
        1366 to "incorrect_value",
        1406 to "data_too_long",
        1411 to "incorrect_value_for_function",
        1452 to "foreign_key_violation",
        1525 to "incorrect_value_generic",
    )

    /** Lock wait timeout. On an `INSERT` it is a lock timeout, not a data error. */
    private const val LOCK_WAIT_TIMEOUT = 1205

    /**
     * Vendor codes that say nothing about the row of an `INSERT`: deadlock, lock wait timeout, table full, packet too
     * large, server gone away, lost connection. They are statement errors, never data errors.
     */
    private val NON_DATA_CODES = setOf(1205, 1213, 1114, 1153, 2006, 2013)

    private val ROW_TAIL = Regex(" at row (\\d+)\\z")

    /** SQLState class 08 (connection exception) and 40 (transaction rollback) are not about the data either. */
    private fun isNonData(failure: SQLException): Boolean {
        val state = failure.sqlState
        return failure.errorCode in NON_DATA_CODES || state != null && (state.startsWith("08") || state.startsWith("40"))
    }

    /** The name of the data condition of a vendor [code], or null when it is not a known data condition. */
    fun condition(code: Int): String? = CONDITIONS[code]

    /**
     * The exception for a failed `INSERT` [statement]: cancelled, or a data error with the table, the row ordinal, the
     * column when the server names one of the statement's columns, the vendor code and the SQLState. It holds none of
     * the text of [failure] and has no cause. Any other kind of statement goes to [statementFailure]. A lock wait
     * timeout (1205) is a [RestoreLockTimeoutException] with the table; the other codes that are not about the data
     * (see [NON_DATA_CODES], SQLState class 08 and 40) are a statement error with the code and no server message.
     *
     * The row is the statement's first row plus the server's `at row <n>`; without it the row is the statement's first
     * row and the condition says so.
     */
    fun dataFailure(statement: MysqlStatement, failure: SQLException, cancelled: Boolean): RestoreException {
        if (cancelled) return RestoreCancelledException()
        if (statement.kind != MysqlStatementKind.INSERT) return statementFailure(statement, failure, false)
        val table = TableRef(null, statement.table.orEmpty())
        if (failure.errorCode == LOCK_WAIT_TIMEOUT) return RestoreLockTimeoutException(listOf(table))
        if (isNonData(failure)) {
            return RestoreStatementException(
                statement.line, statement.kind.name, statement.table, failure.sqlState, null, "MySQL error ${failure.errorCode}", null,
            )
        }
        val before = statement.firstRow ?: 0L
        val message = failure.message.orEmpty()
        val named = ROW_TAIL.find(message)?.groupValues?.get(1)?.toLongOrNull()
        val row = if (named != null) before + named else before + 1
        val column = if (named == null) null else tailColumn(message, statement.columns.orEmpty())
        val code = failure.errorCode
        val label = "MySQL error $code" + (CONDITIONS[code]?.let { " $it" } ?: "") +
            (if (named == null) ", row not named by the server, the first row of the statement is assumed" else "")
        return RestoreDataException(
            table,
            row,
            statement.line,
            column,
            failure.sqlState,
            label,
            null,
        )
    }

    /**
     * The exception for a failed statement that is not an `INSERT` (or an `INSERT` that [dataFailure] hands over):
     * cancelled, or the kind, object, line and SQLState. For SQLState class 22 or 23 (a duplicate entry of a unique
     * index names its value) it carries the vendor code and the condition and nothing of the server message or of
     * [failure]; for any other class it carries the server message and [failure] as its cause.
     */
    fun statementFailure(statement: MysqlStatement, failure: SQLException, cancelled: Boolean): RestoreException {
        if (cancelled) return RestoreCancelledException()
        val state = failure.sqlState
        val code = failure.errorCode
        if (state != null && (state.startsWith("22") || state.startsWith("23")) || CONDITIONS.containsKey(code)) {
            return RestoreStatementException(
                statement.line,
                statement.kind.name,
                statement.table,
                state,
                null,
                "MySQL error $code" + (CONDITIONS[code]?.let { " $it" } ?: ""),
                null,
            )
        }
        return RestoreStatementException(
            statement.line,
            statement.kind.name,
            statement.table,
            state,
            failure.message,
            "MySQL error $code",
        ).also { it.initCause(failure) }
    }

    /**
     * The exception for a failed step that is not a statement of the file (creating or dropping a database, moving
     * tables, counting orphan rows): cancelled, or the step, its object, the SQLState and the vendor code. For SQLState
     * class 22 or 23 it carries nothing of the server message and of [failure]; for any other class it carries both.
     */
    fun stepFailure(kind: String, objectName: String?, failure: SQLException, cancelled: Boolean): RestoreException {
        if (cancelled) return RestoreCancelledException()
        val state = failure.sqlState
        val code = failure.errorCode
        if (state != null && (state.startsWith("22") || state.startsWith("23")) || CONDITIONS.containsKey(code)) {
            return RestoreStatementException(
                0, kind, objectName, state, null, "MySQL error $code" + (CONDITIONS[code]?.let { " $it" } ?: ""), null,
            )
        }
        return RestoreStatementException(0, kind, objectName, state, failure.message, "MySQL error $code").also { it.initCause(failure) }
    }

    /**
     * The column of a message that ends with `for column '<name>' at row <n>` where `<name>` is one of [columns]. The
     * match is anchored at the end, so the same text earlier in the message (inside a value) does not count. The longest
     * matching name wins.
     */
    private fun tailColumn(message: String, columns: List<String>): String? {
        val rest = message.removeSuffix(ROW_TAIL.find(message)?.value.orEmpty())
        return columns.filter { rest.endsWith(" for column '$it'") }.maxByOrNull { it.length }
    }
}
