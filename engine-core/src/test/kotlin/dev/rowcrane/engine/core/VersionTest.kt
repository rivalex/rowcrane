package dev.rowcrane.engine.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class VersionTest {

    @ParameterizedTest
    @CsvSource(
        "18.0, 18, 0, 0",
        "'16.4 (Debian 16.4-1.pgdg120+1)', 16, 4, 0",
        "8.0.36-0ubuntu0.22.04.1, 8, 0, 36",
        "5.7.44-log, 5, 7, 44",
        "'  14 ', 14, 0, 0",
    )
    fun `parses server version strings`(text: String, major: Int, minor: Int, patch: Int) {
        assertEquals(Version(major, minor, patch), Version.parse(text))
    }

    @Test
    fun `rejects strings without a leading number`() {
        assertThrows<IllegalArgumentException> { Version.parse("PostgreSQL 18.0") }
    }

    @Test
    fun `rejects negative components`() {
        assertThrows<IllegalArgumentException> { Version(1, -1) }
    }

    @Test
    fun `compares numerically not lexically`() {
        assertTrue(Version(8, 0, 10) > Version(8, 0, 9))
        assertTrue(Version(9, 6) < Version(14))
        assertTrue(Version(5, 7, 44) < Version(8))
    }

    @Test
    fun `renders all three components`() {
        assertEquals("18.0.0", Version.parse("18.0").toString())
    }
}
