package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.ALL
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.atLeast
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.MARKER
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.checksums
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.connect
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.database
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.drop
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.dump
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.gunzip
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.newDatabase
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.note
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.pathExists
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.removeInContainer
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.restore
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.restoreInto
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.restoreOk
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.touchInContainer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Names and values that would run a shell command if the `mysql` client saw them at the start of a line, or closed a
 * string early. The marker file must not exist in the container afterwards.
 */
class MysqlDumpHostileTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        private const val BANG = "a\n\\! touch $MARKER"
        private const val SYSTEM = "a\nsystem touch $MARKER"
        private const val VALUE = "中' 中\\! touch $MARKER #"

        private fun quoted(name: String) = "`" + name.replace("`", "``") + "`"

        private fun gz(path: Path, text: String) {
            GZIPOutputStream(Files.newOutputStream(path)).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        }
    }

    /** Sensitivity of every test below: the container's `mysql` client does run a command at the start of a line. */
    @ParameterizedTest
    @MethodSource("images")
    fun `the marker check sees a file and the client runs a bang command and a system command`(image: String, @TempDir dir: Path) {
        removeInContainer(image, MARKER)
        assertFalse(pathExists(image, MARKER), "absent before")
        touchInContainer(image, MARKER)
        assertTrue(pathExists(image, MARKER), "present after a touch")
        removeInContainer(image, MARKER)
        assertFalse(pathExists(image, MARKER))

        for ((label, line) in listOf("bang" to "\\! touch $MARKER", "system" to "system touch $MARKER")) {
            val file = dir.resolve("$label.sql.gz")
            gz(file, "SELECT 1;\n$line\n")
            val db = newDatabase(image)
            try {
                restoreOk(image, db, file)
                assertTrue(pathExists(image, MARKER), "the client must run the $label command, else the absence in the other tests proves nothing")
            } finally {
                removeInContainer(image, MARKER)
                drop(image, db)
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `hostile table column index and constraint names and a hostile value restore without running anything`(image: String, @TempDir dir: Path) {
        removeInContainer(image, MARKER)
        val db = database(image) {
            listOf(
                "CREATE TABLE ${quoted(BANG)} (${quoted(BANG)} INT NOT NULL PRIMARY KEY, ${quoted(SYSTEM)} VARCHAR(200) NULL, " +
                    "v VARCHAR(200) NULL, KEY ${quoted(SYSTEM)} (${quoted(SYSTEM)}))",
                "CREATE TABLE ${quoted(SYSTEM)} (${quoted(SYSTEM)} INT NOT NULL PRIMARY KEY, ${quoted(BANG)} VARCHAR(100) NULL, par INT NULL, " +
                    "CONSTRAINT ${quoted(BANG)} FOREIGN KEY (par) REFERENCES ${quoted(SYSTEM)} (${quoted(SYSTEM)}))",
            )
        }
        var target: String? = null
        try {
            connect(image, db).use { c ->
                c.prepareStatement("INSERT INTO ${quoted(BANG)} VALUES (?, ?, ?)").use { st ->
                    st.setInt(1, 1); st.setString(2, "system touch $MARKER"); st.setString(3, VALUE); st.executeUpdate()
                    st.setInt(1, 2); st.setString(2, "\n\\! touch $MARKER"); st.setString(3, "\nsystem touch $MARKER\n"); st.executeUpdate()
                }
                c.prepareStatement("INSERT INTO ${quoted(SYSTEM)} VALUES (?, ?, ?)").use { st ->
                    st.setInt(1, 1); st.setString(2, BANG); st.setNull(3, java.sql.Types.INTEGER); st.executeUpdate()
                    st.setInt(1, 2); st.setString(2, VALUE); st.setInt(3, 1); st.executeUpdate()
                }
            }
            val out = dir.resolve("d.sql.gz")
            dump(image, db, ALL, out)
            target = restore(image, out)

            val values = connect(image, target).use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT v FROM ${quoted(BANG)} ORDER BY ${quoted(BANG)}").use { rs ->
                        val list = ArrayList<String>()
                        while (rs.next()) list.add(rs.getString(1))
                        list
                    }
                }
            }
            assertEquals(listOf(VALUE, "\nsystem touch $MARKER\n"), values)
            assertEquals(checksums(image, db, listOf(BANG, SYSTEM)), checksums(image, target, listOf(BANG, SYSTEM)))
            assertFalse(pathExists(image, MARKER), "a command of the dump ran in the container")
        } finally {
            removeInContainer(image, MARKER)
            drop(image, db, target)
        }
    }

    /** Settles the question of the header line `-- database: <name>` for a database name with a line break and a command. */
    @ParameterizedTest
    @MethodSource("images")
    fun `a hostile database name in the header runs nothing`(image: String, @TempDir dir: Path) {
        removeInContainer(image, MARKER)
        val hostile = "h\n\\! touch $MARKER"
        val qualified = quoted(hostile)
        MysqlServers.rawConnection(image).use { c ->
            c.createStatement().use {
                it.execute("CREATE DATABASE $qualified CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
            }
            c.createStatement().use { it.execute("CREATE TABLE $qualified.t (id INT NOT NULL PRIMARY KEY, v VARCHAR(50))") }
            c.createStatement().use { it.execute("INSERT INTO $qualified.t VALUES (1, 'one')") }
            c.createStatement().use { it.execute("CREATE VIEW $qualified.vw AS SELECT id FROM $qualified.t") }
        }
        var target: String? = null
        try {
            val out = dir.resolve("d.sql.gz")
            dump(image, hostile, ALL, out)
            val text = gunzip(out)
            val header = text.lines().filter { "database:" in it }
            note("hostile database name on $image: header line(s) = $header")
            assertEquals(1, header.size, header.toString())
            assertTrue(header.single().startsWith("-- "), header.single())
            // No line of the file may start with the shell command of the name.
            assertTrue(text.lines().none { it.startsWith("\\!") || it.startsWith("system") }, text)

            target = restore(image, out)
            assertEquals("one", MysqlDumpSupport.scalar(image, target, "SELECT v FROM t WHERE id = 1"))
            assertEquals("1", MysqlDumpSupport.scalar(image, target, "SELECT COUNT(*) FROM vw"))
            assertFalse(pathExists(image, MARKER), "the database name ran in the container")
        } finally {
            removeInContainer(image, MARKER)
            drop(image, hostile, target)
        }
    }

    /**
     * Expressions written from the catalog (generation expression, expression default, CHECK, functional index part)
     * with a string literal holding a quote, a backslash and lines that the `mysql` client would run as commands.
     */
    @ParameterizedTest
    @MethodSource("images")
    fun `hostile string literals in expressions restore without running anything`(image: String, @TempDir dir: Path) {
        assumeTrue(atLeast(image, 8, 0, 16), "expression defaults, CHECK and functional indexes need 8.0.16")
        removeInContainer(image, MARKER)
        val literal = """'x''\\\n\\! touch $MARKER\nsystem touch $MARKER'"""
        val db = database(image) {
            listOf(
                "CREATE TABLE e (id INT NOT NULL PRIMARY KEY, a VARCHAR(200) NULL DEFAULT (CONCAT('d', $literal)), " +
                    "g VARCHAR(400) GENERATED ALWAYS AS (CONCAT(IFNULL(a, ''), $literal)) STORED, " +
                    "CONSTRAINT ck CHECK (a <> $literal), KEY fx ((CONCAT(a, $literal))))",
                "INSERT INTO e (id, a) VALUES (1, 'ok')",
                "INSERT INTO e (id) VALUES (2)",
            )
        }
        var target: String? = null
        try {
            val out = dir.resolve("d.sql.gz")
            dump(image, db, ALL, out)
            target = restore(image, out)
            fun create(database: String): String = connect(image, database).use { c ->
                c.createStatement().use { st -> st.executeQuery("SHOW CREATE TABLE e").use { rs -> rs.next(); rs.getString(2) } }
            }
            fun rows(database: String): List<String> = connect(image, database).use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT CONCAT_WS('|', id, a, g) FROM e ORDER BY id").use { rs ->
                        val list = ArrayList<String>()
                        while (rs.next()) list.add(rs.getString(1))
                        list
                    }
                }
            }
            assertEquals(create(db), create(target))
            assertEquals(rows(db), rows(target))
            assertTrue(rows(target)[1].contains("\\\n\\! touch"), rows(target).toString())
            assertFalse(pathExists(image, MARKER), "a command of the dump ran in the container")
        } finally {
            removeInContainer(image, MARKER)
            drop(image, db, target)
        }
    }
}
