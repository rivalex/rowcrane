package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncPreviewRulesTest {

    private val all = setOf(Operation.INSERT, Operation.UPDATE, Operation.DELETE)
    private val noDelete = setOf(Operation.INSERT, Operation.UPDATE)
    private val columns = layoutOf("a", "id", "name", "doc")

    private fun request(operations: Set<Operation>, excluded: Map<String, Set<List<Any?>>> = emptyMap()) =
        SyncRequest("s", "sdb", "public", "t", "tdb", "public", operations, listOf(table("a")), excluded)

    private fun preview(changes: List<Change>) =
        Preview(listOf(TablePreview("a", changes, TableCounts(changes.size, 0, 0), 0, 0, 0)), "fp")

    private fun text(
        confirmation: Confirmation,
        engine: Engine = Engine.POSTGRESQL,
        database: String? = "shop",
        schema: String = "public",
        request: SyncRequest = request(noDelete),
        preview: Preview = preview(listOf(Insert(listOf(1), listOf(1)))),
    ) = SyncPreviewRules.confirmationText(
        confirmation, engine, "Prod DB", database, schema, "default", "Production", request, preview,
    )

    @Test
    fun `an update shows the changed columns with the target and the source value`() {
        val update = Update(listOf(1), listOf(1, "old", "d"), listOf(1, "new", "d"), listOf("name"))
        assertEquals(
            listOf(DetailLine("name", "old", "new", hasTarget = true, hasSource = true)),
            SyncPreviewRules.detail(update, columns),
        )
    }

    @Test
    fun `an insert shows the source values and a delete the target values`() {
        val insert = SyncPreviewRules.detail(Insert(listOf(1), listOf(1, "n", null)), columns)
        assertEquals(listOf("id", "name", "doc"), insert.map { it.column })
        assertTrue(insert.all { it.hasSource && !it.hasTarget })
        assertEquals(listOf<Any?>(1, "n", null), insert.map { it.source })
        val delete = SyncPreviewRules.detail(Delete(listOf(2), listOf(2, "x", "y")), columns)
        assertTrue(delete.all { it.hasTarget && !it.hasSource })
        assertEquals(listOf<Any?>(2, "x", "y"), delete.map { it.target })
    }

    @Test
    fun `a value without a column name is left out`() {
        assertEquals(2, SyncPreviewRules.detail(Insert(listOf(1), listOf(1, "n", "d", "extra")), layoutOf("a", "id", "name")).size)
        assertTrue(SyncPreviewRules.detail(Update(listOf(1), listOf(1), listOf(1), listOf("gone")), columns).isEmpty())
    }

    @Test
    fun `a JSON column is read from its original text, after the columns, and not from the normalized form`() {
        // Row layout: id, doc (normalized), note, then the original text of each JSON column.
        val layout = layoutOf("a", "id", "doc", "note", "extra", json = setOf("doc", "extra"))
        val before = listOf(1, "{\"a\":1}", "n1", "{\"x\":1}", "{ \"a\" : 1 }", "{ \"x\" : 1 }")
        val after = listOf(1, "{\"a\":2}", "n2", "{\"x\":1}", "{ \"a\" : 2 }", "{ \"x\" : 1 }")
        val update = SyncPreviewRules.detail(Update(listOf(1), before, after, listOf("doc", "note")), layout)
        assertEquals("{ \"a\" : 1 }", update[0].target)
        assertEquals("{ \"a\" : 2 }", update[0].source)
        assertEquals("n1", update[1].target)
        val insert = SyncPreviewRules.detail(Insert(listOf(1), after), layout)
        assertEquals(listOf<Any?>(1, "{ \"a\" : 2 }", "n2", "{ \"x\" : 1 }"), insert.map { it.source })
        val delete = SyncPreviewRules.detail(Delete(listOf(1), before), layout)
        assertEquals("{ \"a\" : 1 }", delete[1].target)
    }

    @Test
    fun `values read as text with null empty or NULL and bytes in hex`() {
        assertEquals("", ValueText.plain(null))
        assertEquals("NULL", ValueText.display(null))
        assertEquals("", ValueText.display(""))
        assertEquals("0x00ff", ValueText.plain(byteArrayOf(0, 0xff.toByte())))
        assertEquals("12", ValueText.plain(12))
    }

    @Test
    fun `apply is enabled only when idle, not yet applied and something is left to write`() {
        assertTrue(SyncPreviewRules.canApply(running = false, comparing = false, applied = false, uncertain = false, changesToWrite = 1))
        assertFalse(SyncPreviewRules.canApply(running = true, comparing = false, applied = false, uncertain = false, changesToWrite = 1))
        assertFalse(SyncPreviewRules.canApply(running = false, comparing = true, applied = false, uncertain = false, changesToWrite = 1))
        assertFalse(SyncPreviewRules.canApply(running = false, comparing = false, applied = true, uncertain = false, changesToWrite = 1))
        assertFalse(SyncPreviewRules.canApply(running = false, comparing = false, applied = false, uncertain = true, changesToWrite = 1))
        assertFalse(SyncPreviewRules.canApply(running = false, comparing = false, applied = false, uncertain = false, changesToWrite = 0))
    }

    @Test
    fun `compare is enabled only when nothing runs and no compare is in progress`() {
        assertTrue(SyncPreviewRules.canCompare(running = false, comparing = false))
        assertFalse(SyncPreviewRules.canCompare(running = true, comparing = false))
        assertFalse(SyncPreviewRules.canCompare(running = false, comparing = true))
        assertFalse(SyncPreviewRules.canCompare(running = true, comparing = true))
    }

    @Test
    fun `the result line of an applied apply names the counts and the undo script, in the info colour`() {
        val line = SyncPreviewRules.resultLine(
            ApplyResult.Applied(linkedMapOf("a" to TableCounts(1, 2, 3)), Path.of("/u/x.sql.gz"), 10),
        )!!
        assertEquals("preview.result.applied", line.key)
        assertEquals(listOf("a +1 ~2 -3", "/u/x.sql.gz"), line.args)
        assertEquals(OutcomeSeverity.INFO, line.severity)
    }

    @Test
    fun `an uncertain commit shows its text in the error colour and the other outcomes show no result line`() {
        val line = SyncPreviewRules.resultLine(ApplyResult.CommitUncertain(Path.of("/u/x.sql.gz")))!!
        assertEquals("error.sync.commit.uncertain", line.key)
        assertEquals(listOf("/u/x.sql.gz"), line.args)
        assertEquals(OutcomeSeverity.ERROR, line.severity)
        assertNull(SyncPreviewRules.resultLine(ApplyResult.Changed(Preview(emptyList(), "x"))))
        assertNull(SyncPreviewRules.resultLine(ApplyResult.LockTimeout))
    }

    @Test
    fun `the database named is the MySQL schema, and on PostgreSQL the database without a fallback to the schema`() {
        assertEquals("shop_schema", SyncPreviewRules.databaseName(Engine.MYSQL, "other", "shop_schema"))
        assertEquals("shop_schema", SyncPreviewRules.databaseName(Engine.MYSQL, null, "shop_schema"))
        assertEquals("shop", SyncPreviewRules.databaseName(Engine.POSTGRESQL, "shop", "public"))
        assertNull(SyncPreviewRules.databaseName(Engine.POSTGRESQL, null, "public"))
    }

    @Test
    fun `no text when no confirmation is needed`() {
        assertNull(text(Confirmation.NONE))
    }

    @Test
    fun `the production confirmation names data source, database, environment and the number of changes`() {
        val changes = List(3) { Insert(listOf(it), listOf(it)) }
        val t = text(Confirmation.CONFIRM, preview = preview(changes))!!
        assertEquals("dialog.sync.apply.confirm", t.key)
        assertEquals(listOf("Prod DB", "shop", "Production", "3", "0", "0", "shop"), t.args)
    }

    @Test
    fun `a PostgreSQL target without a database shows the label and not the schema name`() {
        val t = text(Confirmation.CONFIRM, database = null, schema = "public")!!
        assertEquals("default", t.args[1])
    }

    @Test
    fun `a MySQL confirmation names the schema the user chose`() {
        val t = text(Confirmation.CONFIRM, engine = Engine.MYSQL, database = "mysql", schema = "shop")!!
        assertEquals("shop", t.args[1])
    }

    @Test
    fun `changes not listed in the preview are counted and switch the key`() {
        val changes = List(PREVIEW_ROW_LIMIT + 5) { Insert(listOf(it), listOf(it)) }
        val t = text(Confirmation.CONFIRM, preview = preview(changes))!!
        assertEquals("dialog.sync.apply.confirm.unlisted", t.key)
        assertEquals((PREVIEW_ROW_LIMIT + 5).toString(), t.args[3])
        assertEquals("5", t.args[4])
    }

    @Test
    fun `excluded rows are not counted`() {
        val changes = List(4) { Insert(listOf(it), listOf(it)) }
        val t = text(
            Confirmation.CONFIRM,
            request = request(noDelete, mapOf("a" to setOf(listOf<Any?>(0), listOf<Any?>(1)))),
            preview = preview(changes),
        )!!
        assertEquals("2", t.args[3])
    }

    @Test
    fun `the delete confirmation outside production says that rows will be deleted and how many`() {
        val changes = listOf(Insert(listOf(1), listOf(1)), Delete(listOf(2), listOf(2)), Delete(listOf(3), listOf(3)))
        val t = text(Confirmation.CONFIRM, request = request(all, mapOf("a" to setOf(listOf<Any?>(3)))), preview = preview(changes))!!
        assertEquals("dialog.sync.apply.delete", t.key)
        assertEquals("2", t.args[3])
        assertEquals("1", t.args[5])
    }

    @Test
    fun `the typed confirmation carries the name to type and the delete count`() {
        val changes = listOf(Delete(listOf(2), listOf(2)))
        val t = text(Confirmation.TYPED_NAME, request = request(all), preview = preview(changes))!!
        assertEquals("dialog.sync.apply.typed", t.key)
        assertEquals(listOf("Prod DB", "shop", "Production", "1", "0", "1", "shop"), t.args)
    }
}
