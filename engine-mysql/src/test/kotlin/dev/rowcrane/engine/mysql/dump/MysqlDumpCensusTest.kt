package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.DumpUnsupportedException
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.ALL
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.database
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.drop
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.dump
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.note
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** The census: what the dump does not support stops it with the list, before any file exists. */
class MysqlDumpCensusTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        /** The first engine of [wanted] that `SHOW ENGINES` lists with support `YES` on the server of [image]. */
        private fun extraEngine(image: String): String {
            val available = MysqlServers.rawConnection(image).use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SHOW ENGINES").use { rs ->
                        val out = LinkedHashMap<String, String>()
                        while (rs.next()) out[rs.getString(1).uppercase()] = rs.getString(2)
                        out
                    }
                }
            }
            val wanted = listOf("ARCHIVE", "CSV", "BLACKHOLE")
            val engine = wanted.firstOrNull { available[it] == "YES" }
                ?: error("No engine of $wanted with support YES on $image: $available")
            note("census engine on $image: $engine (SHOW ENGINES YES: ${available.filterValues { it == "YES" }.keys})")
            return engine
        }
    }

    private fun assertRefused(image: String, db: String, dir: Path, expected: String) {
        val out = dir.resolve("d.sql.gz")
        val e = assertThrows(DumpUnsupportedException::class.java) { dump(image, db, ALL, out) }
        assertEquals(1, e.found.count { expected in it }, "expected the finding '$expected' once: ${e.found}")
        assertEquals(1, e.found.size, "the object is listed once and nothing else: ${e.found}")
        assertTrue(expected in e.message!!, e.message)
        assertFalse(Files.exists(out), "the file must not exist")
        Files.newDirectoryStream(dir).use { assertFalse(it.iterator().hasNext(), "no file at all in the directory") }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a database with only supported objects dumps`(image: String, @TempDir dir: Path) {
        val db = database(image) { listOf("CREATE TABLE t (id INT NOT NULL PRIMARY KEY)", "CREATE VIEW v AS SELECT id FROM t") }
        try {
            dump(image, db, ALL, dir.resolve("d.sql.gz"))
            assertTrue(Files.exists(dir.resolve("d.sql.gz")))
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a procedure stops the dump`(image: String, @TempDir dir: Path) {
        val db = database(image) { listOf("CREATE TABLE t (id INT)", "CREATE PROCEDURE the_proc() SELECT 1") }
        try {
            assertRefused(image, db, dir, "the_proc")
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a trigger stops the dump`(image: String, @TempDir dir: Path) {
        val db = database(image) {
            listOf("CREATE TABLE t (id INT, v INT)", "CREATE TRIGGER the_trigger BEFORE INSERT ON t FOR EACH ROW SET NEW.v = 1")
        }
        try {
            assertRefused(image, db, dir, "the_trigger")
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an event stops the dump`(image: String, @TempDir dir: Path) {
        val db = database(image) { listOf("CREATE TABLE t (id INT)", "CREATE EVENT the_event ON SCHEDULE EVERY 1 DAY DO SELECT 1") }
        try {
            assertRefused(image, db, dir, "the_event")
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a partitioned table stops the dump`(image: String, @TempDir dir: Path) {
        val db = database(image) { listOf("CREATE TABLE the_parts (id INT NOT NULL PRIMARY KEY) PARTITION BY HASH (id) PARTITIONS 2") }
        try {
            assertRefused(image, db, dir, "the_parts")
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table of an engine other than InnoDB MyISAM and MEMORY stops the dump`(image: String, @TempDir dir: Path) {
        val engine = extraEngine(image)
        val db = database(image) { listOf("CREATE TABLE the_other_engine (id INT NOT NULL) ENGINE=$engine") }
        try {
            assertRefused(image, db, dir, "the_other_engine")
        } finally {
            drop(image, db)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a view reading another database stops the dump`(image: String, @TempDir dir: Path) {
        val other = database(image) { listOf("CREATE TABLE o (id INT NOT NULL PRIMARY KEY)") }
        val db = database(image) { listOf("CREATE TABLE t (id INT)", "CREATE VIEW the_foreign_view AS SELECT id FROM `$other`.o") }
        try {
            assertRefused(image, db, dir, "the_foreign_view")
        } finally {
            drop(image, db, other)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `every unsupported object is named in the one refusal`(image: String, @TempDir dir: Path) {
        val db = database(image) {
            listOf(
                "CREATE TABLE t (id INT, v INT)",
                "CREATE PROCEDURE the_proc() SELECT 1",
                "CREATE TRIGGER the_trigger BEFORE INSERT ON t FOR EACH ROW SET NEW.v = 1",
                "CREATE EVENT the_event ON SCHEDULE EVERY 1 DAY DO SELECT 1",
            )
        }
        try {
            val out = dir.resolve("d.sql.gz")
            val e = assertThrows(DumpUnsupportedException::class.java) { dump(image, db, ALL, out) }
            note("census of procedure + trigger + event: ${e.found}")
            for (name in listOf("the_proc", "the_trigger", "the_event")) {
                assertEquals(1, e.found.count { name in it }, "$name once: ${e.found}")
            }
            assertEquals(3, e.found.size, e.found.toString())
            assertFalse(Files.exists(out), "the file must not exist")
            Files.newDirectoryStream(dir).use { assertFalse(it.iterator().hasNext(), "no file at all in the directory") }
        } finally {
            drop(image, db)
        }
    }
}
