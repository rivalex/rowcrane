package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.model.DdlObjectKind
import dev.rowcrane.engine.core.model.DdlStyle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** The DDL shown for one table runs as is on an empty schema and gives back the same table and sequence. */
class PostgresObjectDdlRunTest {

    companion object {
        private const val SOURCE = "CREATE SCHEMA s; CREATE TABLE s.t (id bigserial PRIMARY KEY, v text);"

        @JvmStatic
        fun images(): List<String> = PostgresServers.images
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table with a serial column runs on an empty schema`(image: String) {
        val original = PostgresServers.freshDatabaseFromScripts(image, SOURCE).use { PostgresIntrospector(it).introspect(setOf("s")) }
        for (style in DdlStyle.entries) {
            val ddl = PostgresObjectDdl.render(original, "s", DdlObjectKind.TABLE, "t", style)!!
            val restored = PostgresServers.freshDatabaseFromScripts(image, "CREATE SCHEMA s;", ddl)
                .use { PostgresIntrospector(it).introspect(setOf("s")) }
            assertEquals(withoutOwners(original), withoutOwners(restored), "style $style, DDL:\n$ddl")
        }
    }

    private fun withoutOwners(model: dev.rowcrane.engine.core.model.SchemaModel) = model.copy(
        schemas = model.schemas.map { s ->
            s.copy(
                owner = null,
                tables = s.tables.map { it.copy(owner = null) },
                sequences = s.sequences.map { it.copy(owner = null) },
            )
        },
    )
}
