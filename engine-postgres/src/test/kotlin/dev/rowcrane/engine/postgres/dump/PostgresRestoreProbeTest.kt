package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.postgres.PostgresServers
import java.io.IOException
import java.io.InputStream
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.postgresql.PGConnection
import org.postgresql.copy.CopyManager
import org.postgresql.core.BaseConnection
import org.postgresql.util.PSQLException

/**
 * Probes that pin PostgreSQL and driver facts the restore relies on: what `copyIn` throws when the input stream
 * fails, cancelling a long `CREATE INDEX`, a foreign key added `NOT VALID` over orphan rows, the location text of a
 * `COPY` data error, `CREATE DATABASE` with auto-commit, and transaction-local settings with a lock timeout.
 * Each probe uses a fresh database and drops it.
 */
class PostgresRestoreProbeTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images.filter { it == "postgres:14-alpine" || it == "postgres:18-alpine" }

        private const val DEADLINE_MILLIS = 120_000L
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.scalar(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    private fun Connection.copyManager() = CopyManager(unwrap(BaseConnection::class.java))

    private fun <T> withDatabase(image: String, block: (database: String) -> T): T {
        val database = PostgresServers.emptyDatabase(image)
        try {
            return block(database)
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    /** Serves [rows] lines, then throws an [IOException]. */
    private class FailingStream(private val rows: Int) : InputStream() {
        private var current: ByteArray = ByteArray(0)
        private var position = 0
        private var served = 0

        override fun read(): Int {
            if (position >= current.size) {
                if (served >= rows) throw IOException("probe: input stream failed after $rows rows")
                served++
                current = "$served\n".toByteArray()
                position = 0
            }
            return current[position++].toInt() and 0xff
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `copyIn with an input stream that throws IOException makes copyIn throw IOException and the connection survives a rollback`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                c.exec("CREATE TABLE t (a int)")
                c.autoCommit = false
                val e = assertThrows(IOException::class.java) {
                    c.copyManager().copyIn("COPY t FROM STDIN", FailingStream(100))
                }
                c.rollback()
                assertEquals("1", c.scalar("SELECT 1"))
                assertEquals("0", c.scalar("SELECT count(*) FROM t"))
                println("PROBE ${image} copyIn type=${e.javaClass.name} message=${e.message}")
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `cancelQuery ends a running CREATE INDEX with 57014 and the rollback leaves no index`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                c.exec("CREATE TABLE big AS SELECT g AS id FROM generate_series(1, 2000000) g")
                // An expression index over 2,000,000 rows: far from instant, and the cancel arrives while it runs.
                val createIndex = "CREATE INDEX big_ix ON big (md5(id::text))"
                c.autoCommit = false
                val pid = c.scalar("SELECT pg_backend_pid()")!!.toInt()
                val failure = AtomicReference<Throwable>()
                val watcher = Thread {
                    try {
                        PostgresServers.connect(image, database).use { observer ->
                            val deadline = System.nanoTime() + DEADLINE_MILLIS * 1_000_000
                            while (true) {
                                val active = observer.scalar(
                                    "SELECT count(*) FROM pg_stat_activity WHERE pid = $pid AND state = 'active' " +
                                        "AND query LIKE 'CREATE INDEX big_ix%'",
                                )
                                if (active == "1") break
                                check(System.nanoTime() < deadline) { "CREATE INDEX never showed as active" }
                                Thread.onSpinWait()
                            }
                            c.unwrap(PGConnection::class.java).cancelQuery()
                        }
                    } catch (t: Throwable) {
                        failure.set(t)
                        // Unblock the main thread: a cancel with nothing running is harmless, a running index is stopped.
                        runCatching { c.unwrap(PGConnection::class.java).cancelQuery() }
                    }
                }
                watcher.isDaemon = true
                watcher.start()
                val e = try {
                    c.exec(createIndex)
                    null
                } catch (e: SQLException) {
                    e
                }
                watcher.join(DEADLINE_MILLIS)
                assertNotNull(e, "CREATE INDEX finished before the cancel: " + failure.get())
                assertEquals("57014", e!!.sqlState, e.message)
                c.rollback()
                assertEquals("0", c.scalar("SELECT count(*) FROM pg_class WHERE relname = 'big_ix'"))
                assertEquals("1", c.scalar("SELECT 1"))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `foreign key over orphan rows is added NOT VALID and fails with 23503 in a savepoint without it`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                c.exec("CREATE TABLE p (id int PRIMARY KEY)")
                c.exec("CREATE TABLE c (p int)")
                c.exec("INSERT INTO p VALUES (1)")
                c.exec("INSERT INTO c VALUES (1), (2)")
                c.autoCommit = false
                val fk = "ALTER TABLE c ADD CONSTRAINT f FOREIGN KEY (p) REFERENCES p (id) ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED"
                c.exec("$fk NOT VALID")
                assertEquals("false", c.scalar("SELECT convalidated::text FROM pg_constraint WHERE conname = 'f'"))
                c.exec("ALTER TABLE c DROP CONSTRAINT f")
                c.exec("SAVEPOINT s")
                val e = assertThrows(SQLException::class.java) { c.exec(fk) }
                assertEquals("23503", e.sqlState, e.message)
                c.exec("ROLLBACK TO SAVEPOINT s")
                assertEquals("1", c.scalar("SELECT 1"))
                c.rollback()
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `copyIn data errors carry the COPY location in where, and a duplicate key carries 23505 and its constraint`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                c.exec("CREATE TABLE t (a int, b int, CONSTRAINT t_pk PRIMARY KEY (a))")
                val bad = assertThrows(PSQLException::class.java) {
                    c.copyManager().copyIn("COPY t (a, b) FROM STDIN", "1\t1\n2\t2\n3\tabc\n".byteInputStream())
                }
                val badWhere = bad.serverErrorMessage!!.where!!
                assertTrue(badWhere.startsWith("COPY t, line 3, column b"), badWhere)
                val dup = assertThrows(PSQLException::class.java) {
                    c.copyManager().copyIn("COPY t (a, b) FROM STDIN", "1\t1\n1\t2\n".byteInputStream())
                }
                assertEquals("23505", dup.sqlState, dup.message)
                assertEquals("t_pk", dup.serverErrorMessage!!.constraint)
                val dupWhere = dup.serverErrorMessage!!.where!!
                assertTrue(dupWhere.startsWith("COPY t, line 2"), dupWhere)
                println("PROBE ${image} where(bad)=$badWhere where(dup)=$dupWhere")
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a new database from template0 with UTF8 is created with auto-commit and removed again`(image: String) {
        val name = "t_" + UUID.randomUUID().toString().replace("-", "")
        PostgresServers.rawConnection(image).use { c ->
            assertTrue(c.autoCommit)
            try {
                c.exec("CREATE DATABASE $name TEMPLATE template0 ENCODING 'UTF8'")
                assertEquals("1", c.scalar("SELECT count(*) FROM pg_database WHERE datname = '$name'"))
                assertEquals("UTF8", c.scalar("SELECT pg_encoding_to_char(encoding) FROM pg_database WHERE datname = '$name'"))
                c.exec("DROP DATABASE $name")
                assertEquals("0", c.scalar("SELECT count(*) FROM pg_database WHERE datname = '$name'"))
            } finally {
                c.exec("DROP DATABASE IF EXISTS $name WITH (FORCE)")
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `lock_timeout set locally gives 55P03 on a held table and search_path set locally is back after commit`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { holder ->
                holder.exec("CREATE TABLE t (a int)")
                holder.autoCommit = false
                holder.exec("LOCK TABLE t IN ACCESS EXCLUSIVE MODE")
                try {
                    PostgresServers.connect(image, database).use { c ->
                        c.autoCommit = false
                        val original = c.scalar("SELECT current_setting('search_path')")
                        c.exec("SELECT set_config('lock_timeout', '1s', true)")
                        // The client-side bound cannot produce 55P03: without the local lock_timeout this goes red (57014), not hung.
                        val e = assertThrows(SQLException::class.java) {
                            c.createStatement().use { st ->
                                st.queryTimeout = 30
                                st.execute("LOCK TABLE t IN ACCESS EXCLUSIVE MODE")
                            }
                        }
                        assertEquals("55P03", e.sqlState, e.message)
                        c.rollback()
                        c.exec("SELECT set_config('search_path', '', true)")
                        assertEquals("", c.scalar("SELECT current_setting('search_path')"))
                        c.commit()
                        assertEquals(original, c.scalar("SELECT current_setting('search_path')"))
                        assertFalse(original.isNullOrEmpty())
                    }
                } finally {
                    holder.rollback()
                }
            }
        }
    }
}
