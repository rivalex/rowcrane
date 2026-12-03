package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PostgresIdentifiersTest {

    @Test
    fun `quotes a plain name`() {
        assertEquals("\"users\"", PostgresIdentifiers.quote("users"))
    }

    @Test
    fun `doubles an embedded double quote`() {
        assertEquals("\"a\"\"b\"", PostgresIdentifiers.quote("a\"b"))
    }

    @Test
    fun `preserves mixed case`() {
        assertEquals("\"UserAccounts\"", PostgresIdentifiers.quote("UserAccounts"))
    }

    @Test
    fun `rejects a NUL character`() {
        assertThrows<IllegalArgumentException> { PostgresIdentifiers.quote("a\u0000b") }
    }

    @Test
    fun `qualifies a table with a schema`() {
        assertEquals("\"public\".\"users\"", PostgresIdentifiers.qualified(TableRef("public", "users")))
    }

    @Test
    fun `qualifies a table without a schema`() {
        assertEquals("\"users\"", PostgresIdentifiers.qualified(TableRef(null, "users")))
    }

    @Test
    fun `quoteIfNeeded leaves plain names and unreserved keywords unquoted`() {
        assertEquals("app", PostgresIdentifiers.quoteIfNeeded("app"))
        assertEquals("user_1", PostgresIdentifiers.quoteIfNeeded("user_1"))
        assertEquals("value", PostgresIdentifiers.quoteIfNeeded("value"))
    }

    @Test
    fun `quoteIfNeeded quotes restricted keywords and unsafe names`() {
        assertEquals("\"user\"", PostgresIdentifiers.quoteIfNeeded("user"))
        assertEquals("\"left\"", PostgresIdentifiers.quoteIfNeeded("left"))
        assertEquals("\"int\"", PostgresIdentifiers.quoteIfNeeded("int"))
        assertEquals("\"1a\"", PostgresIdentifiers.quoteIfNeeded("1a"))
        assertEquals("\"Abc\"", PostgresIdentifiers.quoteIfNeeded("Abc"))
        assertEquals("\"a\"\"b\"", PostgresIdentifiers.quoteIfNeeded("a\"b"))
    }

    @Test
    fun `keyword list equals the server list on PostgreSQL 18`() {
        val fromServer = HashSet<String>()
        PostgresServers.freshDatabase("postgres:18-alpine").use { session ->
            session.query("SELECT word FROM pg_get_keywords() WHERE catcode IN ('R','T','C')") {
                fromServer.add(it[0] as String)
            }
        }
        assertEquals(fromServer, PostgresIdentifiers.RESTRICTED_KEYWORDS)
    }
}
