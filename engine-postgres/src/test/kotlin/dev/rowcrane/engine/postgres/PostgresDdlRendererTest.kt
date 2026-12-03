package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.Generated
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.TableDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class PostgresDdlRendererTest {

    companion object {
        private const val PRELUDE = "/fixtures/postgres/basic-prelude.sql"
        private const val BASIC = "/fixtures/postgres/basic.sql"

        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        @JvmStatic
        fun images18(): List<String> = PostgresServers.images.filter { it.startsWith("postgres:18") }
    }

    private val PRELUDE_SQL: String = checkNotNull(PostgresDdlRendererTest::class.java.getResourceAsStream(PRELUDE)) {
        "Fixture not found: $PRELUDE"
    }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun golden(schema: String, name: String, style: DdlStyle): String {
        val path = "/golden/postgres/$schema.$name.${style.name.lowercase()}.sql"
        return checkNotNull(PostgresDdlRendererTest::class.java.getResourceAsStream(path)) {
            "Golden file not found: $path"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    @ParameterizedTest
    @MethodSource("images18")
    fun `every object renders exactly its golden file`(image: String) {
        val model = PostgresServers.freshDatabase(image, PRELUDE, BASIC).use { PostgresIntrospector(it).introspect() }
        var checked = 0
        for (style in DdlStyle.entries) {
            for (schema in model.schemas) {
                for (table in schema.tables) {
                    assertEquals(golden(schema.name, table.name, style), PostgresDdlRenderer.table(table, style))
                    checked++
                }
                for (view in schema.views) {
                    assertEquals(golden(schema.name, view.name, style), PostgresDdlRenderer.view(view, style))
                    checked++
                }
                for (sequence in schema.sequences) {
                    assertEquals(golden(schema.name, sequence.name, style), PostgresDdlRenderer.sequence(sequence, style))
                    checked++
                }
            }
        }
        // 7 tables, 1 view and 2 sequences, in both styles.
        assertEquals(20, checked)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `rendering the fixture and running it gives the same model`(image: String) {
        for (style in DdlStyle.entries) {
            val original = PostgresServers.freshDatabase(image, PRELUDE, BASIC).use { PostgresIntrospector(it).introspect() }
            val excluded = original.schemas.flatMap { s -> s.tables.filter { it.unsupported.isNotEmpty() }.map { s.name to it.name } }
                .toSet()
            assertTrue(excluded.isNotEmpty())
            val script = PostgresDdlRenderer.schema(original, style)
            val restored = PostgresServers.freshDatabaseFromScripts(image, PRELUDE_SQL, script)
                .use { PostgresIntrospector(it).introspect() }
            assertEquals(comparable(original, excluded), comparable(restored, excluded), "style $style, script:\n$script")
        }
    }

    private fun tableOf(vararg columns: ColumnDef) =
        TableDef("public", "t", null, null, false, columns.toList(), null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

    @Test
    fun `a collation name is quoted only when needed`() {
        val t = tableOf(ColumnDef("a", "text", false, null, null, null, "ucs_basic", null))
        assertTrue("a text COLLATE ucs_basic" in PostgresDdlRenderer.table(t, DdlStyle.CLEAN))
        assertTrue("\"a\" text COLLATE \"ucs_basic\"" in PostgresDdlRenderer.table(t, DdlStyle.FULL))
    }

    @Test
    fun `generated expressions with parentheses inside quotes are wrapped correctly`() {
        fun rendered(expression: String) = PostgresDdlRenderer.table(
            tableOf(ColumnDef("g", "integer", false, null, null, Generated(expression, true), null, null)),
            DdlStyle.CLEAN,
        )
        // Parentheses inside a quoted identifier must not count: the expression is not enclosed by one pair.
        assertTrue("g integer GENERATED ALWAYS AS ((\"x(\") + (1)) STORED" in rendered("(\"x(\") + (1)"))
        // An apostrophe inside a quoted identifier must not open a string.
        assertTrue("g integer GENERATED ALWAYS AS ((\"it's\") + (1)) STORED" in rendered("(\"it's\") + (1)"))
        // A single enclosing pair is kept as is, even with a quoted identifier holding a parenthesis.
        assertTrue("g integer GENERATED ALWAYS AS (\"it's\" + length('x)')) STORED" in rendered("(\"it's\" + length('x)'))"))
    }

    /** The model without owners and without the tables in [excluded] (schema to table name). */
    private fun comparable(model: SchemaModel, excluded: Set<Pair<String, String>>): SchemaModel =
        SchemaModel(
            model.schemas.map { s ->
                s.copy(
                    owner = null,
                    tables = s.tables.filter { (s.name to it.name) !in excluded }.map { it.copy(owner = null) },
                    views = s.views.map { it.copy(owner = null) },
                    sequences = s.sequences.map { it.copy(owner = null) },
                )
            },
        )
}
