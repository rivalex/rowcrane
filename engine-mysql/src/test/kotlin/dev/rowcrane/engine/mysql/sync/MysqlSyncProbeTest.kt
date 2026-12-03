package dev.rowcrane.engine.mysql.sync

import dev.rowcrane.engine.mysql.MysqlServers
import java.sql.Connection
import java.sql.SQLException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Probes that pin MySQL facts the data sync relies on: lock behaviour, byte order, read-only snapshot,
 * collation equality.
 */
class MysqlSyncProbeTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images.filter { it == "mysql:5.7" || it == "mysql:8.4" }
    }

    private val strings = listOf("", "a", "a ", "aa", "B", "Z", "à", "ä", "😀", "\u00A0")

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    /** Recreates [table] in the default database of the shared test server. */
    private fun Connection.fresh(table: String, ddl: String) {
        exec("DROP TABLE IF EXISTS $table")
        exec(ddl)
    }

    private fun errorCode(block: () -> Unit): Int? =
        try {
            block()
            null
        } catch (e: SQLException) {
            e.errorCode
        }

    private fun Connection.strings(sql: String): List<String> =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    @ParameterizedTest
    @MethodSource("images")
    fun `for update in another session blocks writes but not plain reads`(image: String) {
        MysqlServers.rawConnection(image).use { a ->
            MysqlServers.rawConnection(image).use { b ->
                a.fresh("m", "CREATE TABLE m(k varchar(50) PRIMARY KEY, v int) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4")
                a.exec("INSERT INTO m VALUES ('b', 1), ('d', 2), ('f', 3)")
                b.autoCommit = false
                b.exec("SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ")
                b.createStatement().use { st -> st.executeQuery("SELECT * FROM m ORDER BY k FOR UPDATE").use { while (it.next()) Unit } }
                a.exec("SET SESSION innodb_lock_wait_timeout = 1")
                a.createStatement().use { st ->
                    st.executeQuery("SELECT count(*) FROM m").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(3, rs.getInt(1))
                    }
                }
                for (k in listOf("a", "c", "g")) {
                    assertEquals(1205, errorCode { a.exec("INSERT INTO m VALUES ('$k', 9)") }, "insert $k")
                }
                assertEquals(1205, errorCode { a.exec("UPDATE m SET v = 9 WHERE k = 'd'") }, "update d")
                b.rollback()
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `cast as binary orders text in unsigned utf8 byte order`(image: String) {
        MysqlServers.rawConnection(image).use { c ->
            c.fresh("o", "CREATE TABLE o(k varchar(50)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4")
            c.prepareStatement("INSERT INTO o VALUES (?)").use { ps ->
                for (s in strings) {
                    ps.setString(1, s)
                    ps.executeUpdate()
                }
            }
            val actual = c.strings("SELECT k FROM o ORDER BY CAST(k AS BINARY)")
            assertEquals(strings.sortedWith(::compareUtf8), actual)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `read only consistent snapshot rejects writes`(image: String) {
        MysqlServers.rawConnection(image).use { c ->
            c.fresh("m", "CREATE TABLE m(k varchar(50) PRIMARY KEY, v int) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4")
            c.autoCommit = false
            c.exec("START TRANSACTION READ ONLY, WITH CONSISTENT SNAPSHOT")
            assertEquals(1792, errorCode { c.exec("INSERT INTO m VALUES ('x', 1)") })
            c.rollback()
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `in list matches case insensitively under the default collation`(image: String) {
        MysqlServers.rawConnection(image).use { c ->
            c.fresh("m", "CREATE TABLE m(k varchar(50) PRIMARY KEY, v int) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4")
            c.exec("INSERT INTO m VALUES ('abc', 1)")
            assertEquals(listOf("abc"), c.strings("SELECT k FROM m WHERE k IN ('ABC')"))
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
