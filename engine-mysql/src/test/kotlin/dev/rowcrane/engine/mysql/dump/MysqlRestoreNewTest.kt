package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreDataException
import dev.rowcrane.engine.core.dump.RestoreStatementException
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.drop
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Flag
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.NEVER_ASKED
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Recorder
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.SlowTable
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.fixture
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.newName
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.reference
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.schemas
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.session
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.unusualSession
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Clock
import java.util.Properties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Restore into a new database, on every image. */
class MysqlRestoreNewTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        /** The value of the key that the third row of [duplicateDump] repeats. */
        private const val SECRET = "4242"

        /** A dump whose third row repeats the primary key of its first row (the key is part of the `CREATE TABLE`). */
        private fun duplicateDump(dir: Path): Path {
            val rows = listOf(
                listOf(SECRET, "Ada", "ada@example.org"),
                listOf("2", "Bob", "bob@example.org"),
                listOf(SECRET, "Cy", "cy@example.org"),
            )
            val text = MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, listOf(MysqlDumpFixtures.Data(MysqlDumpFixtures.CUSTOMERS, rows, 4)))
            return MysqlDumpFixtures.write(dir, "dup.sql.gz", text)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump restores into a new database with the same content and the session is back`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir)
        val name = newName()
        var ref: String? = null
        try {
            ref = reference(image, f.file)
            MysqlServers.rawConnection(image).use { server ->
                unusualSession(server)
                val before = session(server)
                val progress = Recorder()
                val result = MysqlRestore.intoNewDatabase(server, name, f.file, f.inventory, progress, Flag(), NEVER_ASKED, Clock.systemUTC())

                assertEquals(name, result.database)
                assertEquals(f.inventory.tables.size, result.tables)
                assertEquals(f.inventory.rowsPerTable.values.sum(), result.rows)
                assertTrue(result.orphans.isEmpty())
                assertNull(result.backup)
                assertEquals(before, session(server))
                assertEquals(f.inventory.rowsPerTable.values.sum(), progress.rows)
                assertEquals(f.inventory.rowsPerTable.size, progress.tables.size)
                assertEquals(f.inventory.rowsPerTable.size, progress.tables.map { it.first }.toSet().size)
                assertEquals(listOf(1, 2), progress.tables.take(2).map { it.second })
                assertEquals(listOf("checks", "structure", "data", "constraints"), progress.phases.distinct())
                assertNotNull(progress.lastRead)
                assertEquals(progress.lastRead!!.second, progress.lastRead!!.first)
            }
            MysqlRestoreLoadSupport.assertLikeSource(image, f.source, name, ref)
        } finally {
            drop(image, f.source, name, ref)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a duplicate value names the table and the row and never the value, and the new database is gone`(image: String, @TempDir dir: Path) {
        val file = duplicateDump(dir)
        val inventory = MysqlDumpReader.inventory(file)
        val name = newName()
        try {
            MysqlServers.rawConnection(image).use { server ->
                unusualSession(server)
                val before = session(server)
                val failure = assertThrows(RestoreDataException::class.java) {
                    MysqlRestore.intoNewDatabase(server, name, file, inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
                }
                assertEquals(TableRef(null, "customers"), failure.table)
                assertEquals(3L, failure.row)
                assertNull(failure.column)
                assertNull(failure.leftOverDatabase)
                assertNull(failure.cause)
                assertTrue(failure.suppressed.isEmpty())
                assertFalse(failure.message!!.contains(SECRET), failure.message)
                assertFalse(name in schemas(image))
                assertEquals(before, session(server))
            }
        } finally {
            drop(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a duplicate value of a unique index names the statement and never the value`(image: String, @TempDir dir: Path) {
        // The unique index of `customers` is added after the data: its duplicate is a failed ALTER TABLE.
        val rows = listOf(listOf("1", "Ada", "dup-secret@example.org"), listOf("2", "Bob", "dup-secret@example.org"))
        val text = MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, listOf(MysqlDumpFixtures.Data(MysqlDumpFixtures.CUSTOMERS, rows, 3)))
        val file = MysqlDumpFixtures.write(dir, "dup-index.sql.gz", text)
        val inventory = MysqlDumpReader.inventory(file)
        val name = newName()
        try {
            MysqlServers.rawConnection(image).use { server ->
                val failure = assertThrows(RestoreStatementException::class.java) {
                    MysqlRestore.intoNewDatabase(server, name, file, inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
                }
                assertEquals("ADD_INDEXES", failure.kind)
                assertEquals("customers", failure.objectName)
                assertFalse(failure.message!!.contains("dup-secret"), failure.message)
                assertNull(failure.cause)
                assertFalse(name in schemas(image))
            }
        } finally {
            drop(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel while a statement waits leaves no new database and the session back`(image: String, @TempDir dir: Path) {
        val file = MysqlDumpFixtures.write(
            dir,
            "c.sql.gz",
            MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, MysqlDumpFixtures.whole()),
        )
        val inventory = MysqlDumpReader.inventory(file)
        val name = newName()
        val flag = Flag()
        try {
            MysqlServers.rawConnection(image).use { server ->
                unusualSession(server)
                val before = session(server)
                val progress = Recorder()
                val slow = SlowTable(image, flag)
                progress.onTable = { table -> if (table == "customers") slow.lock(name, table) }
                assertThrows(RestoreCancelledException::class.java) {
                    MysqlRestore.intoNewDatabase(server, name, file, inventory, progress, flag, NEVER_ASKED, Clock.systemUTC())
                }
                assertFalse(name in schemas(image))
                assertEquals(before, session(server))
            }
        } finally {
            drop(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a blocker stops the restore before anything is created`(image: String, @TempDir dir: Path) {
        val f = fixture(image, dir)
        val taken = newName()
        try {
            MysqlServers.rawConnection(image).use { server ->
                MysqlRestoreTestSupport.execute(server, "CREATE DATABASE `$taken`")
                val before = schemas(image)
                val blocked = assertThrows(RestoreBlockedException::class.java) {
                    MysqlRestore.intoNewDatabase(server, taken, f.file, f.inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
                }
                assertEquals(listOf(BlockerKind.DATABASE_EXISTS), blocked.blockers.map { it.kind })
                assertEquals(before, schemas(image))
            }
        } finally {
            drop(image, f.source, taken)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a connection that allows several statements in one call is refused before anything is created`(image: String, @TempDir dir: Path) {
        val file = duplicateDump(dir)
        val inventory = MysqlDumpReader.inventory(file)
        val name = newName()
        val server = MysqlServers.container(image)
        val base = "jdbc:mysql://${server.host}:${server.firstMappedPort}/test"
        val before = schemas(image)
        // The option in the URL, and the option as a property that the URL does not show.
        val inUrl = DriverManager.getConnection("$base?allowMultiQueries=true", server.username, server.password)
        val inProperties = DriverManager.getConnection(
            base,
            Properties().apply { setProperty("user", server.username); setProperty("password", server.password); setProperty("allowMultiQueries", "true") },
        )
        for (connection in listOf(inUrl, inProperties)) {
            connection.use {
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    MysqlRestore.intoNewDatabase(it, name, file, inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
                }
                assertTrue(failure.message!!.contains("allowMultiQueries"), failure.message)
            }
        }
        assertEquals(before, schemas(image))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a connection with auto-commit off is refused`(image: String, @TempDir dir: Path) {
        val file = duplicateDump(dir)
        val inventory = MysqlDumpReader.inventory(file)
        MysqlServers.rawConnection(image).use { server ->
            server.autoCommit = false
            assertThrows(IllegalArgumentException::class.java) {
                MysqlRestore.intoNewDatabase(server, newName(), file, inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a connection that does not send UTF-8 is refused before any dump statement and the new database is gone`(image: String, @TempDir dir: Path) {
        val file = duplicateDump(dir)
        val inventory = MysqlDumpReader.inventory(file)
        val name = newName()
        val server = MysqlServers.container(image)
        val before = schemas(image)
        val latin = DriverManager.getConnection(
            "jdbc:mysql://${server.host}:${server.firstMappedPort}/test",
            Properties().apply {
                setProperty("user", server.username)
                setProperty("password", server.password)
                setProperty("characterEncoding", "ISO-8859-1")
            },
        )
        val recorder = Recorder()
        latin.use {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                MysqlRestore.intoNewDatabase(it, name, file, inventory, recorder, Flag(), NEVER_ASKED, Clock.systemUTC())
            }
            assertTrue(failure.message!!.contains("UTF-8"), failure.message)
        }
        // Not one statement of the dump ran: the load stopped at the probe that follows the first line of the file.
        assertTrue(recorder.statements.isEmpty(), recorder.statements.toString())
        assertEquals(before, schemas(image))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table named with braces is created and filled, the statements are sent without escape processing`(image: String, @TempDir dir: Path) {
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
        val name = newName()
        try {
            val result = MysqlServers.rawConnection(image).use { server ->
                MysqlRestore.intoNewDatabase(server, name, file, inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
            }
            assertEquals(1, result.tables)
            assertEquals(listOf("{fn x}"), MysqlRestoreLoadSupport.objects(image, name))
            // The test's own query names the table with braces: it must not process escapes either.
            val stored = MysqlDumpSupport.connect(image, name).use { c ->
                c.createStatement().use { st ->
                    st.setEscapeProcessing(false)
                    st.executeQuery("SELECT id, name FROM `{fn x}`").use { rs ->
                        rs.next()
                        rs.getString(1) + "|" + rs.getString(2)
                    }
                }
            }
            assertEquals("1|Ada", stored)
        } finally {
            drop(image, name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a failed statement outside the data names its kind and table`(image: String, @TempDir dir: Path) {
        // A table the server refuses: ENGINE=MEMORY with a TEXT column (the second table, `order`).
        val text = MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, MysqlDumpFixtures.whole())
        val file = MysqlDumpFixtures.write(dir, "e.sql.gz", text.replace("ENGINE=InnoDB", "ENGINE=MEMORY"))
        val inventory = MysqlDumpReader.inventory(file)
        val name = newName()
        try {
            MysqlServers.rawConnection(image).use { server ->
                val failure = assertThrows(RestoreStatementException::class.java) {
                    MysqlRestore.intoNewDatabase(server, name, file, inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC())
                }
                assertEquals("CREATE_TABLE", failure.kind)
                assertEquals("order", failure.objectName)
                assertFalse(name in schemas(image))
            }
        } finally {
            drop(image, name)
        }
    }
}
