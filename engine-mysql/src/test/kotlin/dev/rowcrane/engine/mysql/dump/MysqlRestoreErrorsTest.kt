package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreDataException
import dev.rowcrane.engine.core.dump.RestoreException
import dev.rowcrane.engine.core.dump.RestoreLockTimeoutException
import dev.rowcrane.engine.core.dump.RestoreStatementException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException

class MysqlRestoreErrorsTest {

    private val secret = "s3cr3t-VALUE"

    private val insert = MysqlStatement(
        MysqlStatementKind.INSERT, 40, "t", "INSERT INTO `t` (`a`, `b`) VALUES (1, 2)", listOf("a", "b"), 1000, 50,
    )

    private fun chainTexts(failure: Throwable): List<String> {
        val texts = mutableListOf<String>()
        var current: Throwable? = failure
        while (current != null) {
            texts += current.message.orEmpty()
            texts += current.toString()
            texts += current.stackTraceToString().lineSequence().first()
            current = if (current.cause === current) null else current.cause
        }
        return texts
    }

    private fun assertNoValue(exception: RestoreException) {
        for (text in chainTexts(exception)) assertFalse(text.contains(secret), "leaked in: $text")
        assertFalse(exception.suppressed.any { chainTexts(it).any { text -> text.contains(secret) } })
    }

    private fun data(message: String, code: Int, state: String): RestoreDataException {
        val exception = MysqlRestoreErrors.dataFailure(insert, SQLException(message, state, code), false)
        assertNoValue(exception)
        return assertInstanceOf(RestoreDataException::class.java, exception)
    }

    @Test
    fun `1062 keeps the table the first row and the code but not the value`() {
        val error = data("Duplicate entry '$secret' for key 't.PRIMARY'", 1062, "23000")
        assertEquals(TableRef(null, "t"), error.table)
        assertEquals(1001L, error.row)
        assertEquals(40L, error.fileLine)
        assertNull(error.column)
        assertEquals("23000", error.sqlState)
        assertTrue(error.condition!!.contains("1062"))
        assertTrue(error.condition!!.contains("first row of the statement"))
        assertNull(error.cause)
    }

    @Test
    fun `1366 names the row and the column of the tail`() {
        val error = data("Incorrect string value: '$secret' for column 'b' at row 7", 1366, "HY000")
        assertEquals(1007L, error.row)
        assertEquals("b", error.column)
        assertTrue(error.condition!!.contains("1366"))
        assertFalse(error.condition!!.contains("assumed"))
        assertNull(error.cause)
    }

    @Test
    fun `1292 names the row and the column of the tail`() {
        val error = data("Incorrect datetime value: '$secret' for column 'a' at row 2", 1292, "22007")
        assertEquals(1002L, error.row)
        assertEquals("a", error.column)
        assertEquals("22007", error.sqlState)
    }

    @Test
    fun `1406 names the row and the column of the tail`() {
        val error = data("Data too long for column 'b' at row 1", 1406, "22001")
        assertEquals(1001L, error.row)
        assertEquals("b", error.column)
    }

    @Test
    fun `a column outside the statement is not named`() {
        val error = data("Incorrect string value: '$secret' for column 'other' at row 4", 1366, "HY000")
        assertEquals(1004L, error.row)
        assertNull(error.column)
    }

    @Test
    fun `a value that holds the tail text does not decide the column or the row`() {
        val error = data("Incorrect string value: 'x for column 'a' at row 9 $secret' for column 'b' at row 3", 1366, "HY000")
        assertEquals(1003L, error.row)
        assertEquals("b", error.column)
    }

    @Test
    fun `a message that ends in a value with the tail text names no column`() {
        val error = data("Duplicate entry '$secret for column 'a' at row 9' for key 't.PRIMARY'", 1062, "23000")
        assertEquals(1001L, error.row)
        assertNull(error.column)
    }

    @Test
    fun `1452 on an insert is a data error without the value`() {
        val error = data(
            "Cannot add or update a child row: a foreign key constraint fails (`d`.`t`, CONSTRAINT `fk` FOREIGN KEY (`a`) REFERENCES `p` (`id`)) $secret",
            1452,
            "23000",
        )
        assertEquals(1001L, error.row)
        assertTrue(error.condition!!.contains("foreign_key_violation"))
    }

    @Test
    fun `1213 on an insert is a statement failure that keeps no message and no cause`() {
        val exception = MysqlRestoreErrors.dataFailure(
            insert, SQLException("Deadlock found when trying to get lock; try restarting transaction $secret", "40001", 1213), false,
        )
        assertNoValue(exception)
        assertInstanceOf(RestoreStatementException::class.java, exception)
    }

    private fun insertStatementError(code: Int, state: String?): RestoreStatementException {
        val exception = MysqlRestoreErrors.dataFailure(insert, SQLException("server text $secret", state, code), false)
        assertNoValue(exception)
        val error = assertInstanceOf(RestoreStatementException::class.java, exception)
        assertEquals(40L, error.line)
        assertEquals("INSERT", error.kind)
        assertEquals("t", error.objectName)
        assertEquals(state, error.sqlState)
        assertEquals("MySQL error $code", error.condition)
        assertNull(error.serverMessage)
        assertNull(error.cause)
        return error
    }

    @Test
    fun `1213 1114 1153 2006 and 2013 on an insert are statement errors without the server message`() {
        insertStatementError(1213, "40001")
        insertStatementError(1114, "HY000")
        insertStatementError(1153, "08S01")
        insertStatementError(2006, "HY000")
        insertStatementError(2013, "HY000")
    }

    @Test
    fun `1213 and 1153 on an insert are statement errors even with a SQLState outside class 08 and 40`() {
        insertStatementError(1213, "HY000")
        insertStatementError(1213, null)
        insertStatementError(1153, "HY000")
        insertStatementError(1153, null)
    }

    @Test
    fun `1205 on an insert is a lock timeout with the table`() {
        val exception = MysqlRestoreErrors.dataFailure(
            insert, SQLException("Lock wait timeout exceeded; try restarting transaction $secret", "HY000", 1205), false,
        )
        assertNoValue(exception)
        val error = assertInstanceOf(RestoreLockTimeoutException::class.java, exception)
        assertEquals(listOf(TableRef(null, "t")), error.tables)
    }

    @Test
    fun `a SQLState of class 08 or 40 on an insert is a statement error whatever the code`() {
        insertStatementError(9999, "08006")
        insertStatementError(9999, "40001")
    }

    @Test
    fun `1411 and 1525 on an insert are data errors without the value`() {
        val function = data("Incorrect datetime value: '$secret' for function str_to_date", 1411, "HY000")
        assertTrue(function.condition!!.contains("incorrect_value_for_function"))
        assertNull(function.cause)
        val generic = data("Incorrect DATETIME value: '$secret'", 1525, "HY000")
        assertTrue(generic.condition!!.contains("incorrect_value_generic"))
        assertNull(generic.cause)
    }

    @Test
    fun `1411 and 1525 on another statement name no value`() {
        val create = MysqlStatement(MysqlStatementKind.CREATE_TABLE, 12, "t", "CREATE TABLE `t` (`a` int)", null, null, null)
        for (code in listOf(1411, 1525)) {
            val exception = MysqlRestoreErrors.statementFailure(create, SQLException("Incorrect value: '$secret'", "HY000", code), false)
            assertNoValue(exception)
            val error = assertInstanceOf(RestoreStatementException::class.java, exception)
            assertNull(error.serverMessage)
            assertNull(error.cause)
        }
    }

    @Test
    fun `a message that ends in the tail and a line break names the row of the tail only at the very end`() {
        val error = data("Incorrect string value: '$secret' for column 'b' at row 5\n", 1366, "HY000")
        assertEquals(1001L, error.row)
        assertNull(error.column)
        assertTrue(error.condition!!.contains("first row of the statement"))
    }

    @Test
    fun `stepFailure on a data condition names no value`() {
        val exception = MysqlRestoreErrors.stepFailure(
            "CHECK_ORPHANS", "t", SQLException("Duplicate entry '$secret' for key 't.a'", "23000", 1062), false,
        )
        assertNoValue(exception)
        val error = assertInstanceOf(RestoreStatementException::class.java, exception)
        assertEquals(0L, error.line)
        assertEquals("CHECK_ORPHANS", error.kind)
        assertEquals("t", error.objectName)
        assertEquals("23000", error.sqlState)
        assertEquals("MySQL error 1062 duplicate_entry", error.condition)
        assertNull(error.serverMessage)
        assertNull(error.cause)
    }

    @Test
    fun `stepFailure on a data code with another SQLState names no value`() {
        val exception = MysqlRestoreErrors.stepFailure(
            "CHECK_ORPHANS", null, SQLException("Incorrect string value: '$secret'", "HY000", 1366), false,
        )
        assertNoValue(exception)
        val error = assertInstanceOf(RestoreStatementException::class.java, exception)
        assertNull(error.serverMessage)
        assertNull(error.cause)
    }

    @Test
    fun `stepFailure on a structure error keeps the message and the cause`() {
        val cause = SQLException("Can't create database 'd'; database exists", "HY000", 1007)
        val error = assertInstanceOf(
            RestoreStatementException::class.java,
            MysqlRestoreErrors.stepFailure("CREATE_DATABASE", "d", cause, false),
        )
        assertEquals("CREATE_DATABASE", error.kind)
        assertEquals("d", error.objectName)
        assertEquals("Can't create database 'd'; database exists", error.serverMessage)
        assertEquals("MySQL error 1007", error.condition)
        assertEquals(cause, error.cause)
    }

    @Test
    fun `stepFailure cancelled gives a cancelled exception`() {
        assertInstanceOf(
            RestoreCancelledException::class.java,
            MysqlRestoreErrors.stepFailure("MOVE_TABLES", "t", SQLException("interrupted", "70100", 1317), true),
        )
    }

    @Test
    fun `cancelled gives a cancelled exception`() {
        assertInstanceOf(RestoreCancelledException::class.java, MysqlRestoreErrors.dataFailure(insert, SQLException("Query execution was interrupted", "70100", 1317), true))
        val alter = MysqlStatement(MysqlStatementKind.ADD_INDEXES, 90, "t", "ALTER TABLE `t` ADD KEY (`a`)", null, null, null)
        assertInstanceOf(RestoreCancelledException::class.java, MysqlRestoreErrors.statementFailure(alter, SQLException("interrupted", "70100", 1317), true))
    }

    @Test
    fun `a failed unique index names no value`() {
        val alter = MysqlStatement(MysqlStatementKind.ADD_INDEXES, 90, "t", "ALTER TABLE `t` ADD UNIQUE KEY (`a`)", null, null, null)
        val exception = MysqlRestoreErrors.statementFailure(alter, SQLException("Duplicate entry '$secret' for key 't.a'", "23000", 1062), false)
        assertNoValue(exception)
        val error = assertInstanceOf(RestoreStatementException::class.java, exception)
        assertEquals(90L, error.line)
        assertEquals("ADD_INDEXES", error.kind)
        assertEquals("t", error.objectName)
        assertEquals("23000", error.sqlState)
        assertNull(error.serverMessage)
        assertNull(error.cause)
    }

    @Test
    fun `a data code outside class 22 and 23 on another statement names no value`() {
        val alter = MysqlStatement(MysqlStatementKind.ADD_INDEXES, 90, "t", "ALTER TABLE `t` ADD KEY (`a`)", null, null, null)
        val exception = MysqlRestoreErrors.statementFailure(
            alter, SQLException("Incorrect string value: '$secret' for column 'a' at row 1", "HY000", 1366), false,
        )
        assertNoValue(exception)
        val error = assertInstanceOf(RestoreStatementException::class.java, exception)
        assertNull(error.serverMessage)
        assertNull(error.cause)
    }

    @Test
    fun `a structure failure keeps the server message and the cause`() {
        val create = MysqlStatement(MysqlStatementKind.CREATE_TABLE, 12, "t", "CREATE TABLE `t` (`a` int)", null, null, null)
        val cause = SQLException("Table 't' already exists", "42S01", 1050)
        val error = assertInstanceOf(RestoreStatementException::class.java, MysqlRestoreErrors.statementFailure(create, cause, false))
        assertEquals("Table 't' already exists", error.serverMessage)
        assertEquals("42S01", error.sqlState)
        assertTrue(error.condition!!.contains("1050"))
        assertEquals(12L, error.line)
        assertEquals(cause, error.cause)
    }

    @Test
    fun `an insert handed to the data mapper with another kind is a statement failure`() {
        val create = MysqlStatement(MysqlStatementKind.CREATE_TABLE, 12, "t", "CREATE TABLE `t` (`a` int)", null, null, null)
        assertInstanceOf(RestoreStatementException::class.java, MysqlRestoreErrors.dataFailure(create, SQLException("x", "42S01", 1050), false))
    }
}
