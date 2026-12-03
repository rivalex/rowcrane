package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.RestoreFormatException
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreResult
import dev.rowcrane.engine.core.dump.RestoreStatementException
import dev.rowcrane.engine.postgres.PostgresServers
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Clock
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
 * Guards of the restore run that do not trust the inventory alone: a key towards a table the run did not create, a
 * dump table on a name the target uses for another relation, a saved key hidden by a constraint of another kind, a
 * backup that cannot be written, and the comment of a schema that existed before a replace.
 */
class PostgresRestoreGuardsTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        /** `app.c` points at `ext.p`; a dump of `app.c` alone keeps that key as an outside key. */
        private const val SOURCE = """
            CREATE SCHEMA ext;
            CREATE TABLE ext.p (id int PRIMARY KEY);
            INSERT INTO ext.p VALUES (1), (2);
            CREATE SCHEMA app;
            COMMENT ON SCHEMA app IS 'source comment';
            CREATE TABLE app.c (id int PRIMARY KEY, pid int CONSTRAINT c_pid_fkey REFERENCES ext.p (id));
            INSERT INTO app.c VALUES (1, 1), (2, 2);
        """

        private val C = TableRef("app", "c")
        private val NEVER = object : CancelToken {
            override val cancelled: Boolean = false
        }
        private val QUIET = object : RestoreProgress {
            override fun phase(name: String) {}
            override fun statement(kind: String, objectName: String?) {}
            override fun table(name: String, index: Int, total: Int) {}
            override fun rows(count: Long) {}
            override fun read(compressedBytes: Long, totalCompressedBytes: Long) {}
        }
        private val NO_ORPHANS = OrphanDecider { error("no orphan expected: $it") }
    }

    @TempDir
    lateinit var dir: Path

    private fun Connection.scalar(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null } }

    private fun dumpOfC(image: String, sql: String, name: String): Path {
        val source = DumpTestSupport.database(image, sql)
        try {
            val file = dir.resolve(name)
            PostgresDumpFidelityTest.dumpTo(image, source, DumpOptions(DumpContent.STRUCTURE_AND_DATA, setOf(C), emptySet(), true), file)
            return file
        } finally {
            DumpTestSupport.drop(image, source)
        }
    }

    private fun replace(image: String, database: String, file: Path, inventory: PostgresDumpInventory, backup: Path): RestoreResult =
        PostgresServers.connect(image, database).use {
            PostgresRestore.replaceTables(it, database, file, inventory, backup, "test", QUIET, NEVER, NO_ORPHANS, Clock.systemUTC())
        }

    private fun keysOf(image: String, database: String): String? =
        PostgresServers.connect(image, database).use {
            it.scalar("SELECT string_agg(conrelid::regclass || '.' || conname, ',' ORDER BY 1) FROM pg_constraint WHERE contype = 'f'")
        }

    @ParameterizedTest
    @MethodSource("images")
    fun `an inventory that hides an outside key is refused when the key runs in an empty database`(image: String) {
        val file = dumpOfC(image, SOURCE, "d.sql.gz")
        val honest = PostgresDumpReader.inventory(file)
        assertEquals(1, honest.outsideForeignKeys.size)
        val forged = honest.copy(outsideForeignKeys = emptyList())
        val target = DumpTestSupport.database(image, "CREATE SCHEMA ext; CREATE TABLE ext.p (id int PRIMARY KEY); INSERT INTO ext.p VALUES (1), (2);")
        try {
            val failure = assertThrows(RestoreFormatException::class.java) {
                PostgresServers.connect(image, target).use {
                    PostgresRestore.intoEmptyDatabase(it, file, forged, QUIET, NEVER, NO_ORPHANS, Clock.systemUTC())
                }
            }
            assertEquals(FormatReason.REFERENCE_OUTSIDE_DUMP, failure.reason)
            PostgresServers.connect(image, target).use {
                assertNull(it.scalar("SELECT nspname FROM pg_namespace WHERE nspname = 'app'"))
                assertEquals("0", it.scalar("SELECT count(*) FROM pg_constraint WHERE confrelid = 'ext.p'::regclass"))
            }
        } finally {
            DumpTestSupport.drop(image, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `in replace mode only the outside keys of the inventory run, and the honest inventory restores the key`(image: String) {
        val file = dumpOfC(image, SOURCE, "d.sql.gz")
        val honest = PostgresDumpReader.inventory(file)
        val target = DumpTestSupport.database(image, SOURCE)
        try {
            val before = keysOf(image, target)
            val failure = assertThrows(RestoreFormatException::class.java) {
                replace(image, target, file, honest.copy(outsideForeignKeys = emptyList()), dir.resolve("b1.sql.gz"))
            }
            assertEquals(FormatReason.REFERENCE_OUTSIDE_DUMP, failure.reason)
            assertEquals(dir.resolve("b1.sql.gz"), failure.backup)
            assertEquals(before, keysOf(image, target))
            val result = replace(image, target, file, honest, dir.resolve("b2.sql.gz"))
            assertEquals(dir.resolve("b2.sql.gz"), result.backup)
            assertEquals(before, keysOf(image, target))
            assertEquals("app.c.c_pid_fkey", before)
        } finally {
            DumpTestSupport.drop(image, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump table on a name the target uses for a view is NAME_TAKEN`(image: String) {
        val file = dumpOfC(image, SOURCE, "d.sql.gz")
        val target = DumpTestSupport.database(
            image,
            "CREATE SCHEMA ext; CREATE TABLE ext.p (id int PRIMARY KEY); CREATE SCHEMA app; CREATE VIEW app.c AS SELECT 1 AS id;",
        )
        try {
            val plan = PostgresServers.connect(image, target).use { PostgresRestore.replacePlan(it, PostgresDumpReader.inventory(file)) }
            assertEquals(listOf(C), plan.created)
            val taken = plan.blockers.filter { it.kind == BlockerKind.NAME_TAKEN }
            assertEquals(listOf("app.c"), taken.single().names)
        } finally {
            DumpTestSupport.drop(image, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a check of the dump with the name of a saved key does not hide the key, the restore stops instead`(image: String) {
        val withCheck = """
            CREATE SCHEMA ext;
            CREATE TABLE ext.p (id int PRIMARY KEY);
            INSERT INTO ext.p VALUES (1), (2);
            CREATE SCHEMA app;
            CREATE TABLE app.c (id int PRIMARY KEY, pid int, CONSTRAINT c_pid_fkey CHECK (pid > 0));
            INSERT INTO app.c VALUES (1, 1), (2, 2);
        """
        val file = dumpOfC(image, withCheck, "d.sql.gz")
        val target = DumpTestSupport.database(image, SOURCE)
        try {
            val before = keysOf(image, target)
            val failure = assertThrows(RestoreStatementException::class.java) {
                replace(image, target, file, PostgresDumpReader.inventory(file), dir.resolve("b.sql.gz"))
            }
            assertEquals("42710", failure.sqlState)
            assertEquals(before, keysOf(image, target))
            assertEquals(dir.resolve("b.sql.gz"), failure.backup)
        } finally {
            DumpTestSupport.drop(image, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a backup that cannot be written is a statement failure without a backup path and changes nothing`(image: String) {
        val file = dumpOfC(image, SOURCE, "d.sql.gz")
        val target = DumpTestSupport.database(image, SOURCE)
        try {
            val before = keysOf(image, target)
            val backup = dir.resolve("missing").resolve("b.sql.gz")
            val failure = assertThrows(RestoreStatementException::class.java) {
                replace(image, target, file, PostgresDumpReader.inventory(file), backup)
            }
            assertEquals("BACKUP", failure.kind)
            assertNull(failure.backup)
            assertNotNull(failure.cause)
            assertFalse(Files.exists(backup))
            assertEquals(before, keysOf(image, target))
            PostgresServers.connect(image, target).use { assertEquals("2", it.scalar("SELECT count(*) FROM app.c")) }
        } finally {
            DumpTestSupport.drop(image, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `replace mode keeps the comment of a schema that existed, an empty database takes the dump's`(image: String) {
        val file = dumpOfC(image, SOURCE, "d.sql.gz")
        val text = PostgresDumpFidelityTest.gunzip(file)
        assertTrue("COMMENT ON SCHEMA app IS 'source comment';" in text, text)
        val target = DumpTestSupport.database(image, SOURCE + "COMMENT ON SCHEMA app IS 'target comment';")
        val empty = DumpTestSupport.database(image, "CREATE SCHEMA ext; CREATE TABLE ext.p (id int PRIMARY KEY); INSERT INTO ext.p VALUES (1), (2);")
        try {
            replace(image, target, file, PostgresDumpReader.inventory(file), dir.resolve("b.sql.gz"))
            PostgresServers.connect(image, target).use {
                assertEquals("target comment", it.scalar("SELECT obj_description('app'::regnamespace, 'pg_namespace')"))
            }
            // A dump without the outside key (the option off) restores into the empty database with its comment.
            val plain = dir.resolve("plain.sql.gz")
            val source = DumpTestSupport.database(image, SOURCE)
            try {
                PostgresDumpFidelityTest.dumpTo(image, source, DumpOptions(DumpContent.STRUCTURE_AND_DATA, setOf(C), emptySet()), plain)
            } finally {
                DumpTestSupport.drop(image, source)
            }
            PostgresServers.connect(image, empty).use {
                PostgresRestore.intoEmptyDatabase(it, plain, PostgresDumpReader.inventory(plain), QUIET, NEVER, NO_ORPHANS, Clock.systemUTC())
            }
            PostgresServers.connect(image, empty).use {
                assertEquals("source comment", it.scalar("SELECT obj_description('app'::regnamespace, 'pg_namespace')"))
            }
        } finally {
            DumpTestSupport.drop(image, target, empty)
        }
    }
}
