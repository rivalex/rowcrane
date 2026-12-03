package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.OrphanForeignKey
import dev.rowcrane.engine.core.dump.RestoreAbortedException
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreResult
import dev.rowcrane.engine.postgres.PostgresServers
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Clock
import java.util.UUID
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Orphan foreign keys in the restore, on every image: a dump whose parent table has no data, restored with each choice.
 */
class PostgresRestoreOrphanTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        private val CHILD = TableRef("app", "child")
        private val PARENT = TableRef("app", "parent")

        private const val SECRET = "SECRET-VALUE-42"

        private val EQ = OrphanQueries.Operator("pg_catalog", "=")

        /** `app.parent` is dumped without its rows, so every child row with a parent id is an orphan. */
        private val ONE_COLUMN = """
            CREATE SCHEMA app;
            CREATE TABLE app.parent (id integer PRIMARY KEY);
            CREATE TABLE app.child (
                id integer PRIMARY KEY,
                parent_id integer,
                note text,
                CONSTRAINT child_parent_fk FOREIGN KEY (parent_id) REFERENCES app.parent (id)
            );
            INSERT INTO app.parent VALUES (1), (2), (3);
            INSERT INTO app.child VALUES (1, 1, '$SECRET'), (2, 2, 'b'), (3, 3, 'c'), (4, NULL, 'd');
        """.trimIndent()

        private val TWO_COLUMNS = """
            CREATE SCHEMA app;
            CREATE TABLE app.parent (a integer, b integer, PRIMARY KEY (a, b));
            CREATE TABLE app.child (
                id integer PRIMARY KEY,
                a integer,
                b integer,
                CONSTRAINT child_parent_fk FOREIGN KEY (a, b) REFERENCES app.parent (a, b)
            );
            INSERT INTO app.parent VALUES (1, 1), (7, 7), (8, 8);
            INSERT INTO app.child VALUES (1, 1, 1), (2, 1, NULL), (3, NULL, NULL), (4, NULL, 2), (5, 7, 7), (6, 8, 8);
        """.trimIndent()
    }

    @TempDir
    lateinit var dir: Path

    private var counter = 0

    private object NoRestoreProgress : RestoreProgress {
        override fun phase(name: String) {}
        override fun statement(kind: String, objectName: String?) {}
        override fun table(name: String, index: Int, total: Int) {}
        override fun rows(count: Long) {}
        override fun read(compressedBytes: Long, totalCompressedBytes: Long) {}
    }

    private val never = object : CancelToken {
        override val cancelled: Boolean = false
    }

    private class Flag : CancelToken {
        @Volatile
        var on = false
        override val cancelled: Boolean get() = on
    }

    private fun Connection.scalar(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    private fun everyText(failure: Throwable): String {
        val out = StringWriter()
        failure.printStackTrace(PrintWriter(out))
        return failure.toString() + "\n" + failure.message + "\n" + out
    }

    /** A dump of [sql] with the data of [excluded] left out. */
    private fun dumpOf(image: String, sql: String, excluded: Set<TableRef>): Path {
        val source = DumpTestSupport.database(image, sql)
        try {
            val file = dir.resolve("orphan${counter++}.sql.gz")
            PostgresDumpFidelityTest.dumpTo(image, source, DumpOptions(DumpContent.STRUCTURE_AND_DATA, null, excluded), file)
            return file
        } finally {
            PostgresServers.dropDatabase(image, source)
        }
    }

    /** A decider that records what it was asked and answers [choice] for every key. */
    private class Asked(private val choice: OrphanChoice?) : OrphanDecider {
        val calls = ArrayList<List<OrphanForeignKey>>()

        override fun decide(orphans: List<OrphanForeignKey>): Map<OrphanForeignKey, OrphanChoice> {
            calls.add(orphans)
            return if (choice == null) emptyMap() else orphans.associateWith { choice }
        }
    }

    private val noOrphans = OrphanDecider { throw AssertionError("the decider must not be asked") }

    /** Restores [file] into a new empty database; returns its name and the outcome. */
    private fun restoreInto(image: String, file: Path, decider: OrphanDecider, cancel: CancelToken = never): Pair<String, Result<RestoreResult>> {
        val database = PostgresServers.emptyDatabase(image)
        val inventory = PostgresDumpReader.inventory(file)
        val result = runCatching {
            PostgresServers.connect(image, database).use {
                PostgresRestore.intoEmptyDatabase(it, file, inventory, NoRestoreProgress, cancel, decider, Clock.systemUTC())
            }
        }
        return database to result
    }

    private fun <T> inTarget(image: String, database: String, action: (Connection) -> T): T =
        PostgresServers.connect(image, database).use(action)

    // ---- the choices ----

    @ParameterizedTest
    @MethodSource("images")
    fun `the decider receives one key with the number of child rows without a parent`(image: String) {
        val file = dumpOf(image, ONE_COLUMN, setOf(PARENT))
        val asked = Asked(OrphanChoice.NOT_VALID)
        val (database, result) = restoreInto(image, file, asked)
        try {
            result.getOrThrow()
            assertEquals(1, asked.calls.size)
            assertEquals(listOf(OrphanForeignKey("child_parent_fk", CHILD, PARENT, 3)), asked.calls.single())
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `DELETE_ROWS deletes the orphan rows and validates the key`(image: String) {
        val file = dumpOf(image, ONE_COLUMN, setOf(PARENT))
        val (database, result) = restoreInto(image, file, Asked(OrphanChoice.DELETE_ROWS))
        try {
            val outcome = result.getOrThrow().orphans.single()
            assertEquals(OrphanChoice.DELETE_ROWS, outcome.choice)
            assertEquals(3L, outcome.deletedRows)
            assertEquals(3L, outcome.key.orphanRows)
            inTarget(image, database) { c ->
                // The row without a parent id is not an orphan and stays.
                assertEquals("1", c.scalar("SELECT count(*) FROM app.child"))
                assertEquals("4", c.scalar("SELECT id FROM app.child"))
                assertEquals("t", c.scalar("SELECT convalidated FROM pg_constraint WHERE conname = 'child_parent_fk'"))
            }
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `SKIP_FOREIGN_KEY drops the key and keeps the rows`(image: String) {
        val file = dumpOf(image, ONE_COLUMN, setOf(PARENT))
        val (database, result) = restoreInto(image, file, Asked(OrphanChoice.SKIP_FOREIGN_KEY))
        try {
            val outcome = result.getOrThrow().orphans.single()
            assertEquals(OrphanChoice.SKIP_FOREIGN_KEY, outcome.choice)
            assertEquals(0L, outcome.deletedRows)
            inTarget(image, database) { c ->
                assertEquals("0", c.scalar("SELECT count(*) FROM pg_constraint WHERE conname = 'child_parent_fk'"))
                assertEquals("4", c.scalar("SELECT count(*) FROM app.child"))
            }
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `NOT_VALID keeps the key not validated and the rows`(image: String) {
        val file = dumpOf(image, ONE_COLUMN, setOf(PARENT))
        val (database, result) = restoreInto(image, file, Asked(OrphanChoice.NOT_VALID))
        try {
            val outcome = result.getOrThrow().orphans.single()
            assertEquals(OrphanChoice.NOT_VALID, outcome.choice)
            assertEquals(0L, outcome.deletedRows)
            inTarget(image, database) { c ->
                assertEquals("f", c.scalar("SELECT convalidated FROM pg_constraint WHERE conname = 'child_parent_fk'"))
                assertEquals("4", c.scalar("SELECT count(*) FROM app.child"))
            }
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `ABORT rolls everything back`(image: String) {
        val file = dumpOf(image, ONE_COLUMN, setOf(PARENT))
        val (database, result) = restoreInto(image, file, Asked(OrphanChoice.ABORT))
        try {
            val failure = result.exceptionOrNull()
            assertTrue(failure is RestoreAbortedException, "expected RestoreAbortedException, got $failure")
            assertFalse(everyText(failure!!).contains(SECRET))
            assertNothingLeft(image, database)
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a key the decider gave no choice for aborts the restore`(image: String) {
        val file = dumpOf(image, ONE_COLUMN, setOf(PARENT))
        val (database, result) = restoreInto(image, file, Asked(null))
        try {
            assertTrue(result.exceptionOrNull() is RestoreAbortedException, "got ${result.exceptionOrNull()}")
            assertNothingLeft(image, database)
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an abort in a new database drops the database`(image: String) {
        val file = dumpOf(image, ONE_COLUMN, setOf(PARENT))
        val inventory = PostgresDumpReader.inventory(file)
        val name = "t_" + UUID.randomUUID().toString().replace("-", "")
        val failure = runCatching {
            PostgresServers.rawConnection(image).use { server ->
                PostgresRestore.intoNewDatabase(
                    server, name, { PostgresServers.connect(image, it) }, file, inventory, NoRestoreProgress, never,
                    Asked(OrphanChoice.ABORT), Clock.systemUTC(),
                )
            }
        }.exceptionOrNull()
        assertTrue(failure is RestoreAbortedException, "got $failure")
        PostgresServers.rawConnection(image).use {
            assertEquals("0", it.scalar("SELECT count(*) FROM pg_database WHERE datname = '$name'"))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel while the decider answers rolls back`(image: String) {
        val file = dumpOf(image, ONE_COLUMN, setOf(PARENT))
        val flag = Flag()
        val decider = OrphanDecider { orphans ->
            flag.on = true
            orphans.associateWith { OrphanChoice.DELETE_ROWS }
        }
        val (database, result) = restoreInto(image, file, decider, flag)
        try {
            assertTrue(result.exceptionOrNull() is RestoreCancelledException, "got ${result.exceptionOrNull()}")
            assertNothingLeft(image, database)
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    private fun assertNothingLeft(image: String, database: String) {
        inTarget(image, database) { c ->
            assertEquals("0", c.scalar("SELECT count(*) FROM pg_namespace WHERE nspname = 'app'"))
        }
    }

    // ---- counting ----

    @ParameterizedTest
    @MethodSource("images")
    fun `a two column key counts only the rows with no null key column`(image: String) {
        val file = dumpOf(image, TWO_COLUMNS, setOf(PARENT))
        val asked = Asked(OrphanChoice.DELETE_ROWS)
        val (database, result) = restoreInto(image, file, asked)
        try {
            val outcome = result.getOrThrow().orphans.single()
            // Rows 1, 5 and 6 have both columns set and the parent holds no rows; rows 2, 3 and 4 hold a null.
            assertEquals(3L, asked.calls.single().single().orphanRows)
            assertEquals(3L, outcome.deletedRows)
            inTarget(image, database) { c ->
                assertEquals("2,3,4", c.scalar("SELECT string_agg(id::text, ',' ORDER BY id) FROM app.child"))
                assertEquals("t", c.scalar("SELECT convalidated FROM pg_constraint WHERE conname = 'child_parent_fk'"))
            }
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the key columns pair up in key order, not in table column order`(image: String) {
        val source = """
            CREATE SCHEMA app;
            CREATE TABLE app.parent (x integer, y integer, PRIMARY KEY (x, y));
            CREATE TABLE app.child (
                id integer PRIMARY KEY,
                a integer,
                b integer,
                CONSTRAINT child_parent_fk FOREIGN KEY (b, a) REFERENCES app.parent (x, y)
            );
            INSERT INTO app.parent VALUES (1, 2), (3, 4);
            INSERT INTO app.child VALUES (1, 2, 1), (2, 4, 3);
        """.trimIndent()
        // The parent row (3, 4) is cut out of the dump file, so the second child row alone is an orphan.
        val whole = dumpOf(image, source, emptySet())
        val text = PostgresDumpFidelityTest.gunzip(whole)
        assertTrue(text.contains("\n3\t4\n"))
        val file = dir.resolve("cut${counter++}.sql.gz")
        GZIPOutputStream(Files.newOutputStream(file)).use { it.write(text.replace("\n3\t4\n", "\n").toByteArray(Charsets.UTF_8)) }
        val asked = Asked(OrphanChoice.DELETE_ROWS)
        val (database, result) = restoreInto(image, file, asked)
        try {
            val outcome = result.getOrThrow().orphans.single()
            assertEquals(1L, outcome.key.orphanRows)
            assertEquals(1L, outcome.deletedRows)
            inTarget(image, database) { c ->
                assertEquals("1", c.scalar("SELECT id FROM app.child"))
                assertEquals("t", c.scalar("SELECT convalidated FROM pg_constraint WHERE conname = 'child_parent_fk'"))
            }
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the key compares with its own operator, so citext values match without regard to case`(image: String) {
        val source = """
            CREATE EXTENSION citext;
            CREATE SCHEMA app;
            CREATE TABLE app.parent (id citext PRIMARY KEY);
            CREATE TABLE app.child (
                id integer PRIMARY KEY,
                pid citext,
                CONSTRAINT child_parent_fk FOREIGN KEY (pid) REFERENCES app.parent (id)
            );
            INSERT INTO app.parent VALUES ('abc'), ('zzz');
            INSERT INTO app.child VALUES (1, 'ABC'), (2, 'zzz');
        """.trimIndent()
        // The parent row 'zzz' is cut out of the dump file, so only the child row 'zzz' is an orphan.
        val text = PostgresDumpFidelityTest.gunzip(dumpOf(image, source, emptySet()))
        assertTrue(text.contains("\nzzz\n"))
        val file = dir.resolve("citext${counter++}.sql.gz")
        GZIPOutputStream(Files.newOutputStream(file)).use { it.write(text.replace("\nzzz\n", "\n").toByteArray(Charsets.UTF_8)) }
        val asked = Asked(OrphanChoice.DELETE_ROWS)
        val (database, result) = restoreInto(image, file, asked)
        try {
            val outcome = result.getOrThrow().orphans.single()
            assertEquals(1L, outcome.key.orphanRows)
            assertEquals(1L, outcome.deletedRows)
            inTarget(image, database) { c ->
                assertEquals("ABC", c.scalar("SELECT pid::text FROM app.child"))
                assertEquals("t", c.scalar("SELECT convalidated FROM pg_constraint WHERE conname = 'child_parent_fk'"))
            }
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a foreign key statement that ends in a line comment is still added not valid`(image: String) {
        val whole = dumpOf(image, ONE_COLUMN, setOf(PARENT))
        val text = PostgresDumpFidelityTest.gunzip(whole)
        val pattern = Regex("(REFERENCES [^\\n;]*)\\n?;")
        assertTrue(pattern.containsMatchIn(text))
        val file = dir.resolve("comment${counter++}.sql.gz")
        GZIPOutputStream(Files.newOutputStream(file)).use { it.write(text.replace(pattern, "$1 -- note\n;").toByteArray(Charsets.UTF_8)) }
        assertTrue(PostgresDumpFidelityTest.gunzip(file).contains(" -- note\n;"))
        val asked = Asked(OrphanChoice.NOT_VALID)
        val (database, result) = restoreInto(image, file, asked)
        try {
            val failure = result.exceptionOrNull()
            if (failure != null) assertFalse(everyText(failure).contains(SECRET), "a value is in the exception chain")
            result.getOrThrow()
            assertEquals(1, asked.calls.size)
            assertEquals(3L, asked.calls.single().single().orphanRows)
            inTarget(image, database) { c ->
                assertEquals("f", c.scalar("SELECT convalidated FROM pg_constraint WHERE conname = 'child_parent_fk'"))
            }
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump without orphans never asks the decider and keeps a valid key`(image: String) {
        val file = dumpOf(image, ONE_COLUMN, emptySet())
        val (database, result) = restoreInto(image, file, noOrphans)
        try {
            val restored = result.getOrThrow()
            assertTrue(restored.orphans.isEmpty())
            inTarget(image, database) { c ->
                assertEquals("t", c.scalar("SELECT convalidated FROM pg_constraint WHERE conname = 'child_parent_fk'"))
                assertEquals("4", c.scalar("SELECT count(*) FROM app.child"))
            }
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the queries of a match full key count a partly null key too, and the delete removes the same rows`(image: String) {
        val database = DumpTestSupport.database(
            image,
            """
            CREATE TABLE parent (a integer, b integer, PRIMARY KEY (a, b));
            CREATE TABLE child (id integer PRIMARY KEY, a integer, b integer);
            INSERT INTO parent VALUES (1, 1);
            INSERT INTO child VALUES (1, 1, 1), (2, 1, NULL), (3, NULL, NULL), (4, NULL, 2), (5, 7, 7);
            """.trimIndent(),
        )
        try {
            inTarget(image, database) { c ->
                val child = TableRef("public", "child")
                val parent = TableRef("public", "parent")
                val simple = c.scalar(OrphanQueries.count(child, parent, listOf("a", "b"), listOf("a", "b"), listOf(EQ, EQ), OrphanQueries.MATCH_SIMPLE))
                val full = c.scalar(OrphanQueries.count(child, parent, listOf("a", "b"), listOf("a", "b"), listOf(EQ, EQ), OrphanQueries.MATCH_FULL))
                assertEquals("1", simple)
                assertEquals("3", full)
                c.createStatement().use {
                    assertEquals(3, it.executeUpdate(OrphanQueries.delete(child, parent, listOf("a", "b"), listOf("a", "b"), listOf(EQ, EQ), OrphanQueries.MATCH_FULL)))
                }
                assertEquals("1,3", c.scalar("SELECT string_agg(id::text, ',' ORDER BY id) FROM child"))
            }
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }
}
