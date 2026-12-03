package dev.rowcrane.engine.postgres

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class PostgresLiteralsTest {

    @Test
    fun `plain value is wrapped in a standard string literal`() {
        assertEquals("'app'", PostgresLiterals.quote("app"))
    }

    @Test
    fun `embedded single quote is doubled`() {
        assertEquals("'it''s'", PostgresLiterals.quote("it's"))
    }

    @Test
    fun `embedded backslash is doubled in an escape string`() {
        assertEquals("E'a\\\\b'", PostgresLiterals.quote("a\\b"))
    }

    @Test
    fun `backslash before a quote doubles both`() {
        assertEquals("E'a\\\\'''", PostgresLiterals.quote("a\\'"))
    }

    @Test
    fun `empty string gives an empty literal`() {
        assertEquals("''", PostgresLiterals.quote(""))
    }

    @Test
    fun `NUL character is rejected`() {
        assertThrows<IllegalArgumentException> { PostgresLiterals.quote("a\u0000b") }
    }

    @ParameterizedTest
    @ValueSource(strings = ["a\\'b", "\\", "''", "x\\\\y", "Registered accounts", "it's"])
    fun `the server reads the literal back exactly whatever standard_conforming_strings is`(value: String) {
        PostgresServers.rawConnection("postgres:18-alpine").use { connection ->
            for (setting in listOf("off", "on")) {
                connection.createStatement().use { it.execute("SET standard_conforming_strings = $setting") }
                connection.createStatement().use { st ->
                    st.executeQuery("SELECT ${PostgresLiterals.quote(value)}").use { rs ->
                        rs.next()
                        assertEquals(value, rs.getString(1), "standard_conforming_strings = $setting")
                    }
                }
            }
        }
    }
}
