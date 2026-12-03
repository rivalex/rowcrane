package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.checksums
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.counters
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Choosing
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Flag
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.NEVER_ASKED
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Recorder
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.rows
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.session
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.unusualSession
import dev.rowcrane.engine.mysql.dump.MysqlRestoreReplaceSupport.snapshot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Replace mode by an atomic swap: the replaced tables, the kept keys, the backup, and the refusal on MySQL 5.7. */
class MysqlRestoreReplaceTest {

    companion object {
        @JvmStatic
        fun modern(): List<String> = MysqlServers.images.filter { !MysqlRestoreTestSupport.isMysql57(it) }

        @JvmStatic
        fun legacy(): List<String> = MysqlServers.images.filter { MysqlRestoreTestSupport.isMysql57(it) }
    }

    private fun keyNames(image: String, db: String): List<String> =
        rows(image, db, "SELECT CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA = DATABASE() AND CONSTRAINT_TYPE = 'FOREIGN KEY' ORDER BY 1")

    @ParameterizedTest
    @MethodSource("modern")
    fun `two tables referenced by a kept table are replaced, the kept keys come back and no scratch database is left`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val before = snapshot(image, env.target)
            val backup = env.backup()
            MysqlServers.rawConnection(image).use { server ->
                unusualSession(server)
                val sessionBefore = session(server)
                val lockWaitBefore = MysqlDumpSupport.scalar(server, "SELECT @@session.lock_wait_timeout")
                val progress = MysqlRestoreReplaceSupport.Hooks()
                val result = MysqlRestore.replaceTables(
                    server, env.target, env.file, env.inventory, backup, "test", progress, Flag(), NEVER_ASKED, Clock.systemUTC(),
                )
                assertEquals(env.target, result.database)
                assertEquals(2, result.tables)
                assertEquals(7L, result.rows)
                assertEquals(backup, result.backup)
                assertEquals(emptyList<Any>(), result.orphans)
                assertEquals(listOf("checks", "backup"), progress.phases.take(2))
                assertTrue("lock" in progress.phases && "move" in progress.phases)
                assertEquals(sessionBefore, session(server))
                assertEquals(lockWaitBefore, MysqlDumpSupport.scalar(server, "SELECT @@session.lock_wait_timeout"))
            }
            assertTrue(Files.exists(backup))
            assertEquals(listOf("fk_b_a", "fk_b_p", "fk_k_a", "fk_k_b"), keyNames(image, env.target))
            // The replaced tables are the source's, the kept ones are as they were.
            assertEquals(checksums(image, env.source, listOf("a", "b")), checksums(image, env.target, listOf("a", "b")))
            assertEquals(counters(image, env.source)["a"], counters(image, env.target)["a"])
            assertEquals(rows(image, env.source, "SELECT * FROM a ORDER BY 1"), rows(image, env.target, "SELECT * FROM a ORDER BY 1"))
            assertEquals(listOf("1", "2"), rows(image, env.target, "SELECT id FROM p ORDER BY 1"))
            assertEquals(listOf("1|1|1", "2|2|2"), rows(image, env.target, "SELECT * FROM k ORDER BY 1"))
            // The keys keep their actions and their referenced tables, the kept ones in the target.
            val keys = snapshot(image, env.target)[3]
            assertEquals((before[3] as List<*>), keys)
            assertEquals(emptySet<String>(), MysqlRestoreReplaceSupport.scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `a data-only dump replaces the rows and keeps the structure and every key of the target`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir, content = DumpContent.DATA)
        try {
            MysqlServers.rawConnection(image).use { c ->
                MysqlRestoreTestSupport.execute(c, "ALTER TABLE `${env.target}`.a ADD COLUMN extra INT NULL")
            }
            val before = snapshot(image, env.target)
            val backup = env.backup()
            MysqlServers.rawConnection(image).use { server ->
                val result = MysqlRestore.replaceTables(
                    server, env.target, env.file, env.inventory, backup, "test", Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC(),
                )
                assertEquals(2, result.tables)
                assertEquals(7L, result.rows)
            }
            assertEquals(before[0], snapshot(image, env.target)[0])
            // Structure: the columns (with the extra one), the indexes and the keys are those of the target.
            assertEquals(before[1], snapshot(image, env.target)[1])
            assertEquals(before[2], snapshot(image, env.target)[2])
            assertEquals(before[3], snapshot(image, env.target)[3])
            assertEquals(
                rows(image, env.source, "SELECT id, label FROM a ORDER BY 1"),
                rows(image, env.target, "SELECT id, label FROM a ORDER BY 1"),
            )
            assertEquals(listOf(4L), rows(image, env.target, "SELECT COUNT(*) FROM a WHERE extra IS NULL").map { it.toLong() })
            assertEquals(counters(image, env.source)["a"], counters(image, env.target)["a"])
            assertEquals(rows(image, env.source, "SELECT * FROM b ORDER BY 1"), rows(image, env.target, "SELECT * FROM b ORDER BY 1"))
            assertEquals(listOf("1|1|1", "2|2|2"), rows(image, env.target, "SELECT * FROM k ORDER BY 1"))
            assertEquals(emptySet<String>(), MysqlRestoreReplaceSupport.scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `the table progress of a data-only replace counts only the tables that have rows`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir, content = DumpContent.DATA)
        try {
            // `a` ends up empty with a counter: the dump has only an AUTO_INCREMENT statement for it.
            MysqlServers.rawConnection(image).use { c ->
                MysqlRestoreTestSupport.execute(c, "SET FOREIGN_KEY_CHECKS=0")
                // The rows of `k` in the target point at the rows of `a` that go away: none are left to be orphans.
                MysqlRestoreTestSupport.execute(c, "DELETE FROM `${env.target}`.k")
                MysqlRestoreTestSupport.execute(c, "UPDATE `${env.source}`.b SET a_id = NULL")
                MysqlRestoreTestSupport.execute(c, "DELETE FROM `${env.source}`.a")
            }
            val file = dir.resolve("empty-a.sql.gz")
            MysqlDumpSupport.dump(image, env.source, DumpOptions(DumpContent.DATA, null, emptySet()), file)
            val inventory = MysqlDumpReader.inventory(file)
            assertEquals(0L, inventory.rowsPerTable[TableRef(null, "a")])
            val progress = Recorder()
            MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.replaceTables(server, env.target, file, inventory, env.backup(), "test", progress, Flag(), NEVER_ASKED, Clock.systemUTC())
            }
            assertEquals(listOf(Triple("b", 1, 1)), progress.tables)
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `restoring the backup file in replace mode brings the old rows and keys back`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val original = snapshot(image, env.target)
            val backup = env.backup()
            MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.replaceTables(
                    server, env.target, env.file, env.inventory, backup, "test", Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC(),
                )
            }
            assertFalse(original == snapshot(image, env.target))
            val backupInventory = MysqlDumpReader.inventory(backup)
            // The backup names the kept table p: its key is an outside key that only replace mode restores.
            assertTrue(backupInventory.foreignKeys.any { it.outside && it.referenced.name == "p" })
            val second = env.backup()
            MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.replaceTables(
                    server, env.target, backup, backupInventory, second, "test", Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC(),
                )
            }
            assertEquals(original, snapshot(image, env.target))
            assertEquals(emptySet<String>(), MysqlRestoreReplaceSupport.scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `orphans of the dump and of a kept key are decided once, delete is not offered for the kept table`(image: String, @TempDir dir: Path) {
        // Source: a has no row 2 (the kept row k 2 is orphaned) and b has a row towards a missing a.
        val env = MysqlRestoreReplaceSupport.env(
            image, dir,
            a = "(1, 'n1'), (3, 'n3'), (4, 'n4')",
            b = "(1, 1, NULL, 'nb1'), (2, 3, NULL, 'nb2'), (3, 99, NULL, 'nb3')",
        )
        try {
            val decider = Choosing { key ->
                when (key.name) {
                    "fk_b_a" -> OrphanChoice.DELETE_ROWS
                    else -> OrphanChoice.NOT_VALID
                }
            }
            val result = MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.replaceTables(
                    server, env.target, env.file, env.inventory, env.backup(), "test", Recorder(), Flag(), decider, Clock.systemUTC(),
                )
            }
            assertEquals(1, decider.asked.size)
            val asked = decider.asked.single().associateBy { it.name }
            assertEquals(setOf("fk_b_a", "fk_k_a"), asked.keys)
            assertEquals(1L, asked.getValue("fk_b_a").orphanRows)
            assertEquals(1L, asked.getValue("fk_k_a").orphanRows)
            assertTrue(OrphanChoice.DELETE_ROWS in asked.getValue("fk_b_a").allowedChoices)
            assertFalse(OrphanChoice.DELETE_ROWS in asked.getValue("fk_k_a").allowedChoices)
            assertEquals(TableRef(null, "k"), asked.getValue("fk_k_a").table)
            assertEquals(2, result.orphans.size)
            assertEquals(listOf("1", "2"), rows(image, env.target, "SELECT id FROM b ORDER BY 1"))
            // The kept row stays, and its key is there, not validated.
            assertEquals(listOf("1|1|1", "2|2|2"), rows(image, env.target, "SELECT * FROM k ORDER BY 1"))
            assertEquals(listOf("fk_b_a", "fk_b_p", "fk_k_a", "fk_k_b"), keyNames(image, env.target))
            assertEquals(emptySet<String>(), MysqlRestoreReplaceSupport.scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("legacy")
    fun `on MySQL 5_7 replace mode is blocked before a backup is written and nothing changes`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val before = snapshot(image, env.target)
            val backup = env.backup()
            MysqlServers.rawConnection(image).use { server ->
                val blocked = assertThrows(RestoreBlockedException::class.java) {
                    MysqlRestore.replaceTables(
                        server, env.target, env.file, env.inventory, backup, "test", Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC(),
                    )
                }
                assertTrue(blocked.blockers.any { it.kind == BlockerKind.REPLACE_NOT_SUPPORTED })
                assertNull(blocked.backup)
            }
            assertFalse(Files.exists(backup))
            assertEquals(before, snapshot(image, env.target))
            assertEquals(emptySet<String>(), MysqlRestoreReplaceSupport.scratch(image))
        } finally {
            env.drop()
        }
    }
}
