package dev.rowcrane.engine.mysql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class MysqlLiteralsTest {

    companion object {
        private val VALUES = listOf("a\\'b", "\\", "it's", "x")

        @JvmStatic
        fun cases(): List<Array<Any>> = listOf("mysql:5.7", "mysql:8.4").flatMap { image ->
            VALUES.map { arrayOf<Any>(image, it) }
        }
    }

    @Test
    fun `plain value is wrapped in single quotes`() {
        assertEquals("'app'", MysqlLiterals.quote("app"))
    }

    @Test
    fun `embedded single quote is doubled`() {
        assertEquals("'it''s'", MysqlLiterals.quote("it's"))
    }

    @Test
    fun `embedded backslash is doubled`() {
        assertEquals("'a\\\\b'", MysqlLiterals.quote("a\\b"))
    }

    @Test
    fun `empty string gives an empty literal`() {
        assertEquals("''", MysqlLiterals.quote(""))
    }

    @Test
    fun `NUL character is rejected in both forms`() {
        assertThrows<IllegalArgumentException> { MysqlLiterals.quote("a\u0000b") }
        assertThrows<IllegalArgumentException> { MysqlLiterals.nameValue("a\u0000b") }
    }

    @Test
    fun `nameValue renders upper-case UTF-8 hex`() {
        assertEquals("CONVERT(X'615C2762' USING utf8mb4)", MysqlLiterals.nameValue("a\\'b"))
        assertEquals("CONVERT(X'C3A8' USING utf8mb4)", MysqlLiterals.nameValue("è"))
    }

    private fun scalar(image: String, sqlMode: String, expression: String): String? =
        MysqlServers.rawConnection(image).use { connection ->
            connection.createStatement().use { it.execute("SET SESSION sql_mode = '$sqlMode'") }
            connection.createStatement().use { st ->
                st.executeQuery("SELECT $expression").use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    @ParameterizedTest
    @MethodSource("cases")
    fun `the server reads quote back exactly with an empty sql_mode`(image: String, value: String) {
        assertEquals(value, scalar(image, "", MysqlLiterals.quote(value)))
    }

    @ParameterizedTest
    @MethodSource("cases")
    fun `the server reads nameValue back exactly whatever the backslash mode is`(image: String, value: String) {
        for (mode in listOf("", "NO_BACKSLASH_ESCAPES")) {
            assertEquals(value, scalar(image, mode, MysqlLiterals.nameValue(value)), "sql_mode = '$mode'")
        }
    }
}
