package dev.rowcrane.engine.mysql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class MysqlCatalogTest {

    companion object {
        private val SYSTEM = setOf("mysql", "sys", "performance_schema", "information_schema")

        @JvmStatic
        fun images(): List<String> = MysqlServers.images
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `databases lists the databases without the system ones, by name`(image: String) {
        MysqlServers.freshDatabaseFromScripts(image).use { session ->
            val other = "a_" + session.target.database!!
            MysqlServers.rawConnection(image).use { admin ->
                admin.createStatement().use { it.execute("CREATE DATABASE $other") }
            }
            val databases = MysqlCatalog.databases(session)
            assertTrue(session.target.database in databases)
            assertTrue(other in databases)
            assertEquals(emptySet<String>(), databases.toSet().intersect(SYSTEM))
            assertEquals(databases.sorted(), databases)
            assertTrue(databases.indexOf(other) < databases.indexOf(session.target.database))
        }
    }
}
