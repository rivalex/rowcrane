package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.RestoreAbortedException
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.drop
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Choosing
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Flag
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.NEVER_ASKED
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Recorder
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.fixture
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.newName
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.objects
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.rows
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.schemas
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.stages
import java.nio.file.Path
import java.sql.SQLException
import java.time.Clock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Foreign keys that existing rows violate: the question is asked once, and each choice does what it says. */
class MysqlRestoreOrphanTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        /**
         * `child` has two orphan rows, `pair_child` two (a row with one column null is not an orphan), `tree` one (its
         * parent is its own table) and `ok_child` none.
         */
        private fun scripts(db: String): List<String> = listOf(
            "CREATE TABLE parent (id INT NOT NULL PRIMARY KEY, label VARCHAR(10) NULL)",
            "CREATE TABLE child (id INT NOT NULL PRIMARY KEY, parent_id INT NULL, CONSTRAINT fk_child FOREIGN KEY (parent_id) REFERENCES parent (id))",
            "CREATE TABLE pair_parent (a INT NOT NULL, b INT NOT NULL, PRIMARY KEY (a, b))",
            "CREATE TABLE pair_child (id INT NOT NULL PRIMARY KEY, a INT NULL, b INT NULL, CONSTRAINT fk_pair FOREIGN KEY (a, b) REFERENCES pair_parent (a, b))",
            "CREATE TABLE ok_child (id INT NOT NULL PRIMARY KEY, parent_id INT NOT NULL, CONSTRAINT fk_ok FOREIGN KEY (parent_id) REFERENCES parent (id))",
            "CREATE TABLE tree (id INT NOT NULL PRIMARY KEY, parent_id INT NULL, CONSTRAINT fk_tree FOREIGN KEY (parent_id) REFERENCES tree (id))",
            "SET FOREIGN_KEY_CHECKS=0",
            "INSERT INTO parent VALUES (1, 'one'), (2, 'two')",
            "INSERT INTO child VALUES (1, 1), (2, 2), (3, NULL), (4, 9), (5, 8)",
            "INSERT INTO pair_parent VALUES (1, 1)",
            "INSERT INTO pair_child VALUES (1, 1, 1), (2, 1, NULL), (3, NULL, NULL), (4, 2, 2), (5, 3, 3)",
            "INSERT INTO ok_child VALUES (1, 1)",
            "INSERT INTO tree VALUES (1, NULL), (2, 1), (3, 99)",
        )

        private val CHILD = TableRef(null, "child")
        private val PAIR = TableRef(null, "pair_child")
        private val TREE = TableRef(null, "tree")

        private fun keys(image: String, db: String): List<String> =
            rows(image, db, "SELECT CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA = DATABASE() AND CONSTRAINT_TYPE = 'FOREIGN KEY' ORDER BY 1")
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `one decider call lists the keys with their orphan counts and each choice does what it says`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir, ::scripts)
        val name = newName()
        try {
            val decider = Choosing { key ->
                when (key.name) {
                    "fk_child" -> OrphanChoice.DELETE_ROWS
                    "fk_pair" -> OrphanChoice.SKIP_FOREIGN_KEY
                    else -> OrphanChoice.NOT_VALID
                }
            }
            val result = MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.intoNewDatabase(server, name, f.file, f.inventory, Recorder(), Flag(), decider, Clock.systemUTC())
            }
            assertEquals(1, decider.asked.size)
            val asked = decider.asked.single()
            assertEquals(listOf("fk_child", "fk_pair", "fk_tree"), asked.map { it.name })
            assertEquals(listOf(2L, 2L, 1L), asked.map { it.orphanRows })
            assertEquals(listOf(CHILD, PAIR, TREE), asked.map { it.table })
            assertEquals(TableRef(null, "parent"), asked[0].referenced)
            assertTrue(asked.all { it.allowedChoices == OrphanChoice.entries.toSet() })

            assertEquals(listOf("fk_child", "fk_ok", "fk_tree"), keys(image, name))
            assertEquals(listOf("1", "2", "3"), rows(image, name, "SELECT id FROM child ORDER BY id"))
            assertEquals(5, rows(image, name, "SELECT id FROM pair_child").size)
            assertEquals(3, rows(image, name, "SELECT id FROM tree").size)
            assertEquals(listOf("fk_child" to 2L, "fk_pair" to 0L, "fk_tree" to 0L), result.orphans.map { it.key.name to it.deletedRows })
            assertEquals(
                listOf(OrphanChoice.DELETE_ROWS, OrphanChoice.SKIP_FOREIGN_KEY, OrphanChoice.NOT_VALID),
                result.orphans.map { it.choice },
            )
        } finally {
            drop(image, f.source, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `deleting the orphan rows of a key that points at its own table works`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir, ::scripts)
        val name = newName()
        try {
            val decider = Choosing { OrphanChoice.DELETE_ROWS }
            val result = MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.intoNewDatabase(server, name, f.file, f.inventory, Recorder(), Flag(), decider, Clock.systemUTC())
            }
            assertEquals(listOf("fk_child", "fk_ok", "fk_pair", "fk_tree"), keys(image, name))
            assertEquals(listOf("1", "2"), rows(image, name, "SELECT id FROM tree ORDER BY id"))
            assertEquals(listOf("1", "2", "3"), rows(image, name, "SELECT id FROM pair_child ORDER BY id"))
            assertEquals(5L, result.orphans.sumOf { it.deletedRows })
        } finally {
            drop(image, f.source, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a restore without orphans never asks`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir) { _ ->
            listOf(
                "CREATE TABLE parent (id INT NOT NULL PRIMARY KEY)",
                "CREATE TABLE child (id INT NOT NULL PRIMARY KEY, parent_id INT NOT NULL, CONSTRAINT fk_child FOREIGN KEY (parent_id) REFERENCES parent (id))",
                "INSERT INTO parent VALUES (1)",
                "INSERT INTO child VALUES (1, 1)",
            )
        }
        val name = newName()
        try {
            MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.intoNewDatabase(server, name, f.file, f.inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
            }
            assertEquals(listOf("fk_child"), keys(image, name))
        } finally {
            drop(image, f.source, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `abort and a missing choice stop the restore and drop the new database`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir, ::scripts)
        val name = newName()
        try {
            val deciders = listOf(
                Choosing { OrphanChoice.ABORT },
                OrphanDecider { emptyMap() },
            )
            for (decider in deciders) {
                MysqlServers.rawConnection(image).use { server ->
                    assertTrue(
                        runCatching {
                            MysqlRestore.intoNewDatabase(server, name, f.file, f.inventory, Recorder(), Flag(), decider, Clock.systemUTC())
                        }.exceptionOrNull() is RestoreAbortedException,
                    )
                }
                assertFalse(name in schemas(image))
            }
        } finally {
            drop(image, f.source, name)
        }
    }

    /** `child` has the orphan row 4; `grandchild` row 2 points at it and its key deletes with its parent (`ON DELETE CASCADE`). */
    private fun cascadeScripts(db: String): List<String> = listOf(
        "CREATE TABLE parent (id INT NOT NULL PRIMARY KEY)",
        "CREATE TABLE child (id INT NOT NULL PRIMARY KEY, parent_id INT NOT NULL, CONSTRAINT fk_child FOREIGN KEY (parent_id) REFERENCES parent (id))",
        "CREATE TABLE grandchild (id INT NOT NULL PRIMARY KEY, child_id INT NOT NULL, CONSTRAINT fk_grand FOREIGN KEY (child_id) REFERENCES child (id) ON DELETE CASCADE)",
        "SET FOREIGN_KEY_CHECKS=0",
        "INSERT INTO parent VALUES (1)",
        "INSERT INTO child VALUES (1, 1), (4, 9)",
        "INSERT INTO grandchild VALUES (1, 1), (2, 4)",
    )

    @ParameterizedTest
    @MethodSource("images")
    fun `deleting orphan rows that a cascading key would follow aborts the restore with nothing moved`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir, ::cascadeScripts)
        val name = newName()
        val target = MysqlDumpSupport.newDatabase(image)
        try {
            val delete = Choosing { OrphanChoice.DELETE_ROWS }
            MysqlServers.rawConnection(image).use { server ->
                val inNew = runCatching {
                    MysqlRestore.intoNewDatabase(server, name, f.file, f.inventory, Recorder(), Flag(), delete, Clock.systemUTC())
                }.exceptionOrNull()
                assertTrue(inNew is RestoreAbortedException, inNew.toString())
                val inEmpty = runCatching {
                    MysqlRestore.intoEmptyDatabase(server, target, f.file, f.inventory, Recorder(), Flag(), Choosing { OrphanChoice.DELETE_ROWS }, Clock.systemUTC())
                }.exceptionOrNull()
                assertTrue(inEmpty is RestoreAbortedException, inEmpty.toString())
            }
            // The question was asked about the child key only; the grandchild row was never deleted.
            assertEquals(listOf("fk_child"), delete.asked.single().map { it.name })
            assertFalse(name in schemas(image))
            assertEquals(emptyList<String>(), objects(image, target))
            assertTrue(stages(image).isEmpty())
        } finally {
            drop(image, f.source, name, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a key chosen not valid keeps its rows and the grandchild stays`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir, ::cascadeScripts)
        val name = newName()
        try {
            MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.intoNewDatabase(server, name, f.file, f.inventory, Recorder(), Flag(), Choosing { OrphanChoice.NOT_VALID }, Clock.systemUTC())
            }
            assertEquals(listOf("1", "4"), rows(image, name, "SELECT id FROM child ORDER BY id"))
            assertEquals(listOf("1", "2"), rows(image, name, "SELECT id FROM grandchild ORDER BY id"))
        } finally {
            drop(image, f.source, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a database that cannot be dropped after an abort is named in leftOverDatabase`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir, ::scripts)
        val name = newName()
        try {
            // The question is asked with the new database in place; dropping it there makes the cleanup's drop fail.
            val decider = OrphanDecider { orphans ->
                drop(image, name)
                orphans.associateWith { OrphanChoice.ABORT }
            }
            val failure = MysqlServers.rawConnection(image).use { server ->
                runCatching {
                    MysqlRestore.intoNewDatabase(server, name, f.file, f.inventory, Recorder(), Flag(), decider, Clock.systemUTC())
                }.exceptionOrNull()
            }
            assertTrue(failure is RestoreAbortedException, failure.toString())
            val aborted = failure as RestoreAbortedException
            assertEquals(name, aborted.leftOverDatabase)
            assertTrue(aborted.suppressed.single() is SQLException)
        } finally {
            drop(image, f.source, name)
        }
    }
}
