package dev.rowcrane.engine.postgres

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class PostgresCatalogTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `databases lists the connectable non-template databases by name`(image: String) {
        PostgresServers.freshDatabaseFromScripts(image).use { session ->
            val closed = "c_" + session.target.database!!
            PostgresServers.rawConnection(image).use { admin ->
                admin.createStatement().use { it.execute("CREATE DATABASE $closed ALLOW_CONNECTIONS false") }
            }
            val databases = PostgresCatalog.databases(session)
            assertTrue(session.target.database in databases)
            assertTrue("postgres" in databases)
            assertFalse("template0" in databases)
            assertFalse("template1" in databases)
            assertFalse(closed in databases)
            assertEquals(databases.sorted(), databases)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `schemas lists the schemas of the session's database without the system ones, by name`(image: String) {
        // The temporary table makes the session create its pg_temp_N schema.
        PostgresServers.freshDatabaseFromScripts(image, "CREATE SCHEMA zeta", "CREATE SCHEMA alpha", "CREATE TEMP TABLE probe (a int)")
            .use { session ->
                assertEquals(listOf("alpha", "public", "zeta"), PostgresCatalog.schemas(session))
            }
    }
}
