package dev.rowcrane.engine.mysql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MysqlIdentifiersTest {

    @Test
    fun `quotes a plain name with backticks`() {
        assertEquals("`users`", MysqlIdentifiers.quote("users"))
    }

    @Test
    fun `doubles an embedded backtick`() {
        assertEquals("`a``b`", MysqlIdentifiers.quote("a`b"))
    }

    @Test
    fun `rejects a NUL character`() {
        assertThrows<IllegalArgumentException> { MysqlIdentifiers.quote("a\u0000b") }
    }

    @Test
    fun `quoteIfNeeded leaves plain names unquoted`() {
        assertEquals("app", MysqlIdentifiers.quoteIfNeeded("app"))
        assertEquals("User_1$", MysqlIdentifiers.quoteIfNeeded("User_1$"))
        assertEquals("a1", MysqlIdentifiers.quoteIfNeeded("a1"))
        assertEquals("_9", MysqlIdentifiers.quoteIfNeeded("_9"))
        assertEquals("\$x", MysqlIdentifiers.quoteIfNeeded("\$x"))
        assertEquals("abc", MysqlIdentifiers.quoteIfNeeded("abc"))
    }

    @Test
    fun `quoteIfNeeded quotes unsafe names, digit-led names and reserved words`() {
        assertEquals("`a b`", MysqlIdentifiers.quoteIfNeeded("a b"))
        assertEquals("`a-b`", MysqlIdentifiers.quoteIfNeeded("a-b"))
        assertEquals("`è`", MysqlIdentifiers.quoteIfNeeded("è"))
        assertEquals("`123`", MysqlIdentifiers.quoteIfNeeded("123"))
        assertEquals("`1e5`", MysqlIdentifiers.quoteIfNeeded("1e5"))
        assertEquals("`0x1F`", MysqlIdentifiers.quoteIfNeeded("0x1F"))
        assertEquals("`0b1`", MysqlIdentifiers.quoteIfNeeded("0b1"))
        assertEquals("`123abc`", MysqlIdentifiers.quoteIfNeeded("123abc"))
        assertEquals("`9`", MysqlIdentifiers.quoteIfNeeded("9"))
        assertEquals("``", MysqlIdentifiers.quoteIfNeeded(""))
        assertEquals("`select`", MysqlIdentifiers.quoteIfNeeded("select"))
        assertEquals("`Order`", MysqlIdentifiers.quoteIfNeeded("Order"))
        assertEquals("`a``b`", MysqlIdentifiers.quoteIfNeeded("a`b"))
    }

    @Test
    fun `qualified joins schema and name`() {
        assertEquals("app.users", MysqlIdentifiers.qualified("app", "users", quoteAlways = false))
        assertEquals("`app`.`users`", MysqlIdentifiers.qualified("app", "users", quoteAlways = true))
        assertEquals("app.`order`", MysqlIdentifiers.qualified("app", "order", quoteAlways = false))
        assertEquals("users", MysqlIdentifiers.qualified(null, "users", quoteAlways = false))
        assertEquals("`users`", MysqlIdentifiers.qualified(null, "users", quoteAlways = true))
    }

    @Test
    fun `reserved word list has 262 words`() {
        assertEquals(262, MysqlIdentifiers.RESERVED_WORDS.size)
    }

    @Test
    fun `reserved word list equals the server list on MySQL 8_4`() {
        val fromServer = HashSet<String>()
        MysqlServers.freshDatabaseFromScripts("mysql:8.4").use { session ->
            session.query("SELECT word FROM information_schema.KEYWORDS WHERE reserved = 1") {
                fromServer.add((it[0] as String).lowercase())
            }
        }
        assertEquals(fromServer, MysqlIdentifiers.RESERVED_WORDS)
    }
}
