package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreLockTimeoutException
import dev.rowcrane.engine.core.dump.RestoreStatementException
import java.sql.SQLException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The exceptions of a failed orphan foreign key step: where it happened, never a value. */
class PostgresRestoreOrphanErrorsTest {

    private val tables = listOf(TableRef("app", "child"))

    private fun failure(state: String?) = SQLException("Key (note)=(SECRET-VALUE-42) is not present in table \"parent\".", state)

    @Test
    fun `a failed step names the line, the step and the table, and keeps the driver error when it is safe`() {
        val cause = failure("42501")
        val exception = PostgresRestoreErrors.orphanFailure(12, "DROP_FOREIGN_KEY", "app.child", tables, cause, false)
        assertTrue(exception is RestoreStatementException)
        exception as RestoreStatementException
        assertEquals(12L, exception.line)
        assertEquals("DROP_FOREIGN_KEY", exception.kind)
        assertEquals("app.child", exception.objectName)
        assertEquals("42501", exception.sqlState)
        assertSame(cause, exception.cause)
    }

    @Test
    fun `the driver error of a data condition is not attached, since it names a value`() {
        for (state in listOf("23503", "23505", "22P02")) {
            val exception = PostgresRestoreErrors.orphanFailure(12, "VALIDATE_FOREIGN_KEY", "app.child", tables, failure(state), false)
            assertTrue(exception is RestoreStatementException)
            assertNull(exception.cause, state)
            assertFalse(exception.toString().contains("SECRET-VALUE-42"), state)
        }
    }

    @Test
    fun `a cancel and a lock timeout keep their own exceptions`() {
        assertTrue(PostgresRestoreErrors.orphanFailure(12, "DELETE_ORPHAN_ROWS", "app.child", tables, failure("57014"), true) is RestoreCancelledException)
        assertTrue(PostgresRestoreErrors.orphanFailure(12, "DELETE_ORPHAN_ROWS", "app.child", tables, failure("55P03"), false) is RestoreLockTimeoutException)
        // A server cancel the user did not ask for is a plain statement error.
        assertTrue(PostgresRestoreErrors.orphanFailure(12, "DELETE_ORPHAN_ROWS", "app.child", tables, failure("57014"), false) is RestoreStatementException)
    }

    @Test
    fun `a new database failure hides a data condition and keeps another one`() {
        val hidden = PostgresRestoreErrors.newDatabaseFailure("db", failure("23505"))
        assertNull(hidden.cause)
        assertNull(hidden.message?.takeIf { it.contains("SECRET-VALUE-42") })
        assertFalse(hidden.toString().contains("SECRET-VALUE-42"))
        val kept = failure("42501")
        assertSame(kept, PostgresRestoreErrors.newDatabaseFailure("db", kept).cause)
    }

    @Test
    fun `a data condition under another exception is not kept`() {
        val wrapped = RuntimeException("outer", IllegalStateException("middle", failure("23503")))
        val exception = PostgresRestoreErrors.newDatabaseFailure("db", wrapped)
        assertNull(exception.cause)
        assertEquals("NEW_DATABASE", exception.kind)
        assertFalse(exception.toString().contains("SECRET-VALUE-42"))
        val plain = RuntimeException("outer", failure("42501"))
        assertSame(plain, PostgresRestoreErrors.newDatabaseFailure("db", plain).cause)
    }
}
