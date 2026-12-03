package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.RowSink
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.sql.SQLException

class JdbcDbSessionTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `server version major matches the image`(image: String) {
        PostgresServers.freshDatabase(image).use { session ->
            val expected = image.substringAfter(':').substringBefore('-').toInt()
            assertEquals(expected, session.serverVersion.major)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `query binds parameters and returns the bound values`(image: String) {
        PostgresServers.freshDatabase(image).use { session ->
            val rows = mutableListOf<List<Any?>>()
            session.query("SELECT ?::int, ?::text", listOf(42, "abc"), RowSink { rows.add(it) })
            assertEquals(listOf(listOf<Any?>(42, "abc")), rows)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a failing query propagates SQLException and keeps autocommit`(image: String) {
        PostgresServers.freshDatabase(image).use { session ->
            assertThrows<SQLException> {
                session.query("SELECT * FROM table_that_does_not_exist", sink = RowSink { })
            }
            assertTrue(autoCommitOf(session))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a query over the timeout is cancelled and the session stays usable`(image: String) {
        PostgresServers.freshDatabase(image).use { base ->
            val session = JdbcDbSession(base.target, connectionOf(base), queryTimeoutSeconds = 1)
            val started = System.nanoTime()
            val failure = assertThrows<SQLException> {
                session.query("SELECT pg_sleep(10)", sink = RowSink { })
            }
            val elapsedSeconds = (System.nanoTime() - started) / 1_000_000_000.0
            assertEquals("57014", failure.sqlState)
            assertTrue(elapsedSeconds < 5, "timeout took $elapsedSeconds s")
            val rows = mutableListOf<List<Any?>>()
            session.query("SELECT 1", sink = RowSink { rows.add(it) })
            assertEquals(listOf(listOf<Any?>(1)), rows)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a negative timeout is rejected`(image: String) {
        PostgresServers.freshDatabase(image).use { base ->
            assertThrows<IllegalArgumentException> {
                JdbcDbSession(base.target, connectionOf(base), queryTimeoutSeconds = -1)
            }
        }
    }

    private fun autoCommitOf(session: JdbcDbSession): Boolean = connectionOf(session).autoCommit

    private fun connectionOf(session: JdbcDbSession): java.sql.Connection {
        val field = JdbcDbSession::class.java.getDeclaredField("connection")
        field.isAccessible = true
        return field.get(session) as java.sql.Connection
    }
}
