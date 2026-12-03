package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpCancelledException
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpProgress
import dev.rowcrane.engine.core.dump.DumpResult
import dev.rowcrane.engine.core.dump.DumpUnsupportedException
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.postgres.PostgresDdlRenderer
import dev.rowcrane.engine.postgres.PostgresIntrospector
import dev.rowcrane.engine.postgres.PostgresServers
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The Rowcrane dump against `pg_dump --no-owner --no-acl --format=plain` of the same database: both are
 * restored with `psql -v ON_ERROR_STOP=1` into empty databases and must give the same structure, rows and sequences.
 */
class PostgresDumpFidelityTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        /** The Step 3 fixture plus a third table (a serial and a foreign key) and 10,000 generated rows per table. */
        val FIXTURE: String = PostgresDumpSectionsTest.FIXTURE + """
            CREATE TABLE app.notes (
              id serial PRIMARY KEY,
              ticket_id bigint REFERENCES app.tickets (id),
              body text
            );
            INSERT INTO core.accounts (email, name)
              SELECT 'user' || g || '@Example.com',
                     CASE WHEN g % 7 = 0 THEN NULL ELSE 'name ' || g || E'\ttab "q" \\ back caf' || chr(233) END
              FROM generate_series(1, 10000) g;
            INSERT INTO app.tickets (account_id, title, qty)
              SELECT 1 + (g % 10000),
                     CASE WHEN g % 11 = 0 THEN NULL ELSE 'ticket ' || g END,
                     CASE WHEN g % 5 = 0 THEN NULL ELSE g END
              FROM generate_series(1, 10000) g;
            INSERT INTO app.notes (ticket_id, body)
              SELECT t.id, 'note ' || row_number() OVER (ORDER BY t.id) FROM app.tickets t;
            SELECT nextval('app.loose_seq'), nextval('app.loose_seq');
        """

        private val NO_PROGRESS = object : DumpProgress {
            override fun phase(name: String) {}
            override fun table(name: String, index: Int, total: Int) {}
            override fun rows(count: Long) {}
            override fun bytes(count: Long) {}
        }

        private val NEVER = object : CancelToken {
            override val cancelled: Boolean = false
        }

        private val ALL = DumpOptions(DumpContent.STRUCTURE_AND_DATA, null, emptySet())

        /** One source database per image, with the Rowcrane dump and the pg_dump output of it. */
        private class Source(val database: String, val rowcrane: String, val pgDump: String)

        private val sources = ConcurrentHashMap<String, Source>()

        private fun source(image: String): Source = sources.computeIfAbsent(image) {
            val database = PostgresServers.emptyDatabase(image)
            PostgresServers.connect(image, database).use { it.createStatement().use { st -> st.execute(FIXTURE) } }
            val dir = Files.createTempDirectory("rowcrane-fidelity")
            try {
                val file = dir.resolve("dump.sql.gz")
                dumpTo(image, database, ALL, file)
                Source(database, gunzip(file), PostgresServers.pgDump(image, database))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        fun dumpTo(
            image: String,
            database: String,
            options: DumpOptions,
            out: Path,
            progress: DumpProgress = NO_PROGRESS,
            cancel: CancelToken = NEVER,
            producer: String = "test",
        ): DumpResult = PostgresServers.connect(image, database).use {
            PostgresDump.dump(it, database, options, out, progress, cancel, Clock.systemUTC(), producer)
        }

        fun gunzip(file: Path): String =
            GZIPInputStream(Files.newInputStream(file)).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun Connection.scalar(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    /** Restores [sql] with psql into a new empty database and returns its name. */
    private fun restore(image: String, sql: String): String {
        val database = PostgresServers.emptyDatabase(image)
        restoreInto(image, database, sql)
        return database
    }

    private fun restoreInto(image: String, database: String, sql: String) {
        val (exit, output) = PostgresServers.runPsqlFileOn(image, database, sql.toByteArray(Charsets.UTF_8))
        assertEquals(0, exit, output)
    }

    private fun withoutOwners(model: SchemaModel) = model.copy(
        schemas = model.schemas.map { s ->
            s.copy(
                owner = null,
                tables = s.tables.map { it.copy(owner = null) },
                sequences = s.sequences.map { it.copy(owner = null) },
                views = s.views.map { it.copy(owner = null) },
            )
        },
    )

    private fun model(image: String, database: String): SchemaModel =
        PostgresServers.session(image, database).use { withoutOwners(PostgresIntrospector(it).introspect()) }

    private fun tableNames(model: SchemaModel): List<String> =
        model.schemas.flatMap { s -> s.tables.map { "\"${s.name}\".\"${it.name}\"" } }

    private fun checksums(image: String, database: String, tables: List<String>): Map<String, String?> =
        PostgresServers.connect(image, database).use { c ->
            tables.associateWith { c.scalar("SELECT md5(string_agg(t::text, '|' ORDER BY t::text)) FROM $it t") }
        }

    private fun sequenceValues(image: String, database: String): Map<String, String?> =
        PostgresServers.connect(image, database).use { c ->
            c.createStatement().use { st ->
                st.executeQuery(
                    "SELECT schemaname || '.' || sequencename, last_value FROM pg_sequences " +
                        "WHERE schemaname NOT IN ('pg_catalog', 'information_schema') ORDER BY 1",
                ).use { rs ->
                    val out = LinkedHashMap<String, String?>()
                    while (rs.next()) out[rs.getString(1)] = rs.getString(2)
                    out
                }
            }
        }

    private fun counts(image: String, database: String, tables: List<String>): Map<String, String?> =
        PostgresServers.connect(image, database).use { c -> tables.associateWith { c.scalar("SELECT count(*) FROM $it") } }

    private fun drop(image: String, vararg databases: String) = databases.forEach { PostgresServers.dropDatabase(image, it) }

    @ParameterizedTest
    @MethodSource("images")
    fun `restored Rowcrane dump equals restored pg_dump`(image: String) {
        val source = source(image)
        val fromRowcrane = restore(image, source.rowcrane)
        val fromPgDump = restore(image, source.pgDump)
        try {
            val modelRowcrane = model(image, fromRowcrane)
            val modelPgDump = model(image, fromPgDump)
            assertEquals(modelPgDump, modelRowcrane)
            assertEquals(model(image, source.database), modelRowcrane)

            val tables = tableNames(modelPgDump)
            assertEquals(3, tables.size)
            val expected = checksums(image, fromPgDump, tables)
            assertTrue(expected.values.all { it != null })
            assertEquals(expected, checksums(image, fromRowcrane, tables))
            assertEquals(expected, checksums(image, source.database, tables))
            assertEquals(tables.associateWith { "10000" }, counts(image, fromRowcrane, tables))

            val sequences = sequenceValues(image, fromPgDump)
            assertTrue(sequences.size >= 4, sequences.toString())
            assertEquals(sequences, sequenceValues(image, fromRowcrane))
        } finally {
            drop(image, fromRowcrane, fromPgDump)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table selection restores those tables and their owned sequences only`(image: String, @TempDir dir: Path) {
        val source = source(image)
        val selection = setOf(TableRef("core", "accounts"), TableRef("app", "tickets"))
        dumpTo(image, source.database, DumpOptions(DumpContent.STRUCTURE_AND_DATA, selection, emptySet()), dir.resolve("d.gz"))
        val restored = restore(image, gunzip(dir.resolve("d.gz")))
        try {
            val model = model(image, restored)
            assertEquals(setOf("core.accounts", "app.tickets"), model.schemas.flatMap { s -> s.tables.map { "${s.name}.${it.name}" } }.toSet())
            assertEquals(setOf("app.ticket_seq"), model.schemas.flatMap { s -> s.sequences.map { "${s.name}.${it.name}" } }.toSet())
            assertTrue(model.schemas.all { it.views.isEmpty() })
            val tables = tableNames(model)
            assertEquals(checksums(image, source.database, tables), checksums(image, restored, tables))
            assertEquals(tables.associateWith { "10000" }, counts(image, restored, tables))
        } finally {
            drop(image, restored)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `structure content restores the structure and no rows`(image: String, @TempDir dir: Path) {
        val source = source(image)
        dumpTo(image, source.database, DumpOptions(DumpContent.STRUCTURE, null, emptySet()), dir.resolve("d.gz"))
        val restored = restore(image, gunzip(dir.resolve("d.gz")))
        try {
            val model = model(image, restored)
            assertEquals(model(image, source.database), model)
            assertEquals(tableNames(model).associateWith { "0" }, counts(image, restored, tableNames(model)))
        } finally {
            drop(image, restored)
        }
    }

    /**
     * DATA is restored into a database that holds the structure. The COPY blocks run in model order (schema, name), so
     * `app.notes` would come before `app.tickets` and its foreign key would reject the rows: the structure is loaded
     * WITHOUT post-data first (foreign keys, indexes, views), then the DATA dump, then the post-data.
     */
    @ParameterizedTest
    @MethodSource("images")
    fun `data content restores the rows into a database that has the pre-data structure`(image: String, @TempDir dir: Path) {
        val source = source(image)
        val (model, extensions, viewOrder) = PostgresServers.session(image, source.database).use {
            val m = PostgresIntrospector(it).introspect()
            Triple(m, PostgresDumpCatalog.extensions(it), PostgresDumpCatalog.viewOrder(it, m))
        }
        val sections = PostgresDdlRenderer.dumpSections(model, extensions, DdlStyle.CLEAN, viewOrder)
        dumpTo(image, source.database, DumpOptions(DumpContent.DATA, null, emptySet()), dir.resolve("d.gz"))
        val data = gunzip(dir.resolve("d.gz"))
        assertFalse("CREATE TABLE" in data)

        val restored = PostgresServers.emptyDatabase(image)
        try {
            PostgresServers.connect(image, restored).use { c ->
                c.createStatement().use { it.execute(sections.preData) }
            }
            // Without post-data a model-order COPY into the structure succeeds.
            restoreInto(image, restored, data)
            PostgresServers.connect(image, restored).use { c ->
                c.createStatement().use { it.execute(sections.postData) }
            }
            val tables = tableNames(model(image, source.database))
            assertEquals(model(image, source.database), model(image, restored))
            assertEquals(checksums(image, source.database, tables), checksums(image, restored, tables))
            assertEquals(sequenceValues(image, source.database), sequenceValues(image, restored))
        } finally {
            drop(image, restored)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a fixture with a function stops with DumpUnsupportedException and no file`(image: String, @TempDir dir: Path) {
        val database = PostgresServers.emptyDatabase(image)
        try {
            PostgresServers.connect(image, database).use {
                it.createStatement().use { st ->
                    st.execute("CREATE TABLE t (id int); CREATE FUNCTION f() RETURNS int LANGUAGE sql AS 'SELECT 1'")
                }
            }
            val out = dir.resolve("d.gz")
            val e = assertThrows(DumpUnsupportedException::class.java) { dumpTo(image, database, ALL, out) }
            assertEquals(listOf("function public.f"), e.found)
            assertFalse(Files.exists(out))
        } finally {
            drop(image, database)
        }
    }

    /**
     * The cancel is forced, not timed: when the dump announces the table (on the dump thread, right before the COPY),
     * a second session takes an ACCESS EXCLUSIVE lock on it and a helper thread waits until the COPY is visible in
     * pg_locks as a waiter. Only then the cancel token is set, so the dump's watcher always cancels a COPY that is
     * running and blocked on the lock. The helper frees the lock after 10 s whatever happens, so a missing cancel fails
     * the assertions instead of hanging.
     */
    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel during the copy of a locked table leaves no file`(image: String, @TempDir dir: Path) {
        val database = PostgresServers.emptyDatabase(image)
        var locker: Connection? = null
        var helper: Thread? = null
        val done = CountDownLatch(1)
        val helperFailure = AtomicReference<String?>(null)
        try {
            PostgresServers.connect(image, database).use {
                it.createStatement().use { st ->
                    st.execute("CREATE TABLE public.big AS SELECT g AS id, md5(g::text) AS v FROM generate_series(1, 1000) g")
                }
            }
            val out = dir.resolve("d.gz")
            val cancelFlag = AtomicBoolean(false)
            val token = object : CancelToken {
                override val cancelled: Boolean get() = cancelFlag.get()
            }
            val progress = object : DumpProgress {
                override fun phase(name: String) {}
                override fun table(name: String, index: Int, total: Int) {
                    val lockSession = PostgresServers.connect(image, database)
                    locker = lockSession
                    lockSession.autoCommit = false
                    // NOWAIT: fails loudly if the dump transaction already holds a conflicting lock on the table.
                    lockSession.createStatement().use { it.execute("LOCK TABLE public.big IN ACCESS EXCLUSIVE MODE NOWAIT") }
                    helper = Thread({
                        try {
                            PostgresServers.connect(image, database).use { poller ->
                                val deadline = System.nanoTime() + 30_000_000_000L
                                var waiting = "0"
                                while (waiting != "1" && System.nanoTime() < deadline) {
                                    waiting = poller.scalar(
                                        "SELECT count(*) FROM pg_locks WHERE relation = 'public.big'::regclass AND NOT granted",
                                    ) ?: "0"
                                    if (waiting != "1") Thread.sleep(20)
                                }
                                if (waiting != "1") helperFailure.set("the COPY never waited on the lock of public.big")
                            }
                        } catch (t: Throwable) {
                            helperFailure.set(t.toString())
                        } finally {
                            cancelFlag.set(true)
                            // Frees the table when no cancel arrives, so the dump ends and the test fails by assertion.
                            done.await(10, TimeUnit.SECONDS)
                            try {
                                lockSession.rollback()
                            } catch (_: SQLException) {
                            }
                        }
                    }, "rowcrane-test-lock-helper").apply {
                        isDaemon = true
                        start()
                    }
                }
                override fun rows(count: Long) {}
                override fun bytes(count: Long) {}
            }
            val e = assertThrows(DumpCancelledException::class.java) { dumpTo(image, database, ALL, out, progress, token) }
            assertNull(helperFailure.get())
            val sql = e.suppressed.filterIsInstance<SQLException>().singleOrNull()
            assertNotNull(sql, "the cancel must have reached the running COPY")
            assertEquals("57014", sql!!.sqlState)
            assertFalse(Files.exists(out))
        } finally {
            done.countDown()
            try {
                helper?.join()
            } finally {
                try {
                    locker?.rollback()
                } finally {
                    try {
                        locker?.close()
                    } finally {
                        drop(image, database)
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a row committed by another session after the dump started is not in the dump`(image: String, @TempDir dir: Path) {
        val database = PostgresServers.emptyDatabase(image)
        try {
            PostgresServers.connect(image, database).use {
                it.createStatement().use { st ->
                    st.execute("CREATE TABLE s (id int PRIMARY KEY, v text); INSERT INTO s VALUES (1, 'a'), (2, 'b'), (3, 'c')")
                }
            }
            val progress = object : DumpProgress {
                override fun phase(name: String) {}
                override fun table(name: String, index: Int, total: Int) {
                    PostgresServers.connect(image, database).use {
                        it.createStatement().use { st -> st.execute("INSERT INTO s VALUES (4, 'late')") }
                    }
                }
                override fun rows(count: Long) {}
                override fun bytes(count: Long) {}
            }
            val out = dir.resolve("d.gz")
            val result = dumpTo(image, database, ALL, out, progress)
            val text = gunzip(out)
            assertEquals(3L, result.rows)
            assertFalse("late" in text, text)
            assertTrue("3\tc" in text)
            PostgresServers.connect(image, database).use { assertEquals("4", it.scalar("SELECT count(*) FROM s")) }
        } finally {
            drop(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the file is rw------- and the header parses`(image: String, @TempDir dir: Path) {
        val database = PostgresServers.emptyDatabase(image)
        try {
            PostgresServers.connect(image, database).use {
                it.createStatement().use { st -> st.execute("CREATE TABLE s (id int); INSERT INTO s VALUES (1)") }
            }
            val out = dir.resolve("d.gz")
            dumpTo(image, database, ALL, out)
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(out)))
            val header = DumpHeader.parse(gunzip(out).lines())
            assertNotNull(header)
            assertEquals(database, header!!.database)
            assertEquals(DumpContent.STRUCTURE_AND_DATA, header.content)
            assertFalse(header.ownersAndGrants)
            assertEquals(1, header.objectCounts["tables"])
        } finally {
            drop(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a zero-column table and a generated-only table dump and restore with their rows`(image: String, @TempDir dir: Path) {
        val database = PostgresServers.emptyDatabase(image)
        var restored: String? = null
        try {
            PostgresServers.connect(image, database).use {
                it.createStatement().use { st ->
                    st.execute(
                        """
                        CREATE TABLE z ();
                        INSERT INTO z DEFAULT VALUES;
                        INSERT INTO z DEFAULT VALUES;
                        CREATE TABLE g (g int GENERATED ALWAYS AS (1) STORED);
                        INSERT INTO g DEFAULT VALUES;
                        INSERT INTO g DEFAULT VALUES;
                        INSERT INTO g DEFAULT VALUES;
                        """,
                    )
                }
            }
            val out = dir.resolve("d.gz")
            dumpTo(image, database, ALL, out)
            restored = restore(image, gunzip(out))
            val tables = listOf("public.z", "public.g")
            assertEquals(mapOf("public.z" to "2", "public.g" to "3"), counts(image, restored, tables))
        } finally {
            drop(image, database)
            restored?.let { drop(image, it) }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table reference without a schema matches nothing`(image: String, @TempDir dir: Path) {
        val database = PostgresServers.emptyDatabase(image)
        try {
            PostgresServers.connect(image, database).use {
                it.createStatement().use { st -> st.execute("CREATE TABLE t (id int); INSERT INTO t VALUES (1)") }
            }
            val out = dir.resolve("d.gz")
            val result = dumpTo(image, database, DumpOptions(DumpContent.STRUCTURE_AND_DATA, setOf(TableRef(null, "t")), emptySet()), out)
            assertEquals(0, result.tables)
            assertEquals(0L, result.rows)
            val text = gunzip(out)
            assertFalse("CREATE TABLE" in text, text)
            assertFalse("COPY" in text, text)
        } finally {
            drop(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table with a quoted references column and a LIKE check dumps to a file the reader accepts`(image: String, @TempDir dir: Path) {
        val database = PostgresServers.emptyDatabase(image)
        var restored: String? = null
        try {
            PostgresServers.connect(image, database).use {
                it.createStatement().use { st ->
                    st.execute(
                        """
                        CREATE TABLE public.people (
                          id serial PRIMARY KEY,
                          "references" integer,
                          name text CHECK (name LIKE 'a%')
                        );
                        INSERT INTO public.people ("references", name) VALUES (1, 'abc');
                        """,
                    )
                }
            }
            val out = dir.resolve("d.gz")
            dumpTo(image, database, ALL, out)
            val inventory = PostgresDumpReader.inventory(out)
            assertEquals(listOf(TableRef("public", "people")), inventory.tables)
            restored = restore(image, gunzip(out))
            assertEquals(mapOf("public.people" to "1"), counts(image, restored, listOf("public.people")))
        } finally {
            drop(image, database)
            restored?.let { drop(image, it) }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a one-table selection writes the schema of an extension the table uses before the extension`(image: String, @TempDir dir: Path) {
        val database = PostgresServers.emptyDatabase(image)
        var restored: String? = null
        try {
            PostgresServers.connect(image, database).use {
                it.createStatement().use { st ->
                    st.execute(
                        """
                        CREATE SCHEMA ext;
                        CREATE EXTENSION citext WITH SCHEMA ext;
                        CREATE TABLE public.people (id serial PRIMARY KEY, email ext.citext NOT NULL);
                        CREATE TABLE public.other (id int);
                        INSERT INTO public.people (email) VALUES ('A@b.c');
                        """,
                    )
                }
            }
            val out = dir.resolve("d.gz")
            val selection = setOf(TableRef("public", "people"))
            dumpTo(image, database, DumpOptions(DumpContent.STRUCTURE_AND_DATA, selection, emptySet()), out)
            val text = gunzip(out)
            val schemaAt = text.indexOf("CREATE SCHEMA ext;")
            val extensionAt = text.indexOf("CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA ext;")
            assertTrue(schemaAt in 0 until extensionAt, text)
            val inventory = PostgresDumpReader.inventory(out)
            assertEquals(listOf(TableRef("public", "people")), inventory.tables)
            assertEquals(listOf("ext"), inventory.schemas)
            restored = restore(image, text)
            assertEquals(mapOf("public.people" to "1"), counts(image, restored, listOf("public.people")))
        } finally {
            drop(image, database)
            restored?.let { drop(image, it) }
        }
    }
}
