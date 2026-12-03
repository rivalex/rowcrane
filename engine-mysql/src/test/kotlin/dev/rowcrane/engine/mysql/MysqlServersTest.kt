package dev.rowcrane.engine.mysql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class MysqlServersTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `server version matches the image`(image: String) {
        MysqlServers.freshDatabaseFromScripts(image).use { session ->
            val expected = image.substringAfter(':').split('.')
            assertEquals(expected[0].toInt(), session.serverVersion.major)
            assertEquals(expected[1].toInt(), session.serverVersion.minor)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `fresh database is the current database`(image: String) {
        MysqlServers.freshDatabaseFromScripts(image, "CREATE TABLE t (id INT); CREATE TABLE u (id INT);").use { session ->
            val rows = ArrayList<Any?>()
            session.query("SELECT DATABASE()") { row -> rows.add(row[0]) }
            assertEquals(listOf<Any?>(session.target.database), rows)
        }
    }
}
