package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.DdlObjectKind
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.SchemaDef
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.model.ViewDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MysqlObjectDdlTest {

    private fun table(name: String) = TableDef(
        "app", name, null, null, false,
        listOf(ColumnDef("id", "int", true, null, null, null, null, null)),
        null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
        engine = "InnoDB",
    )

    private val model = SchemaModel(
        listOf(
            SchemaDef(
                "app", null, null,
                tables = listOf(table("orders"), table("items")),
                views = listOf(ViewDef("app", "v", null, null, "select 1", security = "DEFINER")),
                sequences = emptyList(),
            ),
        ),
    )

    @Test
    fun `a table and a view render on their own`() {
        assertEquals(
            MysqlDdlRenderer.table(model.schemas[0].tables[1], DdlStyle.CLEAN),
            MysqlObjectDdl.render(model, "app", DdlObjectKind.TABLE, "items", DdlStyle.CLEAN),
        )
        assertEquals(
            MysqlDdlRenderer.view(model.schemas[0].views[0], DdlStyle.FULL),
            MysqlObjectDdl.render(model, "app", DdlObjectKind.VIEW, "v", DdlStyle.FULL),
        )
    }

    @Test
    fun `the style is applied`() {
        val clean = MysqlObjectDdl.render(model, "app", DdlObjectKind.TABLE, "orders", DdlStyle.CLEAN)!!
        val full = MysqlObjectDdl.render(model, "app", DdlObjectKind.TABLE, "orders", DdlStyle.FULL)!!
        assertNotEquals(clean, full)
        assertTrue("CREATE TABLE app.orders" in clean, clean)
        assertTrue("CREATE TABLE `app`.`orders`" in full, full)
    }

    @Test
    fun `an unknown schema, name or kind gives null`() {
        assertNull(MysqlObjectDdl.render(model, "other", DdlObjectKind.TABLE, "orders", DdlStyle.CLEAN))
        assertNull(MysqlObjectDdl.render(model, "app", DdlObjectKind.TABLE, "missing", DdlStyle.CLEAN))
        assertNull(MysqlObjectDdl.render(model, "app", DdlObjectKind.VIEW, "orders", DdlStyle.CLEAN))
        assertNull(MysqlObjectDdl.render(model, "app", DdlObjectKind.TABLE, "v", DdlStyle.CLEAN))
    }

    @Test
    fun `MySQL has no sequences`() {
        assertNull(MysqlObjectDdl.render(model, "app", DdlObjectKind.SEQUENCE, "orders", DdlStyle.CLEAN))
        assertNull(MysqlObjectDdl.render(model, "app", DdlObjectKind.SEQUENCE, "v", DdlStyle.FULL))
    }

    @Test
    fun `every line of a text becomes a comment`() {
        assertEquals("-- first\n--\n-- third\n", MysqlObjectDdl.comment("first\n\nthird"))
        assertEquals("-- one\n", MysqlObjectDdl.comment("one"))
    }
}
