package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.RestoreBlocker
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.postgres.PostgresServers
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * The writer option that keeps foreign keys towards unselected tables, the outside foreign keys the reader lists, the
 * precheck blocker for them, and the index and sequence value lists of the inventory, against real servers.
 */
class PostgresOutsideForeignKeyTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        @JvmStatic
        fun imagesAndModes(): List<Arguments> =
            PostgresServers.images.flatMap { image ->
                listOf(RestoreMode.EMPTY_DATABASE, RestoreMode.NEW_DATABASE).map { Arguments.of(image, it) }
            }

        private const val SCHEMA = """
            CREATE TABLE p (id int PRIMARY KEY);
            CREATE TABLE c (id int PRIMARY KEY, pid int CONSTRAINT c_pid_fkey REFERENCES p (id));
            CREATE TABLE k (id int PRIMARY KEY, cid int CONSTRAINT k_cid_fkey REFERENCES c (id));
            INSERT INTO p VALUES (1);
            INSERT INTO c VALUES (1, 1);
            INSERT INTO k VALUES (1, 1);
        """

        private val C = TableRef("public", "c")
        private val K = TableRef("public", "k")
    }

    @TempDir
    lateinit var dir: Path

    private fun selection(vararg tables: TableRef, keep: Boolean) =
        DumpOptions(DumpContent.STRUCTURE_AND_DATA, tables.toSet(), emptySet(), keep)

    private fun dumpOf(image: String, options: DumpOptions, name: String): Path {
        val source = DumpTestSupport.database(image, SCHEMA)
        try {
            val file = dir.resolve(name)
            PostgresDumpFidelityTest.dumpTo(image, source, options, file)
            return file
        } finally {
            DumpTestSupport.drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table selection with the option on keeps a key towards an unselected table and the reader lists it as outside`(image: String) {
        val file = dumpOf(image, selection(C, keep = true), "on.sql.gz")
        val text = PostgresDumpFidelityTest.gunzip(file)
        assertTrue("FOREIGN KEY (pid) REFERENCES public.p (id)" in text, text)
        assertFalse("-- dropped-foreign-key:" in text, text)
        val inventory = PostgresDumpReader.inventory(file)
        assertEquals(listOf(C), inventory.tables)
        val key = ForeignKeyInfo("c_pid_fkey", C, TableRef("public", "p"))
        assertEquals(listOf(key), inventory.foreignKeys)
        assertEquals(listOf(key), inventory.outsideForeignKeys)
        assertEquals(emptyList<String>(), inventory.droppedForeignKeys)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a key between two selected tables is kept and is not outside when the option is on`(image: String) {
        val file = dumpOf(image, selection(C, K, keep = true), "both.sql.gz")
        val inventory = PostgresDumpReader.inventory(file)
        assertEquals(listOf(ForeignKeyInfo("k_cid_fkey", K, C), ForeignKeyInfo("c_pid_fkey", C, TableRef("public", "p"))).toSet(), inventory.foreignKeys.toSet())
        assertEquals(listOf(ForeignKeyInfo("c_pid_fkey", C, TableRef("public", "p"))), inventory.outsideForeignKeys)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table selection with the option off drops the key towards an unselected table as before`(image: String) {
        val file = dumpOf(image, selection(C, keep = false), "off.sql.gz")
        val text = PostgresDumpFidelityTest.gunzip(file)
        assertFalse("FOREIGN KEY" in text, text)
        assertTrue("-- dropped-foreign-key: c_pid_fkey" in text, text)
        val inventory = PostgresDumpReader.inventory(file)
        assertEquals(emptyList<ForeignKeyInfo>(), inventory.foreignKeys)
        assertEquals(emptyList<ForeignKeyInfo>(), inventory.outsideForeignKeys)
        assertEquals(listOf("c_pid_fkey"), inventory.droppedForeignKeys)
        // The default of the option is off.
        assertFalse(DumpOptions(DumpContent.STRUCTURE_AND_DATA, setOf(C), emptySet()).keepForeignKeysToUnselected)
    }

    private fun blockersOf(image: String, mode: RestoreMode, path: Path): List<RestoreBlocker> {
        val inventory = PostgresDumpReader.inventory(path)
        val database = PostgresServers.emptyDatabase(image)
        try {
            return PostgresServers.connect(image, database).use {
                PostgresRestore.precheck(it, mode, inventory, if (mode == RestoreMode.NEW_DATABASE) "t_outside_fk_${System.nanoTime()}" else null)
            }
        } finally {
            DumpTestSupport.drop(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("imagesAndModes")
    fun `precheck blocks an outside foreign key in a new and in an empty database`(image: String, mode: RestoreMode) {
        val withKey = dumpOf(image, selection(C, keep = true), "blocked.sql.gz")
        assertEquals(
            listOf(RestoreBlocker(BlockerKind.OUTSIDE_FOREIGN_KEY, listOf("public.c.c_pid_fkey -> public.p"))),
            blockersOf(image, mode, withKey),
        )
        val withoutKey = dumpOf(image, selection(C, keep = false), "free.sql.gz")
        assertEquals(emptyList<RestoreBlocker>(), blockersOf(image, mode, withoutKey))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the inventory of the fixture dump lists the indexes and the sequence values of every content`(image: String) {
        val source = DumpTestSupport.database(image, PostgresDumpSectionsTest.FIXTURE)
        try {
            val indexes = listOf(
                TableRef("app", "tickets_account_title_idx"),
                TableRef("app", "tickets_title_idx"),
            )
            val values = mapOf(
                DumpContent.STRUCTURE_AND_DATA to true,
                DumpContent.STRUCTURE to false,
                DumpContent.DATA to true,
            )
            for ((content, withValues) in values) {
                val file = dir.resolve("fixture-${content.name}.sql.gz")
                PostgresDumpFidelityTest.dumpTo(image, source, DumpOptions(content, null, emptySet()), file)
                val inventory = PostgresDumpReader.inventory(file)
                val text = PostgresDumpFidelityTest.gunzip(file)
                if (content == DumpContent.DATA) {
                    assertEquals(emptyList<TableRef>(), inventory.indexes, content.name)
                } else {
                    assertEquals(indexes, inventory.indexes, content.name)
                }
                val setvals = text.lines().count { it.startsWith("SELECT pg_catalog.setval(") }
                assertEquals(if (withValues) setvals else 0, inventory.sequenceValues.size, content.name)
                if (withValues) {
                    assertTrue(setvals > 0, text)
                    // The sequence form names the sequence; the identity form names the table that owns it.
                    assertTrue(inventory.sequenceValues.any { it.sequence == TableRef("app", "ticket_seq") && it.ownerTable == null }, content.name)
                    assertTrue(inventory.sequenceValues.any { it.sequence == null && it.ownerTable == TableRef("core", "accounts") }, content.name)
                    assertTrue(inventory.sequenceValues.all { (it.sequence == null) != (it.ownerTable == null) && it.line > 0 }, content.name)
                }
            }
        } finally {
            DumpTestSupport.drop(image, source)
        }
    }
}
