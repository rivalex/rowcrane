package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.ColumnRef
import dev.rowcrane.engine.core.model.DdlObjectKind
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.SchemaDef
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.SequenceDef
import dev.rowcrane.engine.core.model.SequenceOptions
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.model.ViewDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PostgresObjectDdlTest {

    private val options = SequenceOptions("bigint", 1, 1, 1, Long.MAX_VALUE, 1, false)

    private fun table(name: String) = TableDef(
        "app", name, null, null, false,
        listOf(ColumnDef("id", "integer", true, null, null, null, null, null)),
        null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
    )

    private fun sequence(name: String, ownedBy: ColumnRef?) = SequenceDef("app", name, null, null, options, ownedBy)

    private val model = SchemaModel(
        listOf(
            SchemaDef(
                "app", null, null,
                tables = listOf(table("orders"), table("items")),
                views = listOf(ViewDef("app", "v", null, null, "SELECT 1")),
                sequences = listOf(
                    sequence("orders_id_seq", ColumnRef("app", "orders", "id")),
                    sequence("items_id_seq", ColumnRef("app", "items", "id")),
                    sequence("free_seq", null),
                ),
            ),
        ),
    )

    @Test
    fun `a table comes with its owned sequences only, in an order that runs on an empty schema`() {
        val text = PostgresObjectDdl.render(model, "app", DdlObjectKind.TABLE, "orders", DdlStyle.CLEAN)!!
        val create = text.indexOf("CREATE SEQUENCE app.orders_id_seq")
        val table = text.indexOf("CREATE TABLE app.orders")
        val owned = text.indexOf("ALTER SEQUENCE app.orders_id_seq OWNED BY app.orders.id;")
        assertTrue(create >= 0 && table > create && owned > table, text)
        assertTrue("items_id_seq" !in text)
        assertTrue("free_seq" !in text)
    }

    @Test
    fun `a table without owned sequences renders as the table alone`() {
        val bare = SchemaModel(listOf(model.schemas[0].copy(sequences = emptyList())))
        assertEquals(
            PostgresDdlRenderer.table(bare.schemas[0].tables[0], DdlStyle.FULL),
            PostgresObjectDdl.render(bare, "app", DdlObjectKind.TABLE, "orders", DdlStyle.FULL),
        )
    }

    @Test
    fun `a view and a sequence render on their own`() {
        assertEquals(
            PostgresDdlRenderer.view(model.schemas[0].views[0], DdlStyle.CLEAN),
            PostgresObjectDdl.render(model, "app", DdlObjectKind.VIEW, "v", DdlStyle.CLEAN),
        )
        assertEquals(
            PostgresDdlRenderer.sequence(model.schemas[0].sequences[2], DdlStyle.CLEAN),
            PostgresObjectDdl.render(model, "app", DdlObjectKind.SEQUENCE, "free_seq", DdlStyle.CLEAN),
        )
    }

    @Test
    fun `the style is applied`() {
        val clean = PostgresObjectDdl.render(model, "app", DdlObjectKind.TABLE, "orders", DdlStyle.CLEAN)
        val full = PostgresObjectDdl.render(model, "app", DdlObjectKind.TABLE, "orders", DdlStyle.FULL)
        assertTrue(clean != full)
        assertTrue("CREATE TABLE app.orders" in clean!!)
        assertTrue("CREATE TABLE \"app\".\"orders\"" in full!!)
        assertTrue("CREATE SEQUENCE \"app\".\"orders_id_seq\"\n    AS bigint" in full)
    }

    @Test
    fun `an unknown schema, name or kind gives null`() {
        assertNull(PostgresObjectDdl.render(model, "other", DdlObjectKind.TABLE, "orders", DdlStyle.CLEAN))
        assertNull(PostgresObjectDdl.render(model, "app", DdlObjectKind.TABLE, "missing", DdlStyle.CLEAN))
        assertNull(PostgresObjectDdl.render(model, "app", DdlObjectKind.VIEW, "orders", DdlStyle.CLEAN))
        assertNull(PostgresObjectDdl.render(model, "app", DdlObjectKind.SEQUENCE, "orders", DdlStyle.CLEAN))
    }

    @Test
    fun `every line of a text becomes a comment`() {
        assertEquals("-- first\n--\n-- third\n", PostgresObjectDdl.comment("first\n\nthird"))
        assertEquals("-- one\n", PostgresObjectDdl.comment("one"))
    }
}
