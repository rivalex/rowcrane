package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpCancelledException
import dev.rowcrane.engine.core.dump.DumpUnsupportedException
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.ALL
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.NoProgress
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.atLeast
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.database
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.drop
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.dump
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.note
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.scalar
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Existing output, cancel, failure, warnings and the state of the caller's connection. */
class MysqlDumpLifecycleTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        private val SMALL = listOf(
            "CREATE TABLE a1 (id INT NOT NULL PRIMARY KEY, v VARCHAR(10))",
            "INSERT INTO a1 VALUES (1, 'a'), (2, 'b')",
            "CREATE TABLE myi (id INT NOT NULL PRIMARY KEY) ENGINE=MyISAM",
            "INSERT INTO myi VALUES (1)",
        )

        private val LOTS = listOf(
            "CREATE TABLE a_first (id INT NOT NULL PRIMARY KEY)",
            "INSERT INTO a_first VALUES (1), (2)",
            "CREATE TABLE digits (n INT NOT NULL PRIMARY KEY)",
            "INSERT INTO digits VALUES (0), (1), (2), (3), (4), (5), (6), (7), (8), (9)",
            "CREATE TABLE lots (id INT NOT NULL PRIMARY KEY, pad VARCHAR(100) NOT NULL)",
            "INSERT INTO lots SELECT a.n + 10 * b.n + 100 * c.n + 1000 * d.n + 10000 * e.n + 100000 * f.n, REPEAT('p', 100) " +
                "FROM digits a, digits b, digits c, digits d, digits e, digits f WHERE f.n < 2",
            "DROP TABLE digits",
        )

        private fun tokenOf(state: () -> Boolean) = object : CancelToken {
            override val cancelled: Boolean get() = state()
        }

        /** The settings of [c] that the dump must give back, as the connection and the server see them. */
        private fun state(image: String, c: Connection): Map<String, Any?> {
            if (!c.autoCommit) c.commit()
            val names = mutableListOf(
                "time_zone", "character_set_client", "character_set_connection", "character_set_results",
                "collation_connection", "transaction_isolation", "transaction_read_only",
            )
            if (atLeast(image, 8, 0, 0)) names.add("information_schema_stats_expiry")
            val server = names.associateWith { scalar(c, "SELECT @@session.$it") }
            if (!c.autoCommit) c.commit()
            return server + mapOf("autoCommit" to c.autoCommit, "isolation" to c.transactionIsolation, "readOnly" to c.isReadOnly, "catalog" to c.catalog)
        }

        /** Gives the connection values that differ from the defaults and from every value the dump pins. */
        private fun prepare(image: String, c: Connection, autoCommit: Boolean, readOnly: Boolean) {
            c.createStatement().use { st ->
                st.execute("SET time_zone = '+05:00'")
                st.execute("SET NAMES latin1")
                if (atLeast(image, 8, 0, 0)) st.execute("SET SESSION information_schema_stats_expiry = 3600")
            }
            c.transactionIsolation = Connection.TRANSACTION_SERIALIZABLE
            c.isReadOnly = readOnly
            c.autoCommit = autoCommit
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an existing file is left alone`(image: String, @TempDir dir: Path) {
        val db = database(image) { SMALL }
        try {
            val out = dir.resolve("d.sql.gz")
            Files.writeString(out, "not a dump")
            assertThrows(FileAlreadyExistsException::class.java) { dump(image, db, ALL, out) }
            assertEquals("not a dump", Files.readString(out))
            Files.newDirectoryStream(dir).use { assertEquals(1, it.count()) }
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the result names the MyISAM table outside the snapshot`(image: String, @TempDir dir: Path) {
        val db = database(image) { SMALL }
        try {
            val result = dump(image, db, ALL, dir.resolve("d.sql.gz"))
            assertEquals(listOf("myi"), result.warnings)
            assertEquals(2, result.tables)
            assertEquals(2, result.tablesWithData)
            assertEquals(3L, result.rows)
            assertTrue("-- snapshot-excluded: 1" in MysqlDumpSupport.gunzip(dir.resolve("d.sql.gz")))
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the connection is as before in every outcome`(image: String, @TempDir dir: Path) {
        val db = database(image) { SMALL }
        val broken = database(image) { listOf("CREATE TABLE t (id INT)", "CREATE PROCEDURE the_proc() SELECT 1") }
        try {
            for ((autoCommit, readOnly) in listOf(true to false, false to true)) {
                MysqlServers.rawConnection(image).use { c ->
                    prepare(image, c, autoCommit, readOnly)
                    val before = state(image, c)
                    var n = 0
                    fun out() = dir.resolve("d${n++}-$autoCommit.sql.gz")

                    dump(image, db, ALL, out(), connection = c)
                    assertEquals(before, state(image, c), "after a success")

                    val existing = out().also { Files.writeString(it, "x") }
                    assertThrows(FileAlreadyExistsException::class.java) { dump(image, db, ALL, existing, connection = c) }
                    assertEquals(before, state(image, c), "after an existing file")

                    assertThrows(DumpUnsupportedException::class.java) { dump(image, broken, ALL, out(), connection = c) }
                    assertEquals(before, state(image, c), "after a census refusal")

                    assertThrows(IllegalArgumentException::class.java) { dump(image, "no_such_database_x", ALL, out(), connection = c) }
                    assertEquals(before, state(image, c), "after a missing database")

                    val cancelled = out()
                    assertThrows(DumpCancelledException::class.java) {
                        dump(image, db, ALL, cancelled, cancel = tokenOf { true }, connection = c)
                    }
                    assertFalse(Files.exists(cancelled))
                    assertEquals(before, state(image, c), "after a cancel before the file")

                    val inData = out()
                    val flag = AtomicBoolean(false)
                    val progress = object : NoProgress() {
                        override fun table(name: String, index: Int, total: Int) {
                            if (name == "a1") flag.set(true)
                        }
                    }
                    assertThrows(DumpCancelledException::class.java) {
                        dump(image, db, ALL, inData, progress = progress, cancel = tokenOf { flag.get() }, connection = c)
                    }
                    assertFalse(Files.exists(inData))
                    assertEquals(before, state(image, c), "after a cancel during the data")
                    assertEquals("1", scalar(c, "SELECT 1"), "the connection still works")
                }
            }
        } finally {
            drop(image, db, broken)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel during the data of a large table throws and leaves no file and the connection as before`(image: String, @TempDir dir: Path) {
        val db = database(image) { LOTS }
        try {
            // Reference: the whole dump of the table, no cancel.
            val referenceOut = dir.resolve("full.sql.gz")
            val fullStarted = System.nanoTime()
            val full = dump(image, db, ALL, referenceOut)
            val fullMillis = (System.nanoTime() - fullStarted) / 1_000_000
            assertEquals(200_002L, full.rows)

            for (trigger in listOf("table", "rows")) {
                val out = dir.resolve("cancel-$trigger.sql.gz")
                val flag = AtomicBoolean(false)
                val setAt = AtomicLong(0)
                fun set() {
                    if (flag.compareAndSet(false, true)) setAt.set(System.nanoTime())
                }
                val progress = object : NoProgress() {
                    @Volatile
                    private var current = ""

                    override fun table(name: String, index: Int, total: Int) {
                        current = name
                        if (trigger == "table" && name == "lots") set()
                    }

                    override fun rows(count: Long) {
                        if (trigger == "rows" && current == "lots") set()
                    }
                }
                MysqlServers.rawConnection(image).use { c ->
                    val before = state(image, c)
                    assertThrows(DumpCancelledException::class.java) {
                        dump(image, db, ALL, out, progress = progress, cancel = tokenOf { flag.get() }, connection = c)
                    }
                    val cancelMillis = (System.nanoTime() - setAt.get()) / 1_000_000
                    note("cancel on $image, token set on the first '$trigger' call while the table is lots: dump ended ${cancelMillis} ms later; whole dump of the same table: $fullMillis ms")
                    assertTrue(flag.get(), "the token was set")
                    assertFalse(Files.exists(out), "no file after a cancel")
                    Files.newDirectoryStream(dir).use { files -> assertFalse(files.any { it.fileName.toString().startsWith("cancel-$trigger") }) }
                    assertEquals(before, state(image, c), "connection state after the cancel")
                    assertEquals("1", scalar(c, "SELECT 1"))
                }
            }
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel while the read waits for a table lock ends within seconds with no file and the connection as before`(image: String, @TempDir dir: Path) {
        val db = database(image) { LOTS }
        val out = dir.resolve("locked.sql.gz")
        // The lock holder is a second connection; its lock is released in the finally block, never before the assertions.
        val holder = MysqlServers.rawConnection(image)
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "dump-under-lock").apply { isDaemon = true } }
        try {
            holder.createStatement().use { it.execute("LOCK TABLES `$db`.lots WRITE") }
            MysqlServers.rawConnection(image).use { c ->
                val before = state(image, c)
                val dumpId = scalar(c, "SELECT CONNECTION_ID()")!!.toLong()
                val flag = AtomicBoolean(false)
                val future = executor.submit<Unit> { dump(image, db, ALL, out, cancel = tokenOf { flag.get() }, connection = c); Unit }

                // Wait, with a bound, until the dump's own SELECT waits for the lock.
                val deadline = System.nanoTime() + 60_000_000_000L
                var waiting: String? = null
                while (waiting == null) {
                    check(System.nanoTime() < deadline) { "the dump never waited for the lock; done=${future.isDone}" }
                    check(!future.isDone) { "the dump ended before it waited for the lock" }
                    waiting = MysqlServers.rawConnection(image).use { w ->
                        w.createStatement().use { st ->
                            st.executeQuery("SELECT STATE, INFO FROM information_schema.PROCESSLIST WHERE ID = $dumpId").use { rs ->
                                if (rs.next() && rs.getString(1)?.startsWith("Waiting for") == true && rs.getString(2)?.startsWith("SELECT") == true) {
                                    rs.getString(1) + " | " + rs.getString(2).take(80)
                                } else {
                                    null
                                }
                            }
                        }
                    }
                    if (waiting == null) Thread.sleep(50)
                }
                note("cancel under lock on $image: the dump waits as '$waiting'")
                assertTrue("lots" in waiting, waiting)

                val setAt = System.nanoTime()
                flag.set(true)
                val failure = assertThrows(ExecutionException::class.java) { future.get(10, TimeUnit.SECONDS) }
                val millis = (System.nanoTime() - setAt) / 1_000_000
                note("cancel under lock on $image: DumpCancelledException $millis ms after the token, lock still held")
                assertTrue(failure.cause is DumpCancelledException, failure.cause.toString())
                assertTrue(millis < 5_000, "the cancel took $millis ms")
                assertFalse(Files.exists(out), "no file after a cancel")
                assertEquals(before, state(image, c), "connection state after the cancel")
                assertEquals("1", scalar(c, "SELECT 1"))
            }
        } finally {
            executor.shutdownNow()
            runCatching { holder.createStatement().use { it.execute("UNLOCK TABLES") } }
            runCatching { holder.close() }
            drop(image, db)
        }
    }
}
