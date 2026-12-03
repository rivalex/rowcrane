package dev.rowcrane.engine.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ModelTest {

    private fun column(name: String = "id") =
        ColumnDef(name, "integer", true, null, null, null, null, null)

    private fun table(schema: String = "public", name: String = "t") =
        TableDef(schema, name, null, null, false, listOf(column()), null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

    private fun schema(name: String = "public") =
        SchemaDef(name, null, null, emptyList(), emptyList(), emptyList())

    @Test
    fun `schema requires a name`() {
        assertThrows<IllegalArgumentException> { schema(" ") }
    }

    @Test
    fun `table requires a name`() {
        assertThrows<IllegalArgumentException> { table(name = "") }
    }

    @Test
    fun `column requires a name`() {
        assertThrows<IllegalArgumentException> { column(" ") }
    }

    @Test
    fun `key constraint requires a name`() {
        assertThrows<IllegalArgumentException> { KeyConstraint("", listOf("id"), false, false) }
    }

    @Test
    fun `equality is structural`() {
        assertEquals(SchemaModel(listOf(schema())), SchemaModel(listOf(schema())))
        assertEquals(table(), table())
        assertEquals(column(), column())
    }

    @Test
    fun `new optional fields default to the PostgreSQL meaning`() {
        val c = column()
        assertEquals(null, c.charset)
        assertEquals(false, c.autoIncrement)
        assertEquals(null, c.onUpdate)
        assertEquals(false, c.invisible)
        val t = table()
        assertEquals(null, t.engine)
        assertEquals(null, t.charset)
        assertEquals(null, t.collation)
        assertEquals(null, t.options)
        val i = IndexDef("i", "CREATE INDEX i ON t (a)")
        assertEquals(false, i.unique)
        assertEquals(null, i.kind)
        assertEquals(null, i.method)
        assertEquals(emptyList<IndexPart>(), i.parts)
        assertEquals(true, i.visible)
        assertEquals(null, i.comment)
        val v = ViewDef("public", "v", null, null, "SELECT 1")
        assertEquals(null, v.checkOption)
        assertEquals(null, v.security)
    }

    @Test
    fun `index part needs exactly one of column and expression`() {
        assertThrows<IllegalArgumentException> { IndexPart("a", "lower(a)", null, false) }
        assertThrows<IllegalArgumentException> { IndexPart(null, null, null, false) }
        IndexPart("a", null, 10, true)
        IndexPart(null, "lower(a)", null, false)
    }

    @Test
    fun `index needs a definition or key parts`() {
        assertThrows<IllegalArgumentException> { IndexDef("i", "") }
        IndexDef("i", "", parts = listOf(IndexPart("a", null, null, false)))
    }
}
