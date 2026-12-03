package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.FileAlreadyExistsException
import java.sql.SQLException
import java.util.concurrent.CancellationException

class DumpMessagesTest {
    @Test
    fun `an existing file names the file`() {
        assertEquals(
            MessageText("notification.dump.exists", listOf("/tmp/a.sql.gz")),
            DumpMessages.failure(FileAlreadyExistsException("/tmp/a.sql.gz"), "shop"),
        )
    }

    @Test
    fun `unsupported objects are listed`() {
        assertEquals(
            MessageText("notification.dump.unsupported", listOf("shop", "views, triggers")),
            DumpMessages.failure(DumpUnsupportedException(listOf("views", "triggers")), "shop"),
        )
    }

    @Test
    fun `a cancel names the database`() {
        val expected = MessageText("notification.dump.cancelled", listOf("shop"))
        assertEquals(expected, DumpMessages.failure(DumpCancelledException(), "shop"))
        assertEquals(expected, DumpMessages.failure(CancellationException("x"), "shop"))
    }

    @Test
    fun `an SQL error is named by its SQLState only`() {
        assertEquals(
            MessageText("error.dump.sql", listOf("shop", "42P01")),
            DumpMessages.failure(SQLException("relation secret_table missing", "42P01"), "shop"),
        )
        assertEquals(MessageText("error.dump.sql", listOf("shop", "-")), DumpMessages.failure(SQLException("x"), "shop"))
    }

    @Test
    fun `any other error is named by its class and never by its message`() {
        val text = DumpMessages.failure(IllegalStateException("password=hunter2"), "shop")
        assertEquals(MessageText("error.dump.failed", listOf("shop", "IllegalStateException")), text)
        assertFalse(text.args.any { it.contains("hunter2") })
    }

    @Test
    fun `a success has the database, the path, the file size and the counts`() {
        assertEquals(
            MessageText("notification.dump.written", listOf("shop", "/tmp/a.sql.gz", "1.5 KB", "12", "10", "3400", "2.5")),
            DumpMessages.success("shop", "/tmp/a.sql.gz", 1536, 12, 10, 3400, 2500),
        )
    }

    @Test
    fun `a success with warnings adds a line naming the tables and is a warning`() {
        val lines = DumpMessages.successLines("shop", "/tmp/a.sql.gz", 1536, 12, 10, 3400, 2500, listOf("a", "b"))
        assertEquals(
            listOf(
                DumpMessages.success("shop", "/tmp/a.sql.gz", 1536, 12, 10, 3400, 2500),
                MessageText("notification.dump.warning.snapshot", listOf("a, b")),
            ),
            lines,
        )
        assertEquals(1, DumpMessages.successLines("shop", "p", 1, 1, 1, 1, 1, emptyList()).size)
        assertEquals(Severity.WARNING, DumpMessages.successSeverity(true))
        assertEquals(Severity.INFO, DumpMessages.successSeverity(false))
    }

    @Test
    fun `the file size is in bytes, KB, MB or GB with one decimal`() {
        fun size(bytes: Long) = DumpMessages.success("d", "p", bytes, 0, 0, 0, 0).args[2]
        assertEquals("0 B", size(0))
        assertEquals("1023 B", size(1023))
        assertEquals("1.0 KB", size(1024))
        assertEquals("1.0 MB", size(1024L * 1024))
        assertEquals("2.5 MB", size(2560L * 1024))
        assertEquals("1.0 GB", size(1024L * 1024 * 1024))
        assertEquals("3.2 GB", size((3.2 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun `every severity`() {
        assertEquals(Severity.INFO, DumpMessages.severity(DumpCancelledException()))
        assertEquals(Severity.INFO, DumpMessages.severity(CancellationException()))
        assertEquals(Severity.WARNING, DumpMessages.severity(FileAlreadyExistsException("f")))
        assertEquals(Severity.WARNING, DumpMessages.severity(DumpUnsupportedException(listOf("x"))))
        assertEquals(Severity.ERROR, DumpMessages.severity(SQLException("x", "42P01")))
        assertEquals(Severity.ERROR, DumpMessages.severity(RuntimeException("x")))
    }

    @Test
    fun `every template problem has its own key`() {
        val keys = TemplateProblem.entries.map { DumpMessages.templateProblemKey(it) }
        assertEquals(TemplateProblem.entries.size, keys.toSet().size)
        assertEquals("dialog.dump.error.template.character", DumpMessages.templateProblemKey(TemplateProblem.INVALID_CHARACTER))
        assertEquals("dialog.dump.error.template.suffix", DumpMessages.templateProblemKey(TemplateProblem.NOT_SQL_GZ))
    }

    @Test
    fun `a folder problem is blank, relative, missing or not a directory`() {
        assertEquals("dialog.dump.error.folder.blank", DumpMessages.folderProblem("  ", true, true))
        assertEquals("dialog.dump.error.folder.relative", DumpMessages.folderProblem("backups", true, true))
        assertEquals("dialog.dump.error.folder.missing", DumpMessages.folderProblem("/no/such", false, false))
        assertEquals("dialog.dump.error.folder.not.directory", DumpMessages.folderProblem("/tmp/file", true, false))
        assertNull(DumpMessages.folderProblem("/tmp", true, true))
    }

    private val orders = TableRef("public", "orders")

    @Test
    fun `nothing stored decodes to null and an empty value to an empty set`() {
        assertNull(DumpMessages.decodeExcluded(null))
        assertEquals(emptySet<TableRef>(), DumpMessages.decodeExcluded(""))
        assertEquals("", DumpMessages.encodeExcluded(emptySet()))
    }

    @Test
    fun `excluded tables survive a round trip`() {
        val tables = setOf(orders, TableRef(null, "users"), TableRef("a", "b"))
        assertEquals(tables, DumpMessages.decodeExcluded(DumpMessages.encodeExcluded(tables)))
    }

    @Test
    fun `names with tabs, newlines, backslashes and carriage returns survive a round trip`() {
        val tables = setOf(
            TableRef("sc\themate", "na\tme"),
            TableRef(null, "line1\nline2"),
            TableRef("s\r\n", "back\\slash\\t"),
            TableRef("N", "S"),
        )
        val stored = DumpMessages.encodeExcluded(tables)
        assertEquals(tables.size, stored.split('\n').size)
        assertEquals(tables, DumpMessages.decodeExcluded(stored))
    }

    @Test
    fun `the encoding does not depend on the order of the set`() {
        val a = linkedSetOf(orders, TableRef(null, "users"))
        val b = linkedSetOf(TableRef(null, "users"), orders)
        assertEquals(DumpMessages.encodeExcluded(a), DumpMessages.encodeExcluded(b))
    }

    @Test
    fun `a stored value that is not valid decodes to null`() {
        assertNull(DumpMessages.decodeExcluded("garbage"))
        assertNull(DumpMessages.decodeExcluded("X\tname"))
        assertNull(DumpMessages.decodeExcluded("N\tbad\\q"))
        assertNull(DumpMessages.decodeExcluded("N\ttrailing\\"))
        assertNull(DumpMessages.decodeExcluded("N\t"))
    }

    @Test
    fun `dump is enabled only when everything is fine`() {
        assertTrue(DumpMessages.canDump(true, null, null))
        assertFalse(DumpMessages.canDump(false, null, null))
        assertFalse(DumpMessages.canDump(true, TemplateProblem.BLANK, null))
        assertFalse(DumpMessages.canDump(true, null, "dialog.dump.error.folder.blank"))
        assertFalse(DumpMessages.canDump(true, null, null, false))
    }

    @Test
    fun `a failed table read with an SQL error names the SQLState`() {
        assertEquals(
            MessageText("error.dump.tables.sql", listOf("shop", "08006")),
            DumpMessages.tablesFailed(SQLException("boom", "08006"), "shop"),
        )
    }

    @Test
    fun `a failed table read with an SQL error without SQLState uses a hyphen`() {
        assertEquals(
            MessageText("error.dump.tables.sql", listOf("shop", "-")),
            DumpMessages.tablesFailed(SQLException("boom"), "shop"),
        )
    }

    @Test
    fun `a failed table read with another error names its class`() {
        assertEquals(
            MessageText("error.dump.tables.failed", listOf("shop", "IllegalStateException")),
            DumpMessages.tablesFailed(IllegalStateException("boom"), "shop"),
        )
    }

    @Test
    fun `a failed table read never carries the exception message`() {
        val marker = "SECRET-MARKER-123"
        listOf<Throwable>(SQLException(marker, "08006"), IllegalStateException(marker)).forEach {
            val text = DumpMessages.tablesFailed(it, "shop")
            assertFalse(text.key.contains(marker))
            assertTrue(text.args.none { arg -> arg.contains(marker) })
        }
    }

    @Test
    fun `a file whose size cannot be read gives the text with an unknown size`() {
        assertEquals(
            MessageText("notification.dump.written.size.unknown", listOf("shop", "/tmp/a.sql.gz", "12", "10", "3400", "2.5")),
            DumpMessages.success("shop", "/tmp/a.sql.gz", null, 12, 10, 3400, 2500),
        )
    }

    @Test
    fun `MySQL dumps the selected schema, not the URL database`() {
        assertEquals("rivalex", DumpMessages.dumpDatabase(Engine.MYSQL, null, "rivalex") { "diveraid" })
    }

    @Test
    fun `MySQL with nothing selected dumps the URL database`() {
        assertEquals("diveraid", DumpMessages.dumpDatabase(Engine.MYSQL, null, null) { "diveraid" })
    }

    @Test
    fun `MySQL with nothing selected and no URL database has no database`() {
        assertNull(DumpMessages.dumpDatabase(Engine.MYSQL, null, null) { null })
    }

    @Test
    fun `PostgreSQL dumps the selected database, never the schema`() {
        assertEquals("app", DumpMessages.dumpDatabase(Engine.POSTGRESQL, "app", "public") { "other" })
    }

    @Test
    fun `PostgreSQL with nothing selected dumps the URL database`() {
        assertEquals("app", DumpMessages.dumpDatabase(Engine.POSTGRESQL, null, null) { "app" })
    }

    @Test
    fun `dumpDatabases calls only the lambda of its engine`() {
        val boom = { error("not this engine") }
        assertEquals(
            listOf("a", "b"),
            DumpMessages.dumpDatabases(Engine.POSTGRESQL, { listOf("a", "b") }, boom),
        )
        assertEquals(
            listOf("x"),
            DumpMessages.dumpDatabases(Engine.MYSQL, boom) { listOf("x") },
        )
    }

    @Test
    fun `MySQL lists the tables of the dumped database without reading the catalog`() {
        var called = false
        val schemas = DumpMessages.tableSchemas(Engine.MYSQL, "rivalex") { called = true; listOf("x") }
        assertEquals(listOf("rivalex"), schemas)
        assertFalse(called)
    }

    @Test
    fun `PostgreSQL lists the tables of the schemas of the catalog`() {
        var called = false
        val schemas = DumpMessages.tableSchemas(Engine.POSTGRESQL, "app") { called = true; listOf("public", "audit") }
        assertEquals(listOf("public", "audit"), schemas)
        assertTrue(called)
    }

    @Test
    fun `MySQL remembers the tables without data per data source and database`() {
        assertEquals("dev.rowcrane.dump.data.excluded.v3.ds1.diveraid", DumpMessages.excludedKey(Engine.MYSQL, "ds1", "diveraid"))
        assertNotEquals(DumpMessages.excludedKey(Engine.MYSQL, "ds1", "diveraid"), DumpMessages.excludedKey(Engine.MYSQL, "ds1", "rivalex"))
        assertNotEquals(DumpMessages.excludedKey(Engine.MYSQL, "ds1", "app"), DumpMessages.excludedKey(Engine.MYSQL, "ds2", "app"))
    }

    @Test
    fun `PostgreSQL remembers the tables without data per data source and database`() {
        assertEquals("dev.rowcrane.dump.data.excluded.v3.ds1.app", DumpMessages.excludedKey(Engine.POSTGRESQL, "ds1", "app"))
        assertNotEquals(DumpMessages.excludedKey(Engine.POSTGRESQL, "ds1", "app"), DumpMessages.excludedKey(Engine.POSTGRESQL, "ds1", "other"))
        assertNotEquals(DumpMessages.excludedKey(Engine.POSTGRESQL, "ds1", "app"), DumpMessages.excludedKey(Engine.POSTGRESQL, "ds2", "app"))
    }
}
