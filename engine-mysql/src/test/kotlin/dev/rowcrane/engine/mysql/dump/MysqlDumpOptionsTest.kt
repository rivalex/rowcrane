package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.checksums
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.counters
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.database
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.drop
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.dump
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.gunzip
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.restore
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.restoreOk
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.scalar
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Selected tables, excluded data and the content kinds of a MySQL dump. */
class MysqlDumpOptionsTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        private val SCRIPTS = listOf(
            "CREATE TABLE p (id INT NOT NULL PRIMARY KEY, label VARCHAR(10) NULL)",
            "CREATE TABLE ch (id INT NOT NULL AUTO_INCREMENT PRIMARY KEY, p_id INT NOT NULL, " +
                "CONSTRAINT fk_ch_p FOREIGN KEY (p_id) REFERENCES p (id)) AUTO_INCREMENT=100",
            "CREATE TABLE z (id INT NOT NULL PRIMARY KEY, v VARCHAR(10) NULL)",
            "INSERT INTO p VALUES (1, 'one'), (2, 'two')",
            "INSERT INTO ch (id, p_id) VALUES (5, 1), (6, 2)",
            "INSERT INTO z VALUES (1, 'z1')",
            "CREATE VIEW v AS SELECT id, p_id FROM ch",
        )

        private fun options(content: DumpContent = DumpContent.STRUCTURE_AND_DATA, tables: Set<String>? = null, excluded: Set<String> = emptySet(), keep: Boolean = false, db: String) =
            DumpOptions(content, tables?.map { TableRef(db, it) }?.toSet(), excluded.map { TableRef(db, it) }.toSet(), keep)

        /** The `CREATE TABLE` statement of [table] in [text]. */
        private fun createOf(text: String, table: String): String {
            val from = text.indexOf("CREATE TABLE $table (")
            check(from >= 0) { "no CREATE TABLE $table in the dump" }
            return text.substring(from, text.indexOf(";\n", from))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `selected tables leave out the others and the views and drop a foreign key to an unselected table`(image: String, @TempDir dir: Path) {
        val db = database(image) { SCRIPTS }
        var target: String? = null
        try {
            val out = dir.resolve("d.sql.gz")
            val result = dump(image, db, options(tables = setOf("ch"), db = db), out)
            val text = gunzip(out)
            assertEquals(1, result.tables)
            assertEquals(1, result.tablesWithData)
            assertTrue("CREATE TABLE ch (" in text)
            assertFalse("CREATE TABLE p (" in text || "CREATE TABLE z (" in text || "INSERT INTO `p`" in text, text)
            assertFalse("CREATE VIEW" in text, text)
            assertFalse("FOREIGN KEY" in text, text)
            target = restore(image, out)
            assertEquals("2", scalar(image, target, "SELECT COUNT(*) FROM ch"))
            assertEquals("1", scalar(image, target, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = '$target'"))
        } finally {
            drop(image, db, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a foreign key to an unselected table is kept with the flag`(image: String, @TempDir dir: Path) {
        val db = database(image) { SCRIPTS }
        try {
            val out = dir.resolve("d.sql.gz")
            dump(image, db, options(tables = setOf("ch"), keep = true, db = db), out)
            val text = gunzip(out)
            assertTrue("ADD CONSTRAINT fk_ch_p FOREIGN KEY (p_id) REFERENCES p (id)" in text, text)
            assertFalse("CREATE TABLE p (" in text, text)
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `data excluded keeps the structure and writes neither rows nor counter`(image: String, @TempDir dir: Path) {
        val db = database(image) { SCRIPTS }
        var target: String? = null
        try {
            val out = dir.resolve("d.sql.gz")
            val result = dump(image, db, options(excluded = setOf("ch"), db = db), out)
            val text = gunzip(out)
            assertEquals(3, result.tables)
            assertEquals(2, result.tablesWithData)
            assertEquals(3L, result.rows)
            assertFalse("INSERT INTO `ch`" in text, text)
            assertTrue("INSERT INTO `p`" in text && "INSERT INTO `z`" in text)
            assertFalse("AUTO_INCREMENT=" in createOf(text, "ch"), createOf(text, "ch"))
            target = restore(image, out)
            assertEquals("0", scalar(image, target, "SELECT COUNT(*) FROM ch"))
            assertEquals("2", scalar(image, target, "SELECT COUNT(*) FROM p"))
            assertTrue(counters(image, target)["ch"] != "100", "the counter of ch must not travel")
            assertEquals("1", scalar(image, target, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = '$target' AND TABLE_TYPE = 'VIEW'"))
        } finally {
            drop(image, db, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `content data does not count a table without data as in the file`(image: String, @TempDir dir: Path) {
        val db = database(image) { SCRIPTS }
        try {
            val out = dir.resolve("d.sql.gz")
            val result = dump(image, db, options(DumpContent.DATA, excluded = setOf("ch"), db = db), out)
            val text = gunzip(out)
            assertEquals(2, result.tables)
            assertEquals(2, result.tablesWithData)
            assertFalse("INSERT INTO `ch`" in text || "ALTER TABLE `ch`" in text, text)
            assertTrue("INSERT INTO `p`" in text && "INSERT INTO `z`" in text, text)
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `content structure writes no INSERT and no counter`(image: String, @TempDir dir: Path) {
        val db = database(image) { SCRIPTS }
        var target: String? = null
        try {
            val out = dir.resolve("d.sql.gz")
            val result = dump(image, db, options(DumpContent.STRUCTURE, db = db), out)
            val text = gunzip(out)
            assertEquals(3, result.tables)
            assertEquals(0, result.tablesWithData)
            assertEquals(0L, result.rows)
            assertFalse("INSERT INTO" in text, text)
            assertFalse("AUTO_INCREMENT=" in text, text)
            target = restore(image, out)
            for (t in listOf("p", "ch", "z")) assertEquals("0", scalar(image, target, "SELECT COUNT(*) FROM $t"))
            assertEquals("0", scalar(image, target, "SELECT COUNT(*) FROM v"))
        } finally {
            drop(image, db, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `content data restores into a structure only restore of the same database`(image: String, @TempDir dir: Path) {
        val db = database(image) { SCRIPTS }
        var target: String? = null
        try {
            val structure = dir.resolve("s.sql.gz")
            dump(image, db, options(DumpContent.STRUCTURE, db = db), structure)
            target = restore(image, structure)

            val data = dir.resolve("d.sql.gz")
            val result = dump(image, db, options(DumpContent.DATA, db = db), data)
            val text = gunzip(data)
            assertEquals(3, result.tables)
            assertEquals(3, result.tablesWithData)
            assertFalse("CREATE " in text, text)
            assertTrue("INSERT INTO `ch`" in text && "ALTER TABLE `ch` AUTO_INCREMENT=100;" in text, text)
            restoreOk(image, target, data)

            val tables = listOf("ch", "p", "z")
            assertEquals(checksums(image, db, tables), checksums(image, target, tables))
            assertEquals(counters(image, db), counters(image, target))
            assertEquals("100", counters(image, target)["ch"])
        } finally {
            drop(image, db, target)
        }
    }
}
