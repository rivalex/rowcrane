package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreDataException
import dev.rowcrane.engine.core.dump.RestoreWarning
import dev.rowcrane.engine.core.dump.RestoreWarningKind
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.drop
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Choosing
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Flag
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.NEVER_ASKED
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Recorder
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.SlowTable
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.fixture
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.objects
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.reference
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.schemas
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.session
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.stages
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.unusualSession
import java.nio.file.Path
import java.sql.SQLException
import java.time.Clock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Restore into an empty database through a stage database and one rename, on every image. */
class MysqlRestoreEmptyTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        private fun emptyTarget(image: String): String {
            val name = MysqlDumpSupport.newDatabase(image)
            return name
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump restores into an empty database with the same content, no stage is left and the session is back`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir)
        val target = emptyTarget(image)
        var ref: String? = null
        try {
            ref = reference(image, f.file)
            val schemasBefore = schemas(image)
            MysqlServers.rawConnection(image).use { server ->
                unusualSession(server)
                val before = session(server)
                val progress = Recorder()
                val result = MysqlRestore.intoEmptyDatabase(server, target, f.file, f.inventory, progress, Flag(), NEVER_ASKED, Clock.systemUTC())
                assertEquals(target, result.database)
                assertEquals(f.inventory.tables.size, result.tables)
                assertEquals(f.inventory.rowsPerTable.values.count { it > 0 }, result.tablesWithData)
                assertEquals(f.inventory.rowsPerTable.values.sum(), result.rows)
                assertEquals(before, session(server))
                assertTrue("move" in progress.phases)
            }
            assertEquals(schemasBefore, schemas(image))
            assertTrue(stages(image).isEmpty())
            MysqlRestoreLoadSupport.assertLikeSource(image, f.source, target, ref)
        } finally {
            drop(image, f.source, target, ref)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the target is empty while the questions are asked and the tables are in the stage`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir) { db ->
            listOf(
                "CREATE TABLE parent (id INT NOT NULL PRIMARY KEY)",
                "CREATE TABLE child (id INT NOT NULL PRIMARY KEY, parent_id INT NULL, CONSTRAINT fk_child FOREIGN KEY (parent_id) REFERENCES parent (id))",
                "SET FOREIGN_KEY_CHECKS=0",
                "INSERT INTO child VALUES (1, 5), (2, NULL)",
                "CREATE VIEW v_child AS SELECT id FROM `$db`.child",
            )
        }
        val target = emptyTarget(image)
        try {
            val seen = ArrayList<Pair<List<String>, List<String>>>()
            val decider = Choosing { OrphanChoice.DELETE_ROWS }
            val asking = dev.rowcrane.engine.core.dump.OrphanDecider { orphans ->
                val stage = stages(image).single()
                seen.add(objects(image, target) to objects(image, stage))
                decider.decide(orphans)
            }
            MysqlServers.rawConnection(image).use { server ->
                val result = MysqlRestore.intoEmptyDatabase(server, target, f.file, f.inventory, Recorder(), Flag(), asking, Clock.systemUTC())
                assertEquals(1, result.orphans.size)
                assertEquals(1L, result.orphans.single().deletedRows)
            }
            assertEquals(1, seen.size)
            assertEquals(emptyList<String>(), seen.single().first)
            assertEquals(listOf("child", "parent"), seen.single().second)
            assertEquals(listOf("child", "parent", "v_child"), objects(image, target))
            assertEquals(listOf("2|NULL"), MysqlRestoreLoadSupport.rows(image, target, "SELECT id, parent_id FROM child"))
            assertEquals(listOf("2"), MysqlRestoreLoadSupport.rows(image, target, "SELECT id FROM v_child"))
            assertTrue(stages(image).isEmpty())
        } finally {
            drop(image, f.source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel while a statement waits leaves no stage and an untouched target`(image: String, @TempDir dir: Path) {
        val file = MysqlDumpFixtures.write(
            dir,
            "c.sql.gz",
            MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, MysqlDumpFixtures.whole()),
        )
        val inventory = MysqlDumpReader.inventory(file)
        val target = emptyTarget(image)
        val flag = Flag()
        try {
            MysqlServers.rawConnection(image).use { server ->
                unusualSession(server)
                val before = session(server)
                val progress = Recorder()
                val slow = SlowTable(image, flag)
                progress.onTable = { table -> if (table == "customers") slow.lock(stages(image).single(), table) }
                assertThrows(RestoreCancelledException::class.java) {
                    MysqlRestore.intoEmptyDatabase(server, target, file, inventory, progress, flag, NEVER_ASKED, Clock.systemUTC())
                }
                assertEquals(before, session(server))
            }
            assertTrue(stages(image).isEmpty())
            assertEquals(emptyList<String>(), objects(image, target))
        } finally {
            drop(image, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a failure after the move puts the tables back and drops the stage`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir)
        val target = emptyTarget(image)
        try {
            val forced = IllegalStateException("forced after the move")
            MysqlServers.rawConnection(image).use { server ->
                val thrown = assertThrows(IllegalStateException::class.java) {
                    MysqlRestore.loadThroughStage(
                        server, target, f.file, f.inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC(),
                        MysqlRestoreChecks.scratchNames(),
                    ) {
                        // The tables are in the target now.
                        assertTrue(objects(image, target).isNotEmpty())
                        throw forced
                    }
                }
                assertSame(forced, thrown)
            }
            assertEquals(emptyList<String>(), objects(image, target))
            assertTrue(stages(image).isEmpty())
        } finally {
            drop(image, f.source, target)
        }
    }

    private fun viewDump(image: String, dir: Path): MysqlRestoreLoadSupport.Fixture =
        fixture(image, dir) { db ->
            listOf(
                "CREATE TABLE parent (id INT NOT NULL PRIMARY KEY)",
                "CREATE TABLE child (id INT NOT NULL PRIMARY KEY)",
                "INSERT INTO child VALUES (1), (2)",
                "CREATE VIEW v_child AS SELECT id FROM `$db`.child",
            )
        }

    @ParameterizedTest
    @MethodSource("images")
    fun `a view that cannot be created after the move is a warning, the tables stay and the stage is dropped`(image: String, @TempDir dir: Path) {
        val f = viewDump(image, dir)
        val target = emptyTarget(image)
        try {
            val result = MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.loadThroughStage(
                    server, target, f.file, f.inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC(),
                    MysqlRestoreChecks.scratchNames(),
                ) {
                    // The view's table is gone when the view is created.
                    MysqlRestoreTestSupport.execute(server, "DROP TABLE `$target`.child")
                }
            }
            assertEquals(listOf(RestoreWarning(RestoreWarningKind.VIEW_NOT_CREATED, "v_child")), result.warnings)
            assertEquals(listOf("parent"), objects(image, target))
            assertTrue(stages(image).isEmpty())
        } finally {
            drop(image, f.source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel after the move stops only the views and the restore succeeds with a warning`(image: String, @TempDir dir: Path) {
        val f = viewDump(image, dir)
        val target = emptyTarget(image)
        try {
            val flag = Flag()
            val result = MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.loadThroughStage(
                    server, target, f.file, f.inventory, Recorder(), flag, NEVER_ASKED, Clock.systemUTC(),
                    MysqlRestoreChecks.scratchNames(),
                ) {
                    // The user cancels once the tables are in place.
                    flag.on = true
                }
            }
            assertEquals(listOf(RestoreWarning(RestoreWarningKind.VIEW_NOT_CREATED, "v_child")), result.warnings)
            assertEquals(listOf("child", "parent"), objects(image, target).sorted())
            assertTrue(stages(image).isEmpty())
        } finally {
            drop(image, f.source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a stage that cannot be dropped after the move is a warning that names it`(image: String, @TempDir dir: Path) {
        val f = viewDump(image, dir)
        val target = emptyTarget(image)
        val scratch = MysqlRestoreChecks.scratchNames()
        try {
            val dropped = ArrayList<String>()
            val result = MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.loadThroughStage(
                    server, target, f.file, f.inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC(), scratch,
                    { name ->
                        dropped.add(name)
                        throw SQLException("forced")
                    },
                ) { }
            }
            assertEquals(listOf(scratch.stage), dropped)
            assertEquals(listOf(RestoreWarning(RestoreWarningKind.SCRATCH_DATABASE_LEFT, scratch.stage)), result.warnings)
            assertEquals(listOf("child", "parent", "v_child"), objects(image, target))
            assertEquals(setOf(scratch.stage), stages(image))
        } finally {
            drop(image, f.source, target, scratch.stage)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a restore without trouble after the move has no warning`(image: String, @TempDir dir: Path) {
        val f = viewDump(image, dir)
        val target = emptyTarget(image)
        try {
            val result = MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.intoEmptyDatabase(server, target, f.file, f.inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
            }
            assertEquals(emptyList<RestoreWarning>(), result.warnings)
            assertEquals(listOf("child", "parent", "v_child"), objects(image, target))
            assertTrue(stages(image).isEmpty())
        } finally {
            drop(image, f.source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table named with braces goes back too, the rename back does not process escapes`(image: String, @TempDir dir: Path) {
        val braces = MysqlDumpFixtures.table(
            "{fn x}",
            listOf(MysqlDumpFixtures.column("id", autoIncrement = true), MysqlDumpFixtures.column("name", "varchar(50)")),
        )
        val text = MysqlDumpFixtures.text(
            DumpContent.STRUCTURE_AND_DATA,
            listOf(MysqlDumpFixtures.Data(braces, listOf(listOf("1", "Ada")), 2)),
        )
        val file = MysqlDumpFixtures.write(dir, "braces.sql.gz", text)
        val inventory = MysqlDumpReader.inventory(file)
        val target = emptyTarget(image)
        try {
            val forced = IllegalStateException("forced after the move")
            MysqlServers.rawConnection(image).use { server ->
                val thrown = assertThrows(IllegalStateException::class.java) {
                    MysqlRestore.loadThroughStage(
                        server, target, file, inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC(),
                        MysqlRestoreChecks.scratchNames(),
                    ) {
                        assertEquals(listOf("{fn x}"), objects(image, target))
                        throw forced
                    }
                }
                assertSame(forced, thrown)
            }
            assertEquals(emptyList<String>(), objects(image, target))
            assertTrue(stages(image).isEmpty())
        } finally {
            drop(image, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a duplicate value names the table and the row and the target stays empty`(image: String, @TempDir dir: Path) {
        val rows = listOf(listOf("4242", "Ada", "a@example.org"), listOf("2", "Bob", "b@example.org"), listOf("4242", "Cy", "c@example.org"))
        val text = MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, listOf(MysqlDumpFixtures.Data(MysqlDumpFixtures.CUSTOMERS, rows, 5)))
        val file = MysqlDumpFixtures.write(dir, "dup.sql.gz", text)
        val inventory = MysqlDumpReader.inventory(file)
        val target = emptyTarget(image)
        try {
            MysqlServers.rawConnection(image).use { server ->
                val failure = assertThrows(RestoreDataException::class.java) {
                    MysqlRestore.intoEmptyDatabase(server, target, file, inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
                }
                assertEquals("customers", failure.table.name)
                assertEquals(3L, failure.row)
                assertFalse(failure.message!!.contains("4242"), failure.message)
                assertNull(failure.leftOverDatabase)
            }
            assertEquals(emptyList<String>(), objects(image, target))
            assertTrue(stages(image).isEmpty())
        } finally {
            drop(image, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a target with tables is a blocker and nothing is created or written`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir)
        val target = emptyTarget(image)
        try {
            MysqlServers.rawConnection(image).use { server ->
                MysqlRestoreTestSupport.execute(server, "CREATE TABLE `$target`.keep (id INT)")
                val before = schemas(image)
                val blocked = assertThrows(RestoreBlockedException::class.java) {
                    MysqlRestore.intoEmptyDatabase(server, target, f.file, f.inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
                }
                assertEquals(listOf(BlockerKind.OBJECTS_PRESENT), blocked.blockers.map { it.kind })
                assertEquals(before, schemas(image))
                assertEquals(listOf("keep"), objects(image, target))
            }
        } finally {
            drop(image, f.source, target)
        }
    }
}
