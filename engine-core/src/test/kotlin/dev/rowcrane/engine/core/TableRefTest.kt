package dev.rowcrane.engine.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TableRefTest {

    @Test
    fun `accepts a table with a schema`() {
        val table = TableRef("public", "users")
        assertEquals("public", table.schema)
        assertEquals("users", table.name)
    }

    @Test
    fun `accepts a table without a schema`() {
        val table = TableRef(null, "users")
        assertNull(table.schema)
        assertEquals("users", table.name)
    }

    @Test
    fun `rejects a blank name`() {
        assertThrows<IllegalArgumentException> { TableRef("public", " ") }
    }

    @Test
    fun `rejects a blank schema`() {
        assertThrows<IllegalArgumentException> { TableRef("", "users") }
    }
}
