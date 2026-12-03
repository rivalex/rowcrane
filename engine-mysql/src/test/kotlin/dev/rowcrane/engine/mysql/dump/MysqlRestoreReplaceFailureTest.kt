package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.RestoreAbortedException
import dev.rowcrane.engine.core.dump.RestoreBackupMismatchException
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreLockTimeoutException
import dev.rowcrane.engine.core.dump.RestoreSwapUncertainException
import dev.rowcrane.engine.core.dump.RestoreWarning
import dev.rowcrane.engine.core.dump.RestoreWarningKind
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Choosing
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Flag
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.NEVER_ASKED
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.SlowTable
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.rows
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.session
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.stages
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.unusualSession
import dev.rowcrane.engine.mysql.dump.MysqlRestoreReplaceSupport.Hooks
import dev.rowcrane.engine.mysql.dump.MysqlRestoreReplaceSupport.scratch
import dev.rowcrane.engine.mysql.dump.MysqlRestoreReplaceSupport.snapshot
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Clock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Replace mode failures: the target is as it was, the scratch databases are gone, the backup file is named. */
class MysqlRestoreReplaceFailureTest {

    companion object {
        @JvmStatic
        fun modern(): List<String> = MysqlReplaceImages.modern()
    }

    private fun swap(
        server: Connection,
        env: MysqlRestoreReplaceSupport.Env,
        backup: Path,
        progress: Hooks = Hooks(),
        cancel: Flag = Flag(),
        decider: dev.rowcrane.engine.core.dump.OrphanDecider = NEVER_ASKED,
        lockWaitSeconds: Int = 10,
        afterUnlock: () -> Unit = {},
        beforeRenameBack: () -> Unit = {},
        afterRename: () -> Unit = {},
    ) = MysqlRestore.replaceThroughSwap(
        server, env.target, env.file, env.inventory, backup, "test", progress, cancel, decider, Clock.systemUTC(),
        MysqlRestoreChecks.scratchNames(), lockWaitSeconds, afterRename, afterUnlock, beforeRenameBack,
    )

    @ParameterizedTest
    @MethodSource("modern")
    fun `a key added by another session between the plan and the lock aborts with the target unchanged`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val backup = env.backup()
            var afterAdd: List<Any?>? = null
            val hooks = Hooks(onPhase = { phase ->
                if (phase == "lock") {
                    MysqlServers.rawConnection(image).use { other ->
                        MysqlRestoreTestSupport.execute(
                            other,
                            "ALTER TABLE `${env.target}`.k ADD CONSTRAINT fk_k_late FOREIGN KEY (a_id) REFERENCES a (id)",
                        )
                    }
                    afterAdd = snapshot(image, env.target)
                }
            })
            MysqlServers.rawConnection(image).use { server ->
                val failure = assertThrows(RestoreAbortedException::class.java) { swap(server, env, backup, hooks) }
                assertEquals(backup, failure.backup)
            }
            assertTrue(afterAdd!!.isNotEmpty())
            assertEquals(afterAdd, snapshot(image, env.target))
            assertEquals(emptySet<String>(), scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `a failure of the rename back is an uncertain outcome that keeps both scratch databases`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val backup = env.backup()
            MysqlServers.rawConnection(image).use { server ->
                val failure = assertThrows(RestoreSwapUncertainException::class.java) {
                    swap(
                        server, env, backup,
                        afterRename = { throw IllegalStateException("forced after the rename") },
                        beforeRenameBack = { throw IllegalStateException("forced before the rename back") },
                    )
                }
                assertEquals(backup, failure.backup)
                assertEquals(2, failure.databases.size)
                assertEquals(failure.tables.distinct(), failure.tables)
                assertEquals(failure.databases.toSet(), scratch(image))
            }
        } finally {
            MysqlServers.rawConnection(image).use { admin ->
                scratch(image).forEach { MysqlRestoreTestSupport.execute(admin, "DROP DATABASE `$it`") }
            }
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `an old database that holds a table after a failure is kept and the outcome is uncertain`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val before = snapshot(image, env.target)
            val backup = env.backup()
            val hooks = Hooks(onPhase = { phase ->
                if (phase == "move") {
                    // A table in the old database, as a rename the server committed would leave there.
                    val old = scratch(image).single { it.startsWith("rowcrane_old_") }
                    MysqlServers.rawConnection(image).use { other ->
                        MysqlRestoreTestSupport.execute(other, "CREATE TABLE `$old`.left_behind (id INT NOT NULL PRIMARY KEY)")
                    }
                    throw IllegalStateException("forced before the rename")
                }
            })
            MysqlServers.rawConnection(image).use { server ->
                val failure = assertThrows(RestoreSwapUncertainException::class.java) { swap(server, env, backup, hooks) }
                assertEquals(backup, failure.backup)
                assertEquals(failure.databases.toSet(), scratch(image))
                assertEquals(2, failure.databases.size)
            }
            assertEquals(before, snapshot(image, env.target))
        } finally {
            MysqlServers.rawConnection(image).use { admin ->
                scratch(image).forEach { MysqlRestoreTestSupport.execute(admin, "DROP DATABASE `$it`") }
            }
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `a view refused after the unlock is a warning and the restore is complete`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir, sourceExtra = listOf("CREATE VIEW va AS SELECT id, label FROM a"))
        try {
            val backup = env.backup()
            val result = MysqlServers.rawConnection(image).use { server ->
                swap(server, env, backup, afterUnlock = {
                    // The column the view reads is gone when the view is created.
                    MysqlServers.rawConnection(image).use { other ->
                        MysqlRestoreTestSupport.execute(other, "ALTER TABLE `${env.target}`.a DROP COLUMN label")
                    }
                })
            }
            assertEquals(listOf(RestoreWarning(RestoreWarningKind.VIEW_NOT_CREATED, "va")), result.warnings)
            assertEquals(listOf("1", "2", "3", "4"), rows(image, env.target, "SELECT id FROM a ORDER BY 1"))
            assertEquals(emptySet<String>(), scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `a failure after the unlock keeps the new tables and drops both scratch databases`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val backup = env.backup()
            val forced = IllegalStateException("forced after the unlock")
            MysqlServers.rawConnection(image).use { server ->
                val thrown = assertThrows(IllegalStateException::class.java) {
                    swap(server, env, backup, afterUnlock = { throw forced })
                }
                assertSame(forced, thrown)
            }
            assertEquals(emptySet<String>(), scratch(image))
            assertEquals(rows(image, env.source, "SELECT * FROM a ORDER BY 1"), rows(image, env.target, "SELECT * FROM a ORDER BY 1"))
            assertEquals(listOf("1|1|1", "2|2|2"), rows(image, env.target, "SELECT * FROM k ORDER BY 1"))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `a write after the backup is a backup mismatch, the target is unchanged and the backup is named`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val backup = env.backup()
            var afterWrite: List<Any?>? = null
            val hooks = Hooks(onPhase = { phase ->
                if (phase == "lock") {
                    MysqlServers.rawConnection(image).use { writer ->
                        MysqlRestoreTestSupport.execute(writer, "INSERT INTO `${env.target}`.a (id, label) VALUES (10, 'late')")
                    }
                    afterWrite = snapshot(image, env.target)
                }
            })
            MysqlServers.rawConnection(image).use { server ->
                unusualSession(server)
                val sessionBefore = session(server)
                val failure = assertThrows(RestoreBackupMismatchException::class.java) { swap(server, env, backup, hooks) }
                assertEquals(TableRef(null, "a"), failure.table)
                assertEquals(3L, failure.backupRows)
                assertEquals(4L, failure.targetRows)
                assertEquals(backup, failure.backup)
                assertEquals(sessionBefore, session(server))
            }
            assertTrue(Files.size(backup) > 0)
            assertEquals(afterWrite, snapshot(image, env.target))
            assertEquals(emptySet<String>(), scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `a lock held by another session is a lock timeout, nothing changes and the wait is put back`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        var holder: Connection? = null
        try {
            val before = snapshot(image, env.target)
            val backup = env.backup()
            val hooks = Hooks(onPhase = { phase ->
                if (phase == "lock") {
                    holder = MysqlServers.rawConnection(image).also {
                        MysqlRestoreTestSupport.execute(it, "LOCK TABLES `${env.target}`.a WRITE")
                    }
                }
            })
            MysqlServers.rawConnection(image).use { server ->
                val waitBefore = MysqlDumpSupport.scalar(server, "SELECT @@session.lock_wait_timeout")
                val started = System.nanoTime()
                val failure = assertThrows(RestoreLockTimeoutException::class.java) { swap(server, env, backup, hooks, lockWaitSeconds = 1) }
                val seconds = (System.nanoTime() - started) / 1_000_000_000.0
                assertTrue(failure.tables.contains(TableRef(null, "a")), failure.message)
                assertEquals(backup, failure.backup)
                assertEquals(waitBefore, MysqlDumpSupport.scalar(server, "SELECT @@session.lock_wait_timeout"))
                // The wait is the one given: far less than the production ten seconds plus the rest of the restore.
                assertTrue(seconds < 60, "took $seconds s")
            }
            holder?.close()
            holder = null
            assertEquals(before, snapshot(image, env.target))
            assertEquals(emptySet<String>(), scratch(image))
        } finally {
            holder?.close()
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `a failure after the rename renames every table back and the target equals its state before`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val before = snapshot(image, env.target)
            val backup = env.backup()
            val forced = IllegalStateException("forced after the rename")
            var swapped = false
            MysqlServers.rawConnection(image).use { server ->
                unusualSession(server)
                val sessionBefore = session(server)
                val thrown = assertThrows(IllegalStateException::class.java) {
                    swap(server, env, backup) {
                        // The new tables are in the target and the old ones in the old database.
                        // Read through the session that holds the lock: another session would wait for it.
                        swapped = MysqlDumpSupport.scalar(server, "SELECT COUNT(*) FROM `${env.target}`.a") == "4" &&
                            MysqlDumpSupport.scalar(server, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA LIKE 'rowcrane_old_%'") == "2"
                        throw forced
                    }
                }
                assertSame(forced, thrown)
                assertEquals(sessionBefore, session(server))
            }
            assertTrue(swapped, "the swap had happened when the step ran")
            assertEquals(before, snapshot(image, env.target))
            assertEquals(emptySet<String>(), scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `a new orphan under the lock aborts after the rename back and the keys that were added are taken out again`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val before = snapshot(image, env.target)
            val backup = env.backup()
            MysqlServers.rawConnection(image).use { server ->
                val failure = assertThrows(RestoreAbortedException::class.java) {
                    swap(server, env, backup) {
                        // The session holds the lock: a row of the kept table towards a table that is not there.
                        MysqlRestoreTestSupport.execute(server, "INSERT INTO `${env.target}`.k VALUES (3, 1, 999)")
                    }
                }
                assertEquals(backup, failure.backup)
            }
            assertEquals(listOf("3|1|999"), rows(image, env.target, "SELECT * FROM k WHERE id = 3"))
            MysqlServers.rawConnection(image).use { MysqlRestoreTestSupport.execute(it, "DELETE FROM `${env.target}`.k WHERE id = 3") }
            assertEquals(before, snapshot(image, env.target))
            assertEquals(emptySet<String>(), scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `an abort at the orphan question leaves the target as it was and names the backup`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir, a = "(1, 'n1'), (3, 'n3')", b = "(1, 1, NULL, 'nb1'), (2, 3, NULL, 'nb2')")
        try {
            val before = snapshot(image, env.target)
            val backup = env.backup()
            val decider = Choosing { OrphanChoice.ABORT }
            MysqlServers.rawConnection(image).use { server ->
                val failure = assertThrows(RestoreAbortedException::class.java) { swap(server, env, backup, decider = decider) }
                assertEquals(backup, failure.backup)
            }
            assertEquals(1, decider.asked.size)
            assertEquals(listOf("fk_k_a"), decider.asked.single().map { it.name })
            assertEquals(before, snapshot(image, env.target))
            assertEquals(emptySet<String>(), scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `a cancel during the stage load leaves the target untouched and no scratch database`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val before = snapshot(image, env.target)
            val backup = env.backup()
            val flag = Flag()
            val slow = SlowTable(image, flag)
            val hooks = Hooks(onTable = { table -> if (table == "a") slow.lock(stages(image).single(), table) })
            MysqlServers.rawConnection(image).use { server ->
                unusualSession(server)
                val sessionBefore = session(server)
                val failure = assertThrows(RestoreCancelledException::class.java) { swap(server, env, backup, hooks, flag) }
                assertEquals(backup, failure.backup)
                assertEquals(sessionBefore, session(server))
            }
            assertEquals(before, snapshot(image, env.target))
            assertEquals(emptySet<String>(), scratch(image))
        } finally {
            env.drop()
        }
    }

    @ParameterizedTest
    @MethodSource("modern")
    fun `an existing backup file is refused and left alone`(image: String, @TempDir dir: Path) {
        val env = MysqlRestoreReplaceSupport.env(image, dir)
        try {
            val before = snapshot(image, env.target)
            val backup = env.backup()
            Files.writeString(backup, "keep")
            MysqlServers.rawConnection(image).use { server ->
                assertThrows(FileAlreadyExistsException::class.java) { swap(server, env, backup) }
            }
            assertEquals("keep", Files.readString(backup))
            assertEquals(before, snapshot(image, env.target))
            assertEquals(emptySet<String>(), scratch(image))
        } finally {
            env.drop()
        }
    }
}

/** The images that run replace mode: every one but MySQL 5.7. */
internal object MysqlReplaceImages {
    fun modern(): List<String> = MysqlServers.images.filter { !MysqlRestoreTestSupport.isMysql57(it) }
}
