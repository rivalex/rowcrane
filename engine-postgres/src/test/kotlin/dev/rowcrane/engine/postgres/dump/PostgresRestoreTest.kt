package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.core.dump.RestoreBlocker
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreCommitUncertainException
import dev.rowcrane.engine.core.dump.RestoreDataException
import dev.rowcrane.engine.core.dump.RestoreException
import dev.rowcrane.engine.core.dump.RestoreLockTimeoutException
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreResult
import dev.rowcrane.engine.core.dump.RestoreStatementException
import dev.rowcrane.engine.postgres.PostgresIdentifiers
import dev.rowcrane.engine.postgres.PostgresServers
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * The PostgreSQL restore into a new or an empty database, on every image: fidelity against the source, the checks of
 * `precheck`, errors that never carry a value, cancellation, and the state the restore leaves behind.
 */
class PostgresRestoreTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        @JvmStatic
        fun imagesAndModes(): List<Arguments> =
            PostgresServers.images.flatMap { image ->
                listOf(RestoreMode.EMPTY_DATABASE, RestoreMode.NEW_DATABASE).map { Arguments.of(image, it) }
            }

        /** The 10 s lock timeout makes this case slow: two images are enough. */
        @JvmStatic
        fun oldestAndNewest(): List<String> = listOf(PostgresServers.images.first(), PostgresServers.images.last())

        private const val SECRET = "SECRET-VALUE-42"

        private val SETS = "SET client_encoding = 'UTF8';\nSET standard_conforming_strings = on;\n" +
            "SET check_function_bodies = false;\nSET search_path = '';\n"

        private val DECIDER = OrphanDecider { emptyMap() }

        /** The fixture of the dump tests in a source database, with its full dump and the inventory of it, per image. */
        private class Fixture(val database: String, val path: Path, val inventory: PostgresDumpInventory)

        private val fixtures = ConcurrentHashMap<String, Fixture>()

        private fun fixture(image: String): Fixture = fixtures.computeIfAbsent(image) {
            val database = PostgresServers.emptyDatabase(image)
            PostgresServers.connect(image, database).use { it.createStatement().use { st -> st.execute(PostgresDumpFidelityTest.FIXTURE) } }
            val dir = Files.createTempDirectory("rowcrane-restore")
            dir.toFile().deleteOnExit()
            val file = dir.resolve("dump.sql.gz")
            file.toFile().deleteOnExit()
            PostgresDumpFidelityTest.dumpTo(image, database, DumpTestSupport.ALL, file)
            Fixture(database, file, PostgresDumpReader.inventory(file))
        }
    }

    @TempDir
    lateinit var dir: Path

    private var counter = 0

    // ---- helpers ----

    private class Flag : CancelToken {
        @Volatile
        var on = false
        override val cancelled: Boolean get() = on
    }

    private val never = object : CancelToken {
        override val cancelled: Boolean = false
    }

    private class Recorder(
        val onPhase: (String) -> Unit = {},
        val onStatement: (String, String?) -> Unit = { _, _ -> },
        val onTable: (String, Int, Int) -> Unit = { _, _, _ -> },
    ) : RestoreProgress {
        val phases = ArrayList<String>()
        val statements = ArrayList<Pair<String, String?>>()
        val tables = ArrayList<Triple<String, Int, Int>>()
        val reads = ArrayList<Pair<Long, Long>>()
        var rows = 0L

        override fun phase(name: String) {
            phases.add(name)
            onPhase(name)
        }

        override fun statement(kind: String, objectName: String?) {
            statements.add(kind to objectName)
            onStatement(kind, objectName)
        }

        override fun table(name: String, index: Int, total: Int) {
            tables.add(Triple(name, index, total))
            onTable(name, index, total)
        }

        override fun rows(count: Long) {
            rows += count
        }

        override fun read(compressedBytes: Long, totalCompressedBytes: Long) {
            reads.add(compressedBytes to totalCompressedBytes)
        }
    }

    /** A hand-written dump: header with the counts of [body], the four SET lines, then [body]. */
    private fun hand(
        body: String,
        content: DumpContent = DumpContent.STRUCTURE_AND_DATA,
        ownersAndGrants: Boolean = false,
    ): Path {
        fun count(pattern: String) = Regex(pattern, RegexOption.MULTILINE).findAll(body).count()
        val header = DumpHeader(
            rowcraneVersion = "test",
            engine = Engine.POSTGRESQL,
            serverVersion = "18.0",
            database = "d",
            createdUtc = Instant.parse("2026-11-05T10:00:00Z"),
            content = content,
            ownersAndGrants = ownersAndGrants,
            masked = false,
            objectCounts = linkedMapOf(
                "tables" to count("^CREATE (UNLOGGED )?TABLE "),
                "views" to count("^CREATE VIEW "),
                "sequences" to count("^CREATE SEQUENCE "),
                "extensions" to count("^CREATE EXTENSION "),
            ),
        )
        val path = dir.resolve("hand${counter++}.sql.gz")
        GZIPOutputStream(Files.newOutputStream(path)).use { it.write((header.render() + "\n" + SETS + "\n" + body).toByteArray(Charsets.UTF_8)) }
        return path
    }

    private fun Connection.scalar(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    private fun newName() = "t_" + UUID.randomUUID().toString().replace("-", "")

    private class Outcome(val database: String, val result: Result<RestoreResult>) {
        fun value(): RestoreResult = result.getOrThrow()
        fun failure(): Throwable = result.exceptionOrNull() ?: throw AssertionError("the restore did not fail")
    }

    /**
     * Restores [path] in [mode]. An empty database is created (and prepared with [prepare]) for the empty mode; the new
     * database is created by the restore, and [prepare] runs on it right after, before the restore opens it.
     */
    private fun restore(
        image: String,
        mode: RestoreMode,
        path: Path,
        progress: RestoreProgress = Recorder(),
        cancel: CancelToken = never,
        prepare: (String) -> Unit = {},
    ): Outcome {
        val inventory = PostgresDumpReader.inventory(path)
        return if (mode == RestoreMode.EMPTY_DATABASE) {
            val database = PostgresServers.emptyDatabase(image)
            prepare(database)
            val result = runCatching {
                PostgresServers.connect(image, database).use {
                    PostgresRestore.intoEmptyDatabase(it, path, inventory, progress, cancel, DECIDER, Clock.systemUTC())
                }
            }
            Outcome(database, result)
        } else {
            val name = newName()
            val result = runCatching {
                PostgresServers.rawConnection(image).use { server ->
                    PostgresRestore.intoNewDatabase(
                        server, name, { database -> prepare(database); PostgresServers.connect(image, database) },
                        path, inventory, progress, cancel, DECIDER, Clock.systemUTC(),
                    )
                }
            }
            Outcome(name, result)
        }
    }

    /** The line where the statement about [table] starts. */
    private fun statementLine(path: Path, table: TableRef): Long {
        var line = 0L
        PostgresDumpReader.read(
            path, PostgresDumpReader.inventory(path), { if (it.table == table) line = it.line }, { _, data -> data.readBytes() }, { _, _ -> },
        )
        assertTrue(line > 0)
        return line
    }

    private fun databaseExists(image: String, name: String): Boolean =
        PostgresServers.rawConnection(image).use { it.scalar("SELECT count(*) FROM pg_database WHERE datname = '$name'") == "1" }

    /** Nothing of the dump is left: no relation, no extra schema, no extension but plpgsql; a new database is gone. */
    private fun assertNothingRestored(image: String, mode: RestoreMode, database: String) {
        if (mode == RestoreMode.NEW_DATABASE) {
            assertFalse(databaseExists(image, database), "the new database $database is still there")
            return
        }
        PostgresServers.connect(image, database).use { c ->
            assertEquals(
                "0",
                c.scalar(
                    "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                        "WHERE n.nspname NOT IN ('pg_catalog', 'information_schema', 'pg_toast')",
                ),
            )
            assertEquals(
                "0",
                c.scalar(
                    "SELECT count(*) FROM pg_namespace WHERE nspname NOT IN ('pg_catalog', 'information_schema', 'pg_toast', 'public') " +
                        "AND nspname NOT LIKE 'pg_%'",
                ),
            )
            assertEquals("0", c.scalar("SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql'"))
        }
    }

    private fun cleanup(image: String, database: String) = PostgresServers.dropDatabase(image, database)

    private fun assertSameContent(image: String, source: String, target: String, inventory: PostgresDumpInventory) {
        assertEquals(DumpTestSupport.model(image, source), DumpTestSupport.model(image, target))
        val tables = inventory.tables.map { PostgresIdentifiers.qualified(it) }
        assertTrue(tables.isNotEmpty())
        assertEquals(DumpTestSupport.checksums(image, source, tables), DumpTestSupport.checksums(image, target, tables))
        assertEquals(DumpTestSupport.counts(image, source, tables), DumpTestSupport.counts(image, target, tables))
        assertEquals(DumpTestSupport.sequenceValues(image, source), DumpTestSupport.sequenceValues(image, target))
    }

    /** Every text of [failure] and of everything attached to it. */
    private fun everyText(failure: Throwable): String {
        val out = StringWriter()
        failure.printStackTrace(PrintWriter(out))
        return failure.toString() + "\n" + failure.message + "\n" + out
    }

    private fun blockersOf(image: String, mode: RestoreMode, path: Path, prepare: (String) -> Unit = {}, name: String? = null): List<RestoreBlocker> {
        val inventory = PostgresDumpReader.inventory(path)
        val database = PostgresServers.emptyDatabase(image)
        try {
            prepare(database)
            return PostgresServers.connect(image, database).use { PostgresRestore.precheck(it, mode, inventory, name) }
        } finally {
            cleanup(image, database)
        }
    }

    private fun kinds(blockers: List<RestoreBlocker>) = blockers.map { it.kind }

    // ---- fidelity ----

    @ParameterizedTest
    @MethodSource("imagesAndModes")
    fun `the fixture dump restores to a database equal to the source`(image: String, mode: RestoreMode) {
        val fixture = fixture(image)
        val recorder = Recorder()
        val outcome = restore(image, mode, fixture.path, recorder)
        try {
            val result = outcome.value()
            assertEquals(outcome.database, result.database)
            assertEquals(fixture.inventory.copies.size, result.tables)
            assertEquals(30_000L, result.rows)
            assertEquals(30_000L, recorder.rows)
            val restored = fixture.inventory.tables.map { PostgresIdentifiers.qualified(it) }
            assertEquals(
                DumpTestSupport.counts(image, outcome.database, restored).values.count { it != "0" },
                result.tablesWithData,
            )
            assertSameContent(image, fixture.database, outcome.database, fixture.inventory)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a structure dump restores no rows`(image: String) {
        val fixture = fixture(image)
        val file = dir.resolve("structure${counter++}.sql.gz")
        PostgresDumpFidelityTest.dumpTo(image, fixture.database, DumpOptions(DumpContent.STRUCTURE, null, emptySet()), file)
        val outcome = restore(image, RestoreMode.EMPTY_DATABASE, file)
        try {
            val result = outcome.value()
            assertEquals(0, result.tables)
            assertEquals(0, result.tablesWithData)
            assertEquals(0L, result.rows)
            val tables = fixture.inventory.tables.map { PostgresIdentifiers.qualified(it) }
            assertEquals(tables.associateWith { "0" }, DumpTestSupport.counts(image, outcome.database, tables))
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `progress reports the phases, every table and read ending at the file size`(image: String) {
        val fixture = fixture(image)
        val recorder = Recorder()
        val outcome = restore(image, RestoreMode.EMPTY_DATABASE, fixture.path, recorder)
        try {
            outcome.value()
            assertEquals(listOf("checks", "structure", "data", "constraints"), recorder.phases)
            assertEquals(
                fixture.inventory.copies.mapIndexed { index, copy -> Triple("${copy.table.schema}.${copy.table.name}", index + 1, fixture.inventory.copies.size) },
                recorder.tables,
            )
            assertTrue(recorder.statements.any { it.first == "CREATE_TABLE" && it.second == "core.accounts" }, recorder.statements.toString())
            val size = Files.size(fixture.path)
            assertEquals(size to size, recorder.reads.last())
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the session settings are unchanged after a restore and no cancel thread is left`(image: String) {
        val fixture = fixture(image)
        val database = PostgresServers.emptyDatabase(image)
        try {
            PostgresServers.connect(image, database).use { c ->
                val searchPath = c.scalar("SELECT current_setting('search_path')")
                val lockTimeout = c.scalar("SELECT current_setting('lock_timeout')")
                val isolation = c.transactionIsolation
                PostgresRestore.intoEmptyDatabase(c, fixture.path, fixture.inventory, Recorder(), never, DECIDER, Clock.systemUTC())
                assertEquals(searchPath, c.scalar("SELECT current_setting('search_path')"))
                assertEquals(lockTimeout, c.scalar("SELECT current_setting('lock_timeout')"))
                assertTrue(c.autoCommit)
                assertFalse(c.isReadOnly)
                assertEquals(isolation, c.transactionIsolation)
                assertEquals("10000", c.scalar("SELECT count(*) FROM core.accounts"))
                assertNoCancelThread()
            }
        } finally {
            cleanup(image, database)
        }
    }

    private fun assertNoCancelThread() {
        val alive = Thread.getAllStackTraces().keys.filter { it.name == "rowcrane-restore-cancel" && it.isAlive }
        assertTrue(alive.isEmpty(), "threads left: $alive")
    }

    // ---- precheck ----

    @ParameterizedTest
    @MethodSource("images")
    fun `precheck gives no blocker for an empty database and for the fixture dump`(image: String) {
        val fixture = fixture(image)
        assertEquals(emptyList<RestoreBlocker>(), blockersOf(image, RestoreMode.EMPTY_DATABASE, fixture.path))
        assertEquals(emptyList<RestoreBlocker>(), blockersOf(image, RestoreMode.NEW_DATABASE, fixture.path, name = newName()))
        // plpgsql is installed in pg_catalog by every database; its system objects are never OBJECTS_PRESENT.
        val catalog = hand("CREATE EXTENSION IF NOT EXISTS plpgsql WITH SCHEMA pg_catalog;\nCREATE TABLE public.t (x integer);\n")
        assertEquals(emptyList<RestoreBlocker>(), blockersOf(image, RestoreMode.EMPTY_DATABASE, catalog))
        assertEquals(emptyList<RestoreBlocker>(), blockersOf(image, RestoreMode.NEW_DATABASE, catalog, name = newName()))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `precheck reports owners and grants, a data dump, a missing extension and an extension that may not go to pg_catalog`(image: String) {
        val owners = hand("CREATE TABLE public.t (x integer);\n", ownersAndGrants = true)
        for (mode in listOf(RestoreMode.EMPTY_DATABASE, RestoreMode.NEW_DATABASE)) {
            val name = if (mode == RestoreMode.NEW_DATABASE) newName() else null
            assertEquals(
                listOf(RestoreBlocker(BlockerKind.OWNERS_AND_GRANTS_NOT_SUPPORTED, emptyList())),
                blockersOf(image, mode, owners, name = name),
            )
            val data = hand("COPY public.t FROM stdin;\n1\n\\.\n", DumpContent.DATA)
            assertEquals(
                listOf(RestoreBlocker(BlockerKind.CONTENT_NOT_RESTORABLE_IN_MODE, listOf("DATA"))),
                blockersOf(image, mode, data, name = name),
            )
            val missing = hand("CREATE EXTENSION IF NOT EXISTS no_such_extension WITH SCHEMA public;\nCREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA public;\n")
            assertEquals(
                listOf(RestoreBlocker(BlockerKind.EXTENSION_UNAVAILABLE, listOf("no_such_extension"))),
                blockersOf(image, mode, missing, name = name),
            )
            // citext is relocatable: its control file does not put it in pg_catalog.
            val catalog = hand("CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA pg_catalog;\nCREATE EXTENSION IF NOT EXISTS plpgsql WITH SCHEMA pg_catalog;\n")
            assertEquals(
                listOf(RestoreBlocker(BlockerKind.EXTENSION_SCHEMA_NOT_ALLOWED, listOf("citext"))),
                blockersOf(image, mode, catalog, name = name),
            )
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `precheck reports a client encoding other than UTF8`(image: String) {
        val path = hand("CREATE TABLE public.t (x integer);\n")
        val inventory = PostgresDumpReader.inventory(path)
        val database = PostgresServers.emptyDatabase(image)
        try {
            PostgresServers.connectAllowingEncodingChanges(image, database).use { c ->
                c.createStatement().use { it.execute("SET client_encoding = 'LATIN1'") }
                assertEquals(
                    listOf(RestoreBlocker(BlockerKind.CLIENT_ENCODING_NOT_UTF8, emptyList())),
                    PostgresRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory),
                )
                c.createStatement().use { it.execute("SET client_encoding = 'UTF8'") }
                assertEquals(emptyList<RestoreBlocker>(), PostgresRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory))
            }
        } finally {
            cleanup(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `precheck reports a new database name that is invalid or exists`(image: String) {
        val path = hand("CREATE TABLE public.t (x integer);\n")
        val invalid = listOf("", "   ", "a".repeat(64), "é".repeat(32), "bad\nname", "bad\u0000name", "bad\u007fname")
        for (name in invalid) {
            assertEquals(
                listOf(RestoreBlocker(BlockerKind.INVALID_DATABASE_NAME, listOf(name))),
                blockersOf(image, RestoreMode.NEW_DATABASE, path, name = name),
                "name: ${name.map { it.code }}",
            )
        }
        // 63 bytes is the longest name PostgreSQL keeps.
        assertEquals(emptyList<RestoreBlocker>(), blockersOf(image, RestoreMode.NEW_DATABASE, path, name = "a".repeat(63)))
        assertEquals(emptyList<RestoreBlocker>(), blockersOf(image, RestoreMode.NEW_DATABASE, path, name = "é".repeat(31)))
        val existing = PostgresServers.emptyDatabase(image)
        try {
            assertEquals(
                listOf(RestoreBlocker(BlockerKind.DATABASE_EXISTS, listOf(existing))),
                blockersOf(image, RestoreMode.NEW_DATABASE, path, name = existing),
            )
        } finally {
            cleanup(image, existing)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `precheck for an empty database reports an existing schema`(image: String) {
        val path = hand("CREATE SCHEMA app;\nCREATE SCHEMA other;\nCREATE TABLE app.t (x integer);\n")
        val blockers = blockersOf(image, RestoreMode.EMPTY_DATABASE, path, { DumpTestSupport.exec(image, it, "CREATE SCHEMA app") })
        assertEquals(listOf(RestoreBlocker(BlockerKind.SCHEMA_EXISTS, listOf("app"))), blockers)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `precheck for an empty database lists the objects of the used schemas that no extension owns`(image: String) {
        val path = hand("CREATE TABLE public.other (x integer);\n")
        val setup = """
            CREATE TABLE public.tbl (id int);
            CREATE VIEW public.vw AS SELECT 1 AS x;
            CREATE MATERIALIZED VIEW public.mv AS SELECT 1 AS x;
            CREATE SEQUENCE public.seq;
            CREATE FOREIGN DATA WRAPPER w;
            CREATE SERVER s FOREIGN DATA WRAPPER w;
            CREATE FOREIGN TABLE public.ft (id int) SERVER s;
            CREATE FUNCTION public.fn() RETURNS int LANGUAGE sql AS 'SELECT 1';
            CREATE TYPE public.en AS ENUM ('a');
            CREATE DOMAIN public.dm AS int;
            CREATE TYPE public.rg AS RANGE (subtype = int);
            CREATE TYPE public.cmp AS (a int);
            CREATE EXTENSION citext;
        """
        val blockers = blockersOf(image, RestoreMode.EMPTY_DATABASE, path, { DumpTestSupport.exec(image, it, setup) })
        assertEquals(listOf(BlockerKind.OBJECTS_PRESENT), kinds(blockers))
        assertEquals(
            setOf(
                "composite type public.cmp", "domain public.dm", "enum public.en", "routine public.fn", "foreign table public.ft",
                "materialized view public.mv", "range public.rg", "multirange public.rg_multirange", "sequence public.seq",
                "table public.tbl", "view public.vw",
                // The constructors of the range and of its multirange are routines of their own.
                "routine public.rg", "routine public.rg_multirange",
            ),
            blockers.single().names.toSet(),
        )
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `precheck for an empty database does not count an extension's own objects and finds an extension in another schema`(image: String) {
        val path = hand("CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA public;\nCREATE TABLE public.t (x public.citext);\n")
        assertEquals(
            emptyList<RestoreBlocker>(),
            blockersOf(image, RestoreMode.EMPTY_DATABASE, path, { DumpTestSupport.exec(image, it, "CREATE EXTENSION citext") }),
        )
        val elsewhere = blockersOf(
            image, RestoreMode.EMPTY_DATABASE, path,
            { DumpTestSupport.exec(image, it, "CREATE SCHEMA ext; CREATE EXTENSION citext WITH SCHEMA ext") },
        )
        assertEquals(listOf(RestoreBlocker(BlockerKind.EXTENSION_IN_OTHER_SCHEMA, listOf("citext"))), elsewhere)
    }

    @ParameterizedTest
    @MethodSource("imagesAndModes")
    fun `a restore with a blocker throws before anything runs`(image: String, mode: RestoreMode) {
        val path = hand("CREATE TABLE public.t (x integer);\n", ownersAndGrants = true)
        val outcome = restore(image, mode, path)
        try {
            val blocked = outcome.failure() as RestoreBlockedException
            assertEquals(listOf(BlockerKind.OWNERS_AND_GRANTS_NOT_SUPPORTED), kinds(blocked.blockers))
            assertNothingRestored(image, mode, outcome.database)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    // ---- errors ----

    private fun assertNoSecret(failure: Throwable) {
        assertNull(failure.cause)
        assertEquals(emptyList<Throwable>(), failure.suppressed.toList())
        assertFalse(everyText(failure).contains(SECRET), everyText(failure))
    }

    @ParameterizedTest
    @MethodSource("imagesAndModes")
    fun `a value error names the table, row and column and never the value`(image: String, mode: RestoreMode) {
        val body = "CREATE TABLE public.t (id integer, n integer);\n\nCOPY public.t (id, n) FROM stdin;\n1\t1\n2\t2\n3\t$SECRET\n\\.\n"
        val path = hand(body)
        val outcome = restore(image, mode, path)
        try {
            val failure = outcome.failure()
            val data = failure as RestoreDataException
            assertEquals(TableRef("public", "t"), data.table)
            assertEquals(3L, data.row)
            assertEquals("n", data.column)
            assertEquals("22P02", data.sqlState)
            assertEquals("invalid_text_representation", data.condition)
            val copyLine = PostgresDumpReader.inventory(path).copies.single().line
            assertEquals(copyLine + 3, data.fileLine)
            assertNoSecret(data)
            assertNothingRestored(image, mode, outcome.database)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a duplicate key names the constraint and a missing column list gives no column`(image: String) {
        val body = "CREATE TABLE public.t (id integer, CONSTRAINT t_pk PRIMARY KEY (id));\n\nCOPY public.t FROM stdin;\n1\n2\n2\n\\.\n"
        val outcome = restore(image, RestoreMode.EMPTY_DATABASE, hand(body))
        try {
            val data = outcome.failure() as RestoreDataException
            assertEquals("23505", data.sqlState)
            assertEquals("unique_violation", data.condition)
            assertEquals("t_pk", data.constraint)
            assertEquals(3L, data.row)
            assertNull(data.column)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("imagesAndModes")
    fun `a failing statement names its line, kind and object and keeps the driver exception as its cause`(image: String, mode: RestoreMode) {
        val body = "CREATE TABLE public.good (x integer);\nCREATE TABLE public.bad (x no_such_type);\n"
        val path = hand(body)
        val outcome = restore(image, mode, path)
        try {
            val failure = outcome.failure() as RestoreStatementException
            assertEquals(statementLine(path, TableRef("public", "bad")), failure.line)
            assertEquals("CREATE_TABLE", failure.kind)
            assertEquals("public.bad", failure.objectName)
            assertEquals("42704", failure.sqlState)
            assertTrue(failure.serverMessage!!.contains("no_such_type"), failure.serverMessage)
            assertTrue(failure.cause is SQLException, failure.cause.toString())
            assertNothingRestored(image, mode, outcome.database)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `statements run with escape processing off, so a JDBC escape reaches the server as written`(image: String) {
        val path = hand("CREATE VIEW public.v AS\nSELECT {d '2020-01-01'} AS d;\n")
        val outcome = restore(image, RestoreMode.EMPTY_DATABASE, path)
        try {
            val failure = outcome.failure() as RestoreStatementException
            assertEquals("42601", failure.sqlState)
            assertEquals("CREATE_VIEW", failure.kind)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the search path is empty during the restore, so an unqualified name outside pg_catalog does not resolve`(image: String) {
        val path = hand("CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA public;\nCREATE VIEW public.v AS\nSELECT 'a'::citext AS c;\n")
        val outcome = restore(image, RestoreMode.EMPTY_DATABASE, path)
        try {
            val failure = outcome.failure() as RestoreStatementException
            assertEquals("42704", failure.sqlState)
            assertEquals("public.v", failure.objectName)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    // ---- cancellation ----

    @ParameterizedTest
    @MethodSource("imagesAndModes")
    fun `a cancel during a COPY rolls everything back`(image: String, mode: RestoreMode) {
        val fixture = fixture(image)
        val flag = Flag()
        val recorder = Recorder(onTable = { _, index, _ -> if (index == 2) flag.on = true })
        val outcome = restore(image, mode, fixture.path, recorder, flag)
        try {
            assertTrue(outcome.failure() is RestoreCancelledException, outcome.failure().toString())
            assertEquals(2, recorder.tables.size)
            // Only the first table's rows were loaded: the second COPY stopped at its first read.
            assertEquals(10_000L, recorder.rows)
            assertNothingRestored(image, mode, outcome.database)
            assertNoCancelThread()
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("imagesAndModes")
    fun `a cancel between statements rolls everything back`(image: String, mode: RestoreMode) {
        val fixture = fixture(image)
        val flag = Flag()
        val recorder = Recorder(onStatement = { kind, _ -> if (kind == "CREATE_TABLE") flag.on = true })
        val outcome = restore(image, mode, fixture.path, recorder, flag)
        try {
            assertTrue(outcome.failure() is RestoreCancelledException, outcome.failure().toString())
            assertEquals(1, recorder.statements.count { it.first == "CREATE_TABLE" })
            assertNothingRestored(image, mode, outcome.database)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    /**
     * Holds `BEGIN; CREATE EXTENSION citext` open in a second session of [database], so that the restore's own
     * `CREATE EXTENSION IF NOT EXISTS citext` waits on it. A helper thread polls `pg_stat_activity` until that backend
     * waits on a lock, cancels, waits until the statement stopped waiting and rolls the second session back.
     */
    private class LockWaiter(private val image: String, private val cancel: Flag) : AutoCloseable {
        @Volatile
        var failure: String? = null

        @Volatile
        var sawWait = false

        @Volatile
        private var stop = false
        private var session: Connection? = null
        private var thread: Thread? = null

        fun start(database: String) {
            val second = PostgresServers.connect(image, database)
            session = second
            second.autoCommit = false
            second.createStatement().use { it.execute("CREATE EXTENSION citext") }
            thread = Thread({ poll(database, second) }, "rowcrane-test-lock-waiter").apply {
                isDaemon = true
                start()
            }
        }

        private fun poll(database: String, second: Connection) {
            try {
                PostgresServers.rawConnection(image).use { observer ->
                    val waiting = "SELECT count(*) FROM pg_stat_activity WHERE datname = '$database' AND wait_event_type = 'Lock' " +
                        "AND query LIKE 'CREATE EXTENSION IF NOT EXISTS%'"
                    fun count(): String = observer.createStatement().use { st -> st.executeQuery(waiting).use { rs -> rs.next(); rs.getString(1) } }
                    var deadline = System.nanoTime() + 30_000_000_000L
                    while (count() == "0") {
                        check(!stop && System.nanoTime() < deadline) { "the restore never waited on a lock" }
                        Thread.sleep(20)
                    }
                    sawWait = true
                    cancel.on = true
                    deadline = System.nanoTime() + 30_000_000_000L
                    while (count() != "0") {
                        check(System.nanoTime() < deadline) { "the waiting statement was never cancelled" }
                        Thread.sleep(20)
                    }
                }
            } catch (t: Throwable) {
                failure = t.toString()
                cancel.on = true
            } finally {
                runCatching { second.rollback() }
                runCatching { second.close() }
            }
        }

        override fun close() {
            stop = true
            thread?.join()
            runCatching { session?.rollback() }
            runCatching { session?.close() }
        }
    }

    @ParameterizedTest
    @MethodSource("imagesAndModes")
    fun `a cancel during a statement that waits on a lock rolls everything back`(image: String, mode: RestoreMode) {
        val path = hand("CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA public;\nCREATE TABLE public.t (x integer);\n")
        val flag = Flag()
        val waiter = LockWaiter(image, flag)
        val outcome = waiter.use { restore(image, mode, path, Recorder(), flag, prepare = { waiter.start(it) }) }
        try {
            assertNull(waiter.failure)
            assertTrue(waiter.sawWait)
            assertTrue(outcome.failure() is RestoreCancelledException, outcome.failure().toString())
            assertNothingRestored(image, mode, outcome.database)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("oldestAndNewest")
    fun `a lock that is not freed within the lock timeout gives a lock timeout error`(image: String) {
        val path = hand("CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA public;\n")
        val flag = Flag()
        val database = PostgresServers.emptyDatabase(image)
        val second = PostgresServers.connect(image, database)
        try {
            second.autoCommit = false
            second.createStatement().use { it.execute("CREATE EXTENSION citext") }
            val started = System.nanoTime()
            val inventory = PostgresDumpReader.inventory(path)
            val failure = assertThrows(RestoreLockTimeoutException::class.java) {
                PostgresServers.connect(image, database).use {
                    PostgresRestore.intoEmptyDatabase(it, path, inventory, Recorder(), flag, DECIDER, Clock.systemUTC())
                }
            }
            assertTrue(System.nanoTime() - started >= 9_000_000_000L, "the lock timeout is 10 s")
            assertNoSecret(failure)
        } finally {
            runCatching { second.rollback() }
            second.close()
            cleanup(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a drop of the new database that fails sets leftOverDatabase`(image: String) {
        val fixture = fixture(image)
        val flag = Flag()
        val name = newName()
        var holder: Connection? = null
        val recorder = Recorder(onPhase = { phase ->
            if (phase == "data") {
                holder = PostgresServers.connect(image, name)
                flag.on = true
            }
        })
        try {
            val failure = runCatching {
                PostgresServers.rawConnection(image).use { server ->
                    PostgresRestore.intoNewDatabase(
                        server, name, { PostgresServers.connect(image, it) }, fixture.path, fixture.inventory,
                        recorder, flag, DECIDER, Clock.systemUTC(),
                    )
                }
            }.exceptionOrNull()
            val cancelled = failure as RestoreCancelledException
            assertEquals(name, cancelled.leftOverDatabase)
            assertEquals(1, cancelled.suppressed.size)
            assertTrue(cancelled.suppressed[0] is SQLException)
            assertTrue(databaseExists(image, name))
        } finally {
            holder?.close()
            cleanup(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a failing open that is not a restore exception and a drop that fails give a statement failure with leftOverDatabase`(image: String) {
        val path = hand("CREATE TABLE public.a (x integer);\n")
        val inventory = PostgresDumpReader.inventory(path)
        val name = newName()
        val boom = IllegalStateException("open failed")
        var holder: Connection? = null
        try {
            val failure = runCatching {
                PostgresServers.rawConnection(image).use { server ->
                    PostgresRestore.intoNewDatabase(
                        server, name,
                        {
                            // A second session on the new database stops the drop that follows the failure.
                            holder = PostgresServers.connect(image, it)
                            throw boom
                        },
                        path, inventory, Recorder(), never, DECIDER, Clock.systemUTC(),
                    )
                }
            }.exceptionOrNull()
            val wrapped = failure as RestoreStatementException
            assertEquals("NEW_DATABASE", wrapped.kind)
            assertEquals(name, wrapped.objectName)
            assertNull(wrapped.sqlState)
            assertEquals(name, wrapped.leftOverDatabase)
            assertSame(boom, wrapped.cause)
            assertEquals(1, wrapped.suppressed.size)
            assertTrue(wrapped.suppressed[0] is SQLException)
            assertTrue(databaseExists(image, name))
        } finally {
            holder?.close()
            cleanup(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an Error from open is thrown as it is after the new database is dropped`(image: String) {
        val path = hand("CREATE TABLE public.a (x integer);\n")
        val inventory = PostgresDumpReader.inventory(path)
        val name = newName()
        val boom = StackOverflowError("open failed")
        try {
            val failure = runCatching {
                PostgresServers.rawConnection(image).use { server ->
                    PostgresRestore.intoNewDatabase(
                        server, name, { throw boom }, path, inventory, Recorder(), CancelToken.never, DECIDER, Clock.systemUTC(),
                    )
                }
            }.exceptionOrNull()
            assertSame(boom, failure)
            assertFalse(databaseExists(image, name))
        } finally {
            cleanup(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an Error from open and a drop that fails is thrown as it is with the drop failure suppressed`(image: String) {
        val path = hand("CREATE TABLE public.a (x integer);\n")
        val inventory = PostgresDumpReader.inventory(path)
        val name = newName()
        val boom = StackOverflowError("open failed")
        var holder: Connection? = null
        try {
            val failure = runCatching {
                PostgresServers.rawConnection(image).use { server ->
                    PostgresRestore.intoNewDatabase(
                        server, name,
                        {
                            // A second session on the new database stops the drop that follows the failure.
                            holder = PostgresServers.connect(image, it)
                            throw boom
                        },
                        path, inventory, Recorder(), CancelToken.never, DECIDER, Clock.systemUTC(),
                    )
                }
            }.exceptionOrNull()
            assertSame(boom, failure)
            assertEquals(1, boom.suppressed.size)
            assertTrue(boom.suppressed[0] is SQLException)
            assertTrue(databaseExists(image, name))
        } finally {
            holder?.close()
            cleanup(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `each phase is announced once, in order, however the statements are arranged`(image: String) {
        val body = "CREATE TABLE public.a (x integer);\nCREATE INDEX i ON public.a (x);\nCREATE TABLE public.b (x integer);\n" +
            "CREATE INDEX j ON public.b (x);\n"
        val recorder = Recorder()
        val outcome = restore(image, RestoreMode.EMPTY_DATABASE, hand(body), recorder)
        try {
            outcome.value()
            assertEquals(listOf("checks", "structure", "constraints"), recorder.phases)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a database dropped after a failure leaves no leftOverDatabase`(image: String) {
        val body = "CREATE TABLE public.bad (x no_such_type);\n"
        val outcome = restore(image, RestoreMode.NEW_DATABASE, hand(body))
        try {
            val failure = outcome.failure() as RestoreStatementException
            assertNull(failure.leftOverDatabase)
            assertEquals(0, failure.suppressed.size)
            assertFalse(databaseExists(image, outcome.database))
        } finally {
            cleanup(image, outcome.database)
        }
    }

    // ---- follow-ups: blockers, error content, connection state ----

    /** A connection that records the calls to it and can fail on `close`, which still closes [real]. */
    private class Spy(private val real: Connection, private val failOnClose: Boolean = false) {
        val calls = ArrayList<String>()

        val connection: Connection = Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            calls.add(method.name)
            try {
                val result = method.invoke(real, *(args ?: emptyArray()))
                if (method.name == "close" && failOnClose) throw SQLException("close failed")
                result
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Connection

        /** The calls that send a statement to the server. */
        fun statements(): List<String> = calls.filter { it == "createStatement" || it == "prepareStatement" || it == "prepareCall" }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump with two blockers returns both`(image: String) {
        val path = hand(
            "CREATE EXTENSION IF NOT EXISTS no_such_extension WITH SCHEMA public;\nCREATE TABLE public.t (x integer);\n",
            ownersAndGrants = true,
        )
        val expected = listOf(
            RestoreBlocker(BlockerKind.OWNERS_AND_GRANTS_NOT_SUPPORTED, emptyList()),
            RestoreBlocker(BlockerKind.EXTENSION_UNAVAILABLE, listOf("no_such_extension")),
        )
        assertEquals(expected, blockersOf(image, RestoreMode.EMPTY_DATABASE, path))
        assertEquals(expected, blockersOf(image, RestoreMode.NEW_DATABASE, path, name = newName()))
    }

    @ParameterizedTest
    @MethodSource("imagesAndModes")
    fun `a duplicate value under a unique index of the post-data names the index and never the value`(image: String, mode: RestoreMode) {
        val body = "CREATE TABLE public.t (id integer, v text);\n\nCOPY public.t (id, v) FROM stdin;\n1\t$SECRET\n2\t$SECRET\n\\.\n\n" +
            "CREATE UNIQUE INDEX t_v_key ON public.t USING btree (v);\n"
        val outcome = restore(image, mode, hand(body))
        try {
            val failure = outcome.failure() as RestoreStatementException
            assertEquals("CREATE_INDEX", failure.kind)
            assertEquals("23505", failure.sqlState)
            assertEquals("unique_violation", failure.condition)
            assertEquals("t_v_key", failure.constraint)
            assertNull(failure.serverMessage)
            assertNoSecret(failure)
            assertNothingRestored(image, mode, outcome.database)
        } finally {
            cleanup(image, outcome.database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a read-only target is a blocker and its read-only flag is not changed`(image: String) {
        val path = hand("CREATE TABLE public.t (x integer);\n")
        val inventory = PostgresDumpReader.inventory(path)
        val database = PostgresServers.emptyDatabase(image)
        try {
            PostgresServers.connect(image, database).use { c ->
                c.isReadOnly = true
                assertEquals(
                    listOf(RestoreBlocker(BlockerKind.TARGET_READ_ONLY, emptyList())),
                    PostgresRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory),
                )
                val blocked = assertThrows(RestoreBlockedException::class.java) {
                    PostgresRestore.intoEmptyDatabase(c, path, inventory, Recorder(), never, DECIDER, Clock.systemUTC())
                }
                assertEquals(listOf(BlockerKind.TARGET_READ_ONLY), kinds(blocked.blockers))
                assertTrue(c.isReadOnly)
                assertTrue(c.autoCommit)
            }
            assertNothingRestored(image, RestoreMode.EMPTY_DATABASE, database)
        } finally {
            cleanup(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a read-only connection opened for a new database drops it before any statement`(image: String) {
        val path = hand("CREATE TABLE public.t (x integer);\n")
        val inventory = PostgresDumpReader.inventory(path)
        val name = newName()
        var spy: Spy? = null
        try {
            val blocked = assertThrows(RestoreBlockedException::class.java) {
                PostgresServers.rawConnection(image).use { server ->
                    PostgresRestore.intoNewDatabase(
                        server, name,
                        { database -> Spy(PostgresServers.connect(image, database).also { it.isReadOnly = true }).also { spy = it }.connection },
                        path, inventory, Recorder(), never, DECIDER, Clock.systemUTC(),
                    )
                }
            }
            assertEquals(listOf(RestoreBlocker(BlockerKind.TARGET_READ_ONLY, emptyList())), blocked.blockers)
            assertEquals(emptyList<String>(), spy!!.statements())
            assertTrue(spy.calls.contains("close"))
            assertNull(blocked.leftOverDatabase)
            assertFalse(databaseExists(image, name))
        } finally {
            cleanup(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a connection with auto-commit off is refused before any statement`(image: String) {
        val path = hand("CREATE TABLE public.t (x integer);\n")
        val inventory = PostgresDumpReader.inventory(path)
        val database = PostgresServers.emptyDatabase(image)
        val name = newName()
        try {
            val recorder = Recorder()
            val target = Spy(PostgresServers.connect(image, database))
            target.connection.autoCommit = false
            assertThrows(IllegalArgumentException::class.java) {
                PostgresRestore.intoEmptyDatabase(target.connection, path, inventory, recorder, never, DECIDER, Clock.systemUTC())
            }
            assertEquals(emptyList<String>(), target.statements())
            assertEquals(emptyList<String>(), recorder.phases)
            target.connection.close()

            val server = Spy(PostgresServers.rawConnection(image))
            server.connection.autoCommit = false
            assertThrows(IllegalArgumentException::class.java) {
                PostgresRestore.intoNewDatabase(
                    server.connection, name, { PostgresServers.connect(image, it) }, path, inventory, recorder, never, DECIDER, Clock.systemUTC(),
                )
            }
            assertEquals(emptyList<String>(), server.statements())
            assertEquals(emptyList<String>(), recorder.phases)
            server.connection.close()
            assertFalse(databaseExists(image, name))

            // The connection that open returns is checked too: the database just created is dropped.
            var opened: Spy? = null
            assertThrows(IllegalArgumentException::class.java) {
                PostgresServers.rawConnection(image).use { raw ->
                    PostgresRestore.intoNewDatabase(
                        raw, name,
                        { db -> Spy(PostgresServers.connect(image, db).also { it.autoCommit = false }).also { opened = it }.connection },
                        path, inventory, recorder, never, DECIDER, Clock.systemUTC(),
                    )
                }
            }
            assertEquals(emptyList<String>(), opened!!.statements())
            assertFalse(databaseExists(image, name))
        } finally {
            cleanup(image, database)
            cleanup(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a close that fails after the commit keeps the new database and is rethrown`(image: String) {
        val path = hand("CREATE TABLE public.t (x integer);\n\nCOPY public.t FROM stdin;\n1\n2\n\\.\n")
        val inventory = PostgresDumpReader.inventory(path)
        val name = newName()
        try {
            val failure = assertThrows(SQLException::class.java) {
                PostgresServers.rawConnection(image).use { server ->
                    PostgresRestore.intoNewDatabase(
                        server, name, { Spy(PostgresServers.connect(image, it), failOnClose = true).connection },
                        path, inventory, Recorder(), never, DECIDER, Clock.systemUTC(),
                    )
                }
            }
            assertEquals("close failed", failure.message)
            assertTrue(databaseExists(image, name))
            PostgresServers.connect(image, name).use { assertEquals("2", it.scalar("SELECT count(*) FROM public.t")) }
        } finally {
            cleanup(image, name)
        }
    }

    // ---- the error mapping, without a server ----

    @Test
    fun `the location of a COPY error is the row and the longest block column that follows column`() {
        fun location(where: String?, columns: List<String>?) = PostgresRestoreErrors.location(where, "t", columns)
        val columns = listOf("a", "b", "a: b")
        assertEquals(PostgresRestoreErrors.Location(3, "b"), location("COPY t, line 3, column b: \"abc\"", columns))
        assertEquals(PostgresRestoreErrors.Location(2, "a: b"), location("COPY t, line 2, column a: b: \"v\"", columns))
        assertEquals(PostgresRestoreErrors.Location(2, "a"), location("COPY t, line 2, column a", columns))
        assertEquals(PostgresRestoreErrors.Location(2, null), location("COPY t, line 2, column zz: \"v\"", columns))
        assertEquals(PostgresRestoreErrors.Location(2, null), location("COPY t, line 2: \"1\\t2\"", columns))
        assertEquals(PostgresRestoreErrors.Location(2, null), location("COPY t, line 2, column a: \"v\"", null))
        assertEquals(PostgresRestoreErrors.Location(12, null), location("COPY t, line 12\nPL/pgSQL function f() line 1", columns))
        assertEquals(PostgresRestoreErrors.Location(null, null), location("COPY u, line 2, column a: \"v\"", columns))
        assertEquals(PostgresRestoreErrors.Location(null, null), location("COPY t, line x", columns))
        assertEquals(PostgresRestoreErrors.Location(null, null), location(null, columns))
    }

    @Test
    fun `a data exception holds the place and the condition and nothing of the error text`() {
        val failure = SQLException("invalid input syntax for type integer: \"$SECRET\"", "22P02")
        val data = PostgresRestoreErrors.copyFailure(TableRef("public", "t"), listOf("n"), 10, failure, false) as RestoreDataException
        assertNull(data.row)
        assertEquals("22P02", data.sqlState)
        assertNoSecret(data)
        val conditions = mapOf(
            "22P02" to "invalid_text_representation", "22001" to "string_data_right_truncation", "22003" to "numeric_value_out_of_range",
            "22007" to "invalid_datetime_format", "22008" to "datetime_field_overflow", "22021" to "character_not_in_repertoire",
            "23502" to "not_null_violation", "23503" to "foreign_key_violation", "23505" to "unique_violation",
            "23514" to "check_violation", "22P04" to "bad_copy_file_format",
        )
        for ((state, name) in conditions) assertEquals(name, PostgresRestoreErrors.condition(state), state)
        assertNull(PostgresRestoreErrors.condition("42P01"))
        assertNull(PostgresRestoreErrors.condition(null))
        val located = PostgresRestoreErrors.dataException(TableRef("a", "t"), listOf("n"), 10, "23505", "COPY t, line 4, column n: \"x\"", "t_pk")
        assertEquals(4L, located.row)
        assertEquals(14L, located.fileLine)
        assertEquals("t_pk", located.constraint)
    }

    @Test
    fun `cancel and lock timeout take precedence over a data or statement error`() {
        val table = TableRef("public", "t")
        val statement = DumpStatement(StatementKind.CREATE_TABLE, "CREATE TABLE public.t (x integer)", 7, table, null, null, null, null, null)
        val canceled = SQLException("canceling statement due to user request", "57014")
        assertTrue(PostgresRestoreErrors.copyFailure(table, null, 1, canceled, true) is RestoreCancelledException)
        assertTrue(PostgresRestoreErrors.copyFailure(table, null, 1, canceled, false) is RestoreDataException)
        assertTrue(PostgresRestoreErrors.statementFailure(statement, canceled, true) is RestoreCancelledException)
        val statementError = PostgresRestoreErrors.statementFailure(statement, canceled, false) as RestoreStatementException
        assertEquals(7L, statementError.line)
        assertSame(canceled, statementError.cause)
        val timeout = SQLException("canceling statement due to lock timeout", "55P03")
        assertEquals(listOf(table), (PostgresRestoreErrors.statementFailure(statement, timeout, false) as RestoreLockTimeoutException).tables)
        assertEquals(listOf(table), (PostgresRestoreErrors.copyFailure(table, null, 1, timeout, false) as RestoreLockTimeoutException).tables)
        assertNotNull(RestoreCommitUncertainException())
    }

    @Test
    fun `a statement of SQLState class 22 or 23 keeps the state, the condition and no server text or driver exception`() {
        val statement = DumpStatement(StatementKind.CREATE_INDEX, "CREATE UNIQUE INDEX i ON public.t (v)", 9, TableRef("public", "t"), null, null, null, null, null)
        for (state in listOf("22P02", "23505", "23503")) {
            val failure = SQLException("Key (v)=($SECRET) is duplicated", state)
            failure.addSuppressed(SQLException("also $SECRET"))
            val exception = PostgresRestoreErrors.statementFailure(statement, failure, false) as RestoreStatementException
            assertEquals(state, exception.sqlState, state)
            assertEquals(PostgresRestoreErrors.condition(state), exception.condition, state)
            assertNull(exception.serverMessage, state)
            assertNoSecret(exception)
        }
        // Another class keeps the driver exception as its cause.
        val other = SQLException("relation \"x\" does not exist", "42P01")
        val kept = PostgresRestoreErrors.statementFailure(statement, other, false) as RestoreStatementException
        assertSame(other, kept.cause)
        assertNull(kept.condition)
        assertNull(kept.constraint)
    }

    @Test
    fun `a CREATE DATABASE that fails with 42P04 is a DATABASE_EXISTS blocker and any other failure is passed on`() {
        val exists = PostgresRestoreErrors.createDatabaseFailure("target", SQLException("database \"target\" already exists", "42P04"))
        assertEquals(listOf(RestoreBlocker(BlockerKind.DATABASE_EXISTS, listOf("target"))), (exists as RestoreBlockedException).blockers)
        val other = SQLException("permission denied to create database", "42501")
        assertSame(other, PostgresRestoreErrors.createDatabaseFailure("target", other))
    }

    private fun assertSame(expected: Any?, actual: Any?) = org.junit.jupiter.api.Assertions.assertSame(expected, actual)
}
