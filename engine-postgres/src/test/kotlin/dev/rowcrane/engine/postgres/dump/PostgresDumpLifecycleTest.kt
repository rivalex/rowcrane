package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpCancelledException
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.postgres.PostgresServers
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.ALL
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.CopyBlocker
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.NEVER
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.NoProgress
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.checksums
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.counts
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.database
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.drop
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.model
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.restore
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.scalar
import dev.rowcrane.engine.postgres.dump.PostgresDumpFidelityTest.Companion.dumpTo
import dev.rowcrane.engine.postgres.dump.PostgresDumpFidelityTest.Companion.gunzip
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** The lifecycle of a dump: excluded data, virtual columns, connection state, cancel, failure, existing output. */
class PostgresDumpLifecycleTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        @JvmStatic
        fun postgres18(): List<String> = listOf("postgres:18-alpine")

        private val SETTINGS = listOf(
            "DateStyle", "IntervalStyle", "statement_timeout", "lock_timeout", "idle_in_transaction_session_timeout",
            "extra_float_digits", "search_path",
        )

        private const val TWO_TABLES = """
            CREATE SCHEMA app;
            CREATE TABLE app.a1 (id int PRIMARY KEY, v text);
            CREATE TABLE app.a2 (id int PRIMARY KEY, v text);
            INSERT INTO app.a1 SELECT g, 'a' || g FROM generate_series(1, 20) g;
            INSERT INTO app.a2 SELECT g, 'b' || g FROM generate_series(1, 20) g;
        """

        private fun clock() = Clock.systemUTC()

        private fun tokenOf(state: () -> Boolean) = object : CancelToken {
            override val cancelled: Boolean get() = state()
        }
    }

    /** Gives the connection settings that differ from the defaults and from the pins, then returns the state to compare. */
    private fun prepare(c: Connection, autoCommit: Boolean = true): Map<String, Any?> {
        c.createStatement().use {
            it.execute(
                "SET statement_timeout = '45s'; SET lock_timeout = '7s'; SET idle_in_transaction_session_timeout = '90s'; " +
                    "SET DateStyle = 'ISO, DMY'; SET IntervalStyle = 'sql_standard'; SET extra_float_digits = 0; " +
                    "SET search_path = 'public, pg_catalog'",
            )
        }
        c.transactionIsolation = Connection.TRANSACTION_SERIALIZABLE
        val state = state(c)
        if (!autoCommit) {
            c.autoCommit = false
            c.commit()
        }
        return state.toMutableMap().also { it["autoCommit"] = autoCommit }
    }

    private fun state(c: Connection): Map<String, Any?> {
        val settings = SETTINGS.associateWith { scalar(c, "SELECT current_setting('$it')") }
        return settings + mapOf("autoCommit" to c.autoCommit, "isolation" to c.transactionIsolation, "readOnly" to c.isReadOnly)
    }

    private fun assertRestored(before: Map<String, Any?>, c: Connection) {
        if (!c.autoCommit) c.commit()
        assertEquals(before, state(c))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `data excluded keeps the structure and writes no COPY block for the table`(image: String, @TempDir dir: Path) {
        val source = database(image, TWO_TABLES)
        var target: String? = null
        try {
            val out = dir.resolve("d.gz")
            val options = DumpOptions(DumpContent.STRUCTURE_AND_DATA, null, setOf(TableRef("app", "a1")))
            val result = dumpTo(image, source, options, out)
            val text = gunzip(out)
            assertTrue("CREATE TABLE app.a1" in text)
            assertFalse("COPY \"app\".\"a1\"" in text, text)
            assertTrue("COPY \"app\".\"a2\"" in text)
            assertEquals(2, result.tables)
            assertEquals(1, result.tablesWithData)
            assertEquals(20L, result.rows)

            target = restore(image, text)
            assertEquals(mapOf("app.a1" to "0", "app.a2" to "20"), counts(image, target, listOf("app.a1", "app.a2")))
            assertEquals(model(image, source), model(image, target))
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `content data does not count a table without data as in the file`(image: String, @TempDir dir: Path) {
        val source = database(image, TWO_TABLES)
        try {
            val out = dir.resolve("d.gz")
            val options = DumpOptions(DumpContent.DATA, null, setOf(TableRef("app", "a1")))
            val result = dumpTo(image, source, options, out)
            val text = gunzip(out)
            assertFalse("COPY \"app\".\"a1\"" in text, text)
            assertTrue("COPY \"app\".\"a2\"" in text)
            assertEquals(1, result.tables)
            assertEquals(1, result.tablesWithData)
        } finally {
            drop(image, source, null)
        }
    }

    @ParameterizedTest
    @MethodSource("postgres18")
    fun `a PostgreSQL 18 virtual generated column dumps and restores`(image: String, @TempDir dir: Path) {
        val source = database(
            image,
            """
            CREATE TABLE v (id int PRIMARY KEY, n int, d int GENERATED ALWAYS AS (n * 2) VIRTUAL);
            INSERT INTO v (id, n) VALUES (1, 10), (2, 20), (3, NULL);
            """,
        )
        var target: String? = null
        try {
            val out = dir.resolve("d.gz")
            dumpTo(image, source, ALL, out)
            val text = gunzip(out)
            assertTrue("VIRTUAL" in text, text)
            assertTrue("COPY \"public\".\"v\" (\"id\", \"n\") FROM stdin;" in text, text)
            target = restore(image, text)
            assertEquals(model(image, source), model(image, target))
            assertEquals(checksums(image, source, listOf("public.v")), checksums(image, target, listOf("public.v")))
            PostgresServers.connect(image, target).use { assertEquals("20", scalar(it, "SELECT d FROM v WHERE id = 1")) }
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the connection state is restored after a successful dump`(image: String, @TempDir dir: Path) {
        val source = database(image, TWO_TABLES)
        try {
            for (autoCommit in listOf(true, false)) {
                PostgresServers.connect(image, source).use { c ->
                    val before = prepare(c, autoCommit)
                    PostgresDump.dump(c, source, ALL, dir.resolve("ok-$autoCommit.gz"), NoProgress(), NEVER, clock(), "t")
                    assertRestored(before, c)
                }
            }
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the connection state is restored after a failure that leaves the transaction usable`(image: String, @TempDir dir: Path) {
        val source = database(image, TWO_TABLES)
        try {
            PostgresServers.connect(image, source).use { c ->
                val before = prepare(c)
                val out = dir.resolve("d.gz")
                val progress = object : NoProgress() {
                    override fun table(name: String, index: Int, total: Int) = throw IllegalStateException("boom")
                }
                val e = assertThrows(IllegalStateException::class.java) {
                    PostgresDump.dump(c, source, ALL, out, progress, NEVER, clock(), "t")
                }
                assertEquals("boom", e.message)
                assertFalse(Files.exists(out))
                assertRestored(before, c)
            }
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a query cancelled by the server while the token is false is rethrown as SQLException and the state is restored`(
        image: String,
        @TempDir dir: Path,
    ) {
        val source = database(image, "CREATE TABLE public.big AS SELECT g AS id FROM generate_series(1, 1000) g")
        try {
            PostgresServers.connect(image, source).use { c ->
                val before = prepare(c)
                val pid = scalar(c, "SELECT pg_backend_pid()")!!.toInt()
                CopyBlocker(image, source, "public.big") { poller ->
                    poller.createStatement().use { it.execute("SELECT pg_cancel_backend($pid)") }
                }.use { blocker ->
                    val out = dir.resolve("d.gz")
                    val e = assertThrows(SQLException::class.java) {
                        PostgresDump.dump(c, source, ALL, out, blocker.progress, NEVER, clock(), "t")
                    }
                    assertNull(blocker.failure.get())
                    assertEquals("57014", e.sqlState)
                    assertFalse(Files.exists(out))
                }
                // The transaction was aborted by the cancel: the rollback of the dump returns every setting.
                assertRestored(before, c)
            }
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the connection state is restored after a cancel`(image: String, @TempDir dir: Path) {
        val source = database(image, TWO_TABLES)
        try {
            PostgresServers.connect(image, source).use { c ->
                val before = prepare(c)
                val flag = AtomicBoolean(false)
                val token = tokenOf { flag.get() }
                val progress = object : NoProgress() {
                    override fun rows(count: Long) = flag.set(true)
                }
                val out = dir.resolve("d.gz")
                assertThrows(DumpCancelledException::class.java) {
                    PostgresDump.dump(c, source, ALL, out, progress, token, clock(), "t")
                }
                assertFalse(Files.exists(out))
                assertRestored(before, c)
            }
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a token that is already cancelled stops the dump and writes no file`(image: String, @TempDir dir: Path) {
        val source = database(image, TWO_TABLES)
        try {
            val out = dir.resolve("d.gz")
            val e = assertThrows(DumpCancelledException::class.java) {
                dumpTo(image, source, ALL, out, cancel = tokenOf { true })
            }
            assertTrue(e.suppressed.isEmpty())
            assertFalse(Files.exists(out))
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel between two tables stops before the second one and writes no file`(image: String, @TempDir dir: Path) {
        val source = database(image, TWO_TABLES)
        try {
            val flag = AtomicBoolean(false)
            val announced = ArrayList<String>()
            val progress = object : NoProgress() {
                override fun table(name: String, index: Int, total: Int) {
                    announced.add(name)
                }

                override fun rows(count: Long) = flag.set(true)
            }
            val out = dir.resolve("d.gz")
            val e = assertThrows(DumpCancelledException::class.java) {
                dumpTo(image, source, ALL, out, progress, tokenOf { flag.get() })
            }
            assertEquals(listOf("app.a1"), announced)
            assertTrue(e.suppressed.isEmpty())
            assertFalse(Files.exists(out))
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a progress callback that throws after a table was written leaves no file`(image: String, @TempDir dir: Path) {
        val source = database(image, TWO_TABLES)
        try {
            val progress = object : NoProgress() {
                override fun rows(count: Long) = throw IllegalStateException("callback failed")
            }
            val out = dir.resolve("d.gz")
            val e = assertThrows(IllegalStateException::class.java) { dumpTo(image, source, ALL, out, progress) }
            assertEquals("callback failed", e.message)
            assertFalse(Files.exists(out))
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an existing output file is left untouched`(image: String, @TempDir dir: Path) {
        val source = database(image, TWO_TABLES)
        try {
            val out = dir.resolve("d.gz")
            Files.writeString(out, "keep me")
            assertThrows(FileAlreadyExistsException::class.java) { dumpTo(image, source, ALL, out) }
            assertEquals("keep me", Files.readString(out))
        } finally {
            drop(image, source)
        }
    }
}
