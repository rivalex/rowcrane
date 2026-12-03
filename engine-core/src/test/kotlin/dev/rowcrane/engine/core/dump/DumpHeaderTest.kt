package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.Engine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

class DumpHeaderTest {

    private fun header(database: String = "shop") = DumpHeader(
        rowcraneVersion = "0.1.0",
        engine = Engine.POSTGRESQL,
        serverVersion = "18.0",
        database = database,
        createdUtc = Instant.parse("2026-11-04T10:15:30Z"),
        content = DumpContent.STRUCTURE,
        ownersAndGrants = true,
        masked = true,
        objectCounts = linkedMapOf("tables" to 3, "views" to 1),
    )

    @Test
    fun `render starts with the marker and parse restores every field`() {
        val original = header()
        val text = original.render()
        assertEquals("-- Rowcrane dump v1", text.lines().first())
        assertEquals(original, DumpHeader.parse(text.lines()))
    }

    @Test
    fun `round trip keeps different values and special characters`() {
        val original = DumpHeader(
            rowcraneVersion = "",
            engine = Engine.POSTGRESQL,
            serverVersion = "16.4 (Debian 16.4-1.pgdg120+2)",
            database = "shop: eu \u00fc #1 ",
            createdUtc = Instant.parse("2026-01-02T03:04:05.123Z"),
            content = DumpContent.DATA,
            ownersAndGrants = false,
            masked = true,
            objectCounts = emptyMap(),
        )
        assertEquals(original, DumpHeader.parse(original.render().lines()))
        assertEquals(original.copy(rowcraneVersion = "1: beta"), DumpHeader.parse(original.copy(rowcraneVersion = "1: beta").render().lines()))
        val flipped = original.copy(ownersAndGrants = true, masked = false, engine = Engine.MYSQL)
        assertEquals(flipped, DumpHeader.parse(flipped.render().lines()))
    }

    @Test
    fun `a missing marker gives null`() {
        assertNull(DumpHeader.parse(header().render().lines().drop(1)))
    }

    @Test
    fun `parse stops at the first line that is not a header comment`() {
        val lines = header().render().lines() + listOf("CREATE TABLE t ();", "-- not: header")
        assertEquals(header(), DumpHeader.parse(lines))
    }

    @Test
    fun `a database name with a line break is refused`() {
        assertThrows<IllegalArgumentException> { header("a\nb") }
        assertThrows<IllegalArgumentException> { header("a\rb") }
    }

    @Test
    fun `an unknown first line gives null`() {
        val lines = header().render().lines()
        assertNull(DumpHeader.parse(listOf("-- Rowcrane dump v2") + lines.drop(1)))
    }

    @Test
    fun `a missing first line gives null`() {
        assertNull(DumpHeader.parse(emptyList()))
    }

    @Test
    fun `a missing field gives null`() {
        val lines = header().render().lines().filterNot { it.startsWith("-- database: ") }
        assertNull(DumpHeader.parse(lines))
    }
}
