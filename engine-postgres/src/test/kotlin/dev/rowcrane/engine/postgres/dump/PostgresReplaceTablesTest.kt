package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.OrphanForeignKey
import dev.rowcrane.engine.core.dump.RestoreAbortedException
import dev.rowcrane.engine.core.dump.RestoreBackupMismatchException
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreException
import dev.rowcrane.engine.core.dump.RestoreLockTimeoutException
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreResult
import dev.rowcrane.engine.core.dump.RestoreStatementException
import dev.rowcrane.engine.postgres.PostgresServers
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.time.Clock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Replace mode of the PostgreSQL restore against real servers: the dump's tables replace the same tables of a target
 * database after a verified backup, the third table is left alone, foreign keys towards kept tables survive through
 * the orphan rule, and every failure rolls the target back and names the backup.
 */
class PostgresReplaceTablesTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        /** The 10 s lock timeout makes the lock case slow: two images are enough. */
        @JvmStatic
        fun oldestAndNewest(): List<String> = listOf(PostgresServers.images.first(), PostgresServers.images.last())

        private val PARENTS = TableRef("app", "parents")
        private val CHILDREN = TableRef("app", "children")
        private const val ALL_TABLES = "app.parents, app.children, app.audit"

        /** `parents` and `children` are replaced, `audit` is kept and points at `parents`. */
        private const val BASE = """
            CREATE SCHEMA app;
            CREATE TABLE app.parents (id serial PRIMARY KEY, name text);
            CREATE TABLE app.children (
                id serial PRIMARY KEY,
                parent_id int CONSTRAINT children_parent_fkey REFERENCES app.parents (id),
                note text
            );
            CREATE TABLE app.audit (
                id serial PRIMARY KEY,
                parent_id int CONSTRAINT audit_parent_fkey REFERENCES app.parents (id),
                what text
            );
            INSERT INTO app.parents (name) SELECT 'parent ' || g FROM generate_series(1, 5) g;
            INSERT INTO app.children (parent_id, note) SELECT 1 + (g % 5), 'child ' || g FROM generate_series(1, 10) g;
            INSERT INTO app.audit (parent_id, what) SELECT 1 + (g % 5), 'audit ' || g FROM generate_series(1, 6) g;
        """

        /** Changes `parents` and `children` only; every parent id the audit rows use stays. */
        private const val MODIFIED = """
            UPDATE app.parents SET name = name || ' changed' WHERE id <= 2;
            INSERT INTO app.parents (name) VALUES ('parent new');
            DELETE FROM app.children WHERE id > 8;
            INSERT INTO app.children (parent_id, note) VALUES (3, 'child new');
        """

        /** Removes parent 5 and what uses it from the source: one audit row of the target then has no parent in the dump. */
        private const val MODIFIED_WITHOUT_PARENT_5 = """
            DELETE FROM app.audit WHERE parent_id = 5;
            DELETE FROM app.children WHERE parent_id = 5;
            DELETE FROM app.parents WHERE id = 5;
        """
    }

    @TempDir
    lateinit var dir: Path

    private class Flag : CancelToken {
        @Volatile
        var on = false
        override val cancelled: Boolean get() = on
    }

    private class Progress(private val onPhase: (String) -> Unit = {}) : RestoreProgress {
        val phases = ArrayList<String>()
        override fun phase(name: String) {
            phases.add(name)
            onPhase(name)
        }

        override fun statement(kind: String, objectName: String?) {}
        override fun table(name: String, index: Int, total: Int) {}
        override fun rows(count: Long) {}
        override fun read(compressedBytes: Long, totalCompressedBytes: Long) {}
    }

    /** What a test compares before and after a restore that must not change the target. */
    private data class Snapshot(
        val checksums: Map<String, String?>,
        val counts: Map<String, String?>,
        val keys: List<String>,
        val sequences: Map<String, String?>,
    )

    private class Dbs(val target: String, val source: String)

    private fun Connection.scalar(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    private fun tables() = ALL_TABLES.split(", ")

    private fun keys(image: String, database: String): List<String> =
        PostgresServers.connect(image, database).use { c ->
            c.createStatement().use { st ->
                st.executeQuery(
                    "SELECT conrelid::regclass || '.' || conname || ':' || convalidated FROM pg_constraint WHERE contype = 'f' ORDER BY 1",
                ).use { rs ->
                    val out = ArrayList<String>()
                    while (rs.next()) out.add(rs.getString(1))
                    out
                }
            }
        }

    private fun snapshot(image: String, database: String) = Snapshot(
        DumpTestSupport.checksums(image, database, tables()),
        DumpTestSupport.counts(image, database, tables()),
        keys(image, database),
        DumpTestSupport.sequenceValues(image, database),
    )

    /** A target built from [BASE] and a source built from [BASE] plus [modification]; both are dropped by [use]. */
    private fun databases(image: String, modification: String, action: (Dbs) -> Unit) {
        val target = DumpTestSupport.database(image, BASE)
        val source = DumpTestSupport.database(image, BASE + modification)
        try {
            action(Dbs(target, source))
        } finally {
            DumpTestSupport.drop(image, target, source)
        }
    }

    private fun dump(image: String, source: String, content: DumpContent, name: String): Path {
        val file = dir.resolve(name)
        PostgresDumpFidelityTest.dumpTo(image, source, DumpOptions(content, setOf(PARENTS, CHILDREN), emptySet()), file)
        return file
    }

    private fun backupPath(name: String = "backup.sql.gz"): Path = dir.resolve(name)

    private fun replace(
        image: String,
        target: String,
        file: Path,
        backup: Path,
        progress: RestoreProgress = Progress(),
        cancel: CancelToken = DumpTestSupport.NEVER,
        decider: OrphanDecider = OrphanDecider { emptyMap() },
    ): Result<RestoreResult> {
        val inventory = PostgresDumpReader.inventory(file)
        return runCatching {
            PostgresServers.connect(image, target).use {
                PostgresRestore.replaceTables(it, target, file, inventory, backup, "test", progress, cancel, decider, Clock.systemUTC())
            }
        }
    }

    private fun failureOf(result: Result<RestoreResult>): Throwable = result.exceptionOrNull() ?: throw AssertionError("the restore did not fail")

    private fun exec(image: String, database: String, sql: String) = DumpTestSupport.exec(image, database, sql)

    // ---- the replace ----

    @ParameterizedTest
    @MethodSource("images")
    fun `replacing two of three tables leaves the third alone and makes the two equal to the source`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val backup = backupPath()
            val before = snapshot(image, db.target)
            val result = replace(image, db.target, file, backup).getOrThrow()

            assertEquals(backup, result.backup)
            assertTrue(Files.exists(backup))
            assertEquals(2, result.tables)
            val after = snapshot(image, db.target)
            val source = snapshot(image, db.source)
            for (table in listOf("app.parents", "app.children")) {
                assertEquals(source.checksums.getValue(table), after.checksums.getValue(table), table)
                assertEquals(source.counts.getValue(table), after.counts.getValue(table), table)
            }
            assertEquals(before.checksums.getValue("app.audit"), after.checksums.getValue("app.audit"))
            assertEquals(before.counts.getValue("app.audit"), after.counts.getValue("app.audit"))
            assertEquals(source.keys, after.keys)
            assertEquals(DumpTestSupport.model(image, db.source), DumpTestSupport.model(image, db.target))
            assertEquals(source.sequences, after.sequences)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the backup file is readable by its owner only`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val backup = backupPath()
            replace(image, db.target, file, backup).getOrThrow()
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(backup))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the phases run in order and a restore of nothing replaced has no backup`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val progress = Progress()
            replace(image, db.target, file, backupPath(), progress).getOrThrow()
            assertEquals(listOf("checks", "backup", "lock"), progress.phases.take(3))

            // A target without the dump's tables: everything is created, nothing is replaced and no backup is written.
            val empty = DumpTestSupport.database(image, "CREATE SCHEMA app;")
            try {
                val second = backupPath("none.sql.gz")
                val result = replace(image, empty, file, second).getOrThrow()
                assertNull(result.backup)
                assertFalse(Files.exists(second))
                assertEquals(
                    DumpTestSupport.counts(image, db.source, listOf("app.parents", "app.children")),
                    DumpTestSupport.counts(image, empty, listOf("app.parents", "app.children")),
                )
            } finally {
                DumpTestSupport.drop(image, empty)
            }
        }
    }

    // ---- foreign keys towards a kept table ----

    private fun orphanRun(image: String, choice: OrphanChoice?, check: (Dbs, Snapshot, Result<RestoreResult>, List<OrphanForeignKey>) -> Unit) {
        databases(image, MODIFIED_WITHOUT_PARENT_5) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val before = snapshot(image, db.target)
            val asked = ArrayList<OrphanForeignKey>()
            val decider = OrphanDecider { orphans ->
                asked.addAll(orphans)
                orphans.associateWith { choice ?: OrphanChoice.ABORT }
            }
            val result = replace(image, db.target, file, backupPath(), decider = decider)
            check(db, before, result, asked)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a kept table that references a replaced table is offered its orphans without DELETE_ROWS`(image: String) {
        orphanRun(image, OrphanChoice.NOT_VALID) { _, _, result, asked ->
            result.getOrThrow()
            val key = asked.single()
            assertEquals("audit_parent_fkey", key.name)
            assertEquals(TableRef("app", "audit"), key.table)
            assertEquals(PARENTS, key.referenced)
            assertEquals(1L, key.orphanRows)
            assertEquals(setOf(OrphanChoice.SKIP_FOREIGN_KEY, OrphanChoice.NOT_VALID, OrphanChoice.ABORT), key.allowedChoices)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `SKIP_FOREIGN_KEY drops the key of the kept table and keeps its rows`(image: String) {
        orphanRun(image, OrphanChoice.SKIP_FOREIGN_KEY) { db, before, result, _ ->
            result.getOrThrow()
            val after = snapshot(image, db.target)
            assertFalse(after.keys.any { it.contains("audit_parent_fkey") }, after.keys.toString())
            assertTrue(after.keys.any { it.contains("children_parent_fkey") })
            assertEquals(before.checksums.getValue("app.audit"), after.checksums.getValue("app.audit"))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `NOT_VALID keeps the key of the kept table without validating it`(image: String) {
        orphanRun(image, OrphanChoice.NOT_VALID) { db, before, result, _ ->
            result.getOrThrow()
            val after = snapshot(image, db.target)
            assertTrue("app.audit.audit_parent_fkey:false" in after.keys, after.keys.toString())
            assertEquals(before.checksums.getValue("app.audit"), after.checksums.getValue("app.audit"))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `DELETE_ROWS on a key of a kept table aborts the restore and leaves the target unchanged`(image: String) {
        orphanRun(image, OrphanChoice.DELETE_ROWS) { db, before, result, _ ->
            assertTrue(failureOf(result) is RestoreAbortedException, failureOf(result).toString())
            assertEquals(before, snapshot(image, db.target))
            assertTrue(Files.exists((failureOf(result) as RestoreException).backup!!))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a key that was NOT_VALID comes back NOT_VALID with no orphan question`(image: String) {
        databases(image, MODIFIED) { db ->
            exec(image, db.target, "ALTER TABLE app.audit DROP CONSTRAINT audit_parent_fkey; INSERT INTO app.audit (parent_id, what) VALUES (99, 'orphan'); " +
                "ALTER TABLE app.audit ADD CONSTRAINT audit_parent_fkey FOREIGN KEY (parent_id) REFERENCES app.parents (id) NOT VALID;")
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val asked = ArrayList<OrphanForeignKey>()
            replace(image, db.target, file, backupPath(), decider = { orphans -> asked.addAll(orphans); emptyMap() }).getOrThrow()
            assertTrue(asked.isEmpty())
            assertTrue("app.audit.audit_parent_fkey:false" in keys(image, db.target), keys(image, db.target).toString())
        }
    }

    // ---- data-only dump ----

    @ParameterizedTest
    @MethodSource("images")
    fun `a data-only dump truncates and reloads, keeps the structure and every key, and sets the sequences`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.DATA, "data.sql.gz")
            val before = snapshot(image, db.target)
            val modelBefore = DumpTestSupport.model(image, db.target)
            val backup = backupPath()
            val result = replace(image, db.target, file, backup).getOrThrow()

            assertEquals(backup, result.backup)
            val after = snapshot(image, db.target)
            val source = snapshot(image, db.source)
            for (table in listOf("app.parents", "app.children")) {
                assertEquals(source.checksums.getValue(table), after.checksums.getValue(table), table)
            }
            assertEquals(before.checksums.getValue("app.audit"), after.checksums.getValue("app.audit"))
            assertEquals(before.keys, after.keys)
            assertEquals(modelBefore, DumpTestSupport.model(image, db.target))
            assertEquals(source.sequences, after.sequences)
        }
    }

    // ---- failures that roll back ----

    @ParameterizedTest
    @MethodSource("images")
    fun `a dependent view added after the plan makes the drop fail and the target stays unchanged`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val before = snapshot(image, db.target)
            val backup = backupPath()
            val progress = Progress { if (it == "lock") exec(image, db.target, "CREATE VIEW app.late_view AS SELECT id FROM app.parents") }
            val failure = failureOf(replace(image, db.target, file, backup, progress)) as RestoreStatementException

            assertEquals("2BP01", failure.sqlState)
            assertEquals("DROP_TABLE", failure.kind)
            assertEquals(backup, failure.backup)
            assertTrue(Files.exists(backup))
            assertEquals(before, snapshot(image, db.target))
            assertEquals("1", PostgresServers.connect(image, db.target).use { it.scalar("SELECT count(*) FROM pg_views WHERE viewname = 'late_view'") })
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a row added between the backup and the lock gives a mismatch and nothing else changes`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val before = snapshot(image, db.target)
            val modelBefore = DumpTestSupport.model(image, db.target)
            val backup = backupPath()
            val progress = Progress { if (it == "lock") exec(image, db.target, "INSERT INTO app.parents (name) VALUES ('late')") }
            val failure = failureOf(replace(image, db.target, file, backup, progress)) as RestoreBackupMismatchException

            assertEquals(PARENTS, failure.table)
            assertEquals(5L, failure.backupRows)
            assertEquals(6L, failure.targetRows)
            assertEquals(backup, failure.backup)
            val after = snapshot(image, db.target)
            assertEquals("6", after.counts.getValue("app.parents"))
            assertEquals(before.checksums.getValue("app.children"), after.checksums.getValue("app.children"))
            assertEquals(before.checksums.getValue("app.audit"), after.checksums.getValue("app.audit"))
            assertEquals(before.keys, after.keys)
            assertEquals(modelBefore, DumpTestSupport.model(image, db.target))
        }
    }

    @ParameterizedTest
    @MethodSource("oldestAndNewest")
    fun `a lock held by another session gives a lock timeout that names the locked tables`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val before = snapshot(image, db.target)
            val backup = backupPath()
            var holder: Connection? = null
            val progress = Progress {
                if (it == "lock") {
                    holder = PostgresServers.connect(image, db.target).also { c ->
                        c.autoCommit = false
                        c.createStatement().use { st -> st.execute("LOCK TABLE app.audit IN ROW EXCLUSIVE MODE") }
                    }
                }
            }
            try {
                val started = System.nanoTime()
                val failure = failureOf(replace(image, db.target, file, backup, progress)) as RestoreLockTimeoutException
                assertTrue(System.nanoTime() - started >= 9_000_000_000L, "the lock timeout is 10 s")
                assertEquals(
                    listOf(TableRef("app", "audit"), CHILDREN, PARENTS),
                    failure.tables,
                )
                assertEquals(backup, failure.backup)
            } finally {
                runCatching { holder?.rollback() }
                runCatching { holder?.close() }
            }
            assertEquals(before, snapshot(image, db.target))
        }
    }

    /** Cancelled from the moment the backup file exists, so the cancel always hits a backup that is being written. */
    private class CancelOnceWriting(private val backup: Path) : CancelToken {
        @Volatile
        var sawFile = false
        override val cancelled: Boolean
            get() = Files.exists(backup).also { if (it) sawFile = true }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel during the backup leaves no backup file and the target unchanged`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val before = snapshot(image, db.target)
            val backup = backupPath()
            val token = CancelOnceWriting(backup)
            val failure = failureOf(replace(image, db.target, file, backup, cancel = token))
            assertTrue(token.sawFile, "the cancel was observed while the backup file existed")
            assertTrue(failure is RestoreCancelledException, failure.toString())
            assertNull((failure as RestoreException).backup)
            assertFalse(Files.exists(backup))
            assertEquals(before, snapshot(image, db.target))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel during the load rolls back and keeps the backup`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val before = snapshot(image, db.target)
            val modelBefore = DumpTestSupport.model(image, db.target)
            val backup = backupPath()
            val flag = Flag()
            val failure = failureOf(replace(image, db.target, file, backup, Progress { if (it == "data") flag.on = true }, flag))

            assertTrue(failure is RestoreCancelledException, failure.toString())
            assertEquals(backup, (failure as RestoreException).backup)
            assertTrue(Files.exists(backup))
            assertEquals(2, PostgresDumpReader.inventory(backup).copies.size)
            assertEquals(before, snapshot(image, db.target))
            assertEquals(modelBefore, DumpTestSupport.model(image, db.target))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an existing backup path stops before any change and the file is left alone`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val before = snapshot(image, db.target)
            val backup = backupPath()
            Files.writeString(backup, "keep me")
            val failure = failureOf(replace(image, db.target, file, backup))

            assertTrue(failure is FileAlreadyExistsException, failure.toString())
            assertEquals("keep me", Files.readString(backup))
            assertEquals(before, snapshot(image, db.target))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a failure of the restore never leaves the cancel thread of the restore running`(image: String) {
        databases(image, MODIFIED) { db ->
            val file = dump(image, db.source, DumpContent.STRUCTURE_AND_DATA, "dump.sql.gz")
            val progress = Progress { if (it == "lock") exec(image, db.target, "INSERT INTO app.parents (name) VALUES ('late')") }
            assertThrows(RestoreBackupMismatchException::class.java) {
                replace(image, db.target, file, backupPath(), progress).getOrThrow()
            }
            val alive = Thread.getAllStackTraces().keys.filter { it.name == "rowcrane-restore-cancel" && it.isAlive }
            assertTrue(alive.isEmpty(), alive.toString())
        }
    }
}
