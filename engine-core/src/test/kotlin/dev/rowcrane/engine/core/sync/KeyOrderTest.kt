package dev.rowcrane.engine.core.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class KeyOrderTest {

    @Test
    fun `text compares UTF-8 bytes unsigned`() {
        val order = KeyOrder(listOf(ColumnKind.TEXT))
        val sorted = listOf("a", "é", "Z").map { listOf<Any?>(it) }.sortedWith(order).map { it[0] }
        assertEquals(listOf("Z", "a", "é"), sorted)
        assertTrue(order.compare(listOf("Z"), listOf("a")) < 0)
        assertTrue(order.compare(listOf("a"), listOf("é")) < 0)
    }

    @Test
    fun `text order is by UTF-8 bytes not UTF-16 units`() {
        val order = KeyOrder(listOf(ColumnKind.TEXT))
        // U+FFFF is a single UTF-16 unit above the surrogate range, U+10000 is a surrogate pair.
        // By UTF-8 bytes U+FFFF sorts first, by String.compareTo it sorts last.
        assertTrue(order.compare(listOf("\uFFFF"), listOf("\uD800\uDC00")) < 0)
    }

    @Test
    fun `number compares by decimal value across types`() {
        val order = KeyOrder(listOf(ColumnKind.NUMBER))
        assertEquals(0, order.compare(listOf(1), listOf(java.math.BigDecimal("1.00"))))
        assertTrue(order.compare(listOf(9), listOf(10L)) < 0)
    }

    @Test
    fun `bytes compare unsigned`() {
        val order = KeyOrder(listOf(ColumnKind.BYTES))
        assertTrue(order.compare(listOf(byteArrayOf(0x7F)), listOf(byteArrayOf(0x80.toByte()))) < 0)
        assertTrue(order.compare(listOf(byteArrayOf(1)), listOf(byteArrayOf(1, 0))) < 0)
    }

    @Test
    fun `temporal and boolean use natural order`() {
        val temporal = KeyOrder(listOf(ColumnKind.TEMPORAL))
        assertTrue(temporal.compare(listOf(java.time.LocalDate.of(2020, 1, 1)), listOf(java.time.LocalDate.of(2021, 1, 1))) < 0)
        val bool = KeyOrder(listOf(ColumnKind.BOOLEAN))
        assertTrue(bool.compare(listOf(false), listOf(true)) < 0)
    }

    @Test
    fun `compares columns in order`() {
        val order = KeyOrder(listOf(ColumnKind.NUMBER, ColumnKind.TEXT))
        assertTrue(order.compare(listOf(1, "b"), listOf(2, "a")) < 0)
        assertTrue(order.compare(listOf(1, "a"), listOf(1, "b")) < 0)
    }

    @Test
    fun `null in a key is rejected`() {
        val order = KeyOrder(listOf(ColumnKind.NUMBER))
        assertThrows<IllegalArgumentException> { order.compare(listOf(null), listOf(1)) }
    }
}
