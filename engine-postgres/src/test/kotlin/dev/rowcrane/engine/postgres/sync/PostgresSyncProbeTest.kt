package dev.rowcrane.engine.postgres.sync

import dev.rowcrane.engine.postgres.PostgresServers
import java.sql.Connection
import java.sql.SQLException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Probes that pin PostgreSQL facts the data sync relies on: lock behaviour, byte order, read-only snapshot.
 */
class PostgresSyncProbeTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images.filter { it == "postgres:14-alpine" || it == "postgres:18-alpine" }
    }

    private val strings = listOf("", "a", "a ", "aa", "B", "Z", "à", "ä", "😀", "\u00A0")

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    /** Recreates [table] in the default database of the shared test server. */
    private fun Connection.fresh(table: String, ddl: String) {
        exec("DROP TABLE IF EXISTS $table")
        exec(ddl)
    }

    private fun sqlState(block: () -> Unit): String? =
        try {
            block()
            null
        } catch (e: SQLException) {
            e.sqlState
        }

    @ParameterizedTest
    @MethodSource("images")
    fun `share row exclusive lock lets readers pass and blocks writers`(image: String) {
        PostgresServers.rawConnection(image).use { a ->
            PostgresServers.rawConnection(image).use { b ->
                a.fresh("p", "CREATE TABLE p(k text PRIMARY KEY, v int)")
                a.exec("INSERT INTO p VALUES ('x', 1)")
                b.autoCommit = false
                b.exec("LOCK TABLE p IN SHARE ROW EXCLUSIVE MODE")
                a.exec("SET lock_timeout = '500ms'")
                a.createStatement().use { st ->
                    st.executeQuery("SELECT count(*) FROM p").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(1, rs.getInt(1))
                    }
                }
                assertEquals("55P03", sqlState { a.exec("INSERT INTO p VALUES ('y', 2)") })
                assertEquals("55P03", sqlState { a.exec("UPDATE p SET v = 3 WHERE k = 'x'") })
                b.rollback()
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `lock table times out behind an uncommitted insert`(image: String) {
        PostgresServers.rawConnection(image).use { a ->
            PostgresServers.rawConnection(image).use { b ->
                a.fresh("p", "CREATE TABLE p(k text PRIMARY KEY, v int)")
                a.autoCommit = false
                a.exec("INSERT INTO p VALUES ('x', 1)")
                b.autoCommit = false
                b.exec("SET LOCAL lock_timeout = '500ms'")
                assertEquals("55P03", sqlState { b.exec("LOCK TABLE p IN SHARE ROW EXCLUSIVE MODE") })
                b.rollback()
                a.rollback()
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `collate C orders text in unsigned utf8 byte order`(image: String) {
        PostgresServers.rawConnection(image).use { c ->
            c.fresh("o", "CREATE TABLE o(k text)")
            c.prepareStatement("INSERT INTO o VALUES (?)").use { ps ->
                for (s in strings) {
                    ps.setString(1, s)
                    ps.executeUpdate()
                }
            }
            val actual = c.createStatement().use { st ->
                st.executeQuery("SELECT k FROM o ORDER BY k COLLATE \"C\"").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
            assertEquals(strings.sortedWith(::compareUtf8), actual)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `repeatable read only transaction rejects writes`(image: String) {
        PostgresServers.rawConnection(image).use { c ->
            c.fresh("p", "CREATE TABLE p(k text PRIMARY KEY, v int)")
            c.autoCommit = false
            c.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            c.isReadOnly = true
            c.createStatement().use { st ->
                st.executeQuery("SHOW transaction_isolation").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("repeatable read", rs.getString(1))
                }
            }
            assertEquals("25006", sqlState { c.exec("INSERT INTO p VALUES ('x', 1)") })
            c.rollback()
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `jsonb normalises key order`(image: String) {
        PostgresServers.rawConnection(image).use { c ->
            val text = c.createStatement().use { st ->
                st.executeQuery(
                    "SELECT '{\"b\":1, \"a\":[1,2]}'::json::jsonb::text, '{\"a\":[1,2],\"b\":1}'::json::jsonb::text",
                ).use { rs ->
                    assertTrue(rs.next())
                    rs.getString(1) to rs.getString(2)
                }
            }
            assertEquals(text.second, text.first)
        }
    }

    private fun compareUtf8(x: String, y: String): Int {
        val a = x.toByteArray(Charsets.UTF_8)
        val b = y.toByteArray(Charsets.UTF_8)
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }
}
