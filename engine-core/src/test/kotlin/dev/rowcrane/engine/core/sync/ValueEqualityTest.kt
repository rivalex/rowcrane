package dev.rowcrane.engine.core.sync

import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ValueEqualityTest {

    @Test
    fun `numbers equal by value`() {
        assertTrue(ValueEquality.equal(ColumnKind.NUMBER, BigDecimal("1.0"), 1))
        assertFalse(ValueEquality.equal(ColumnKind.NUMBER, BigDecimal("1.1"), 1))
    }

    @Test
    fun `bytes equal by content`() {
        assertTrue(ValueEquality.equal(ColumnKind.BYTES, byteArrayOf(1, 2), byteArrayOf(1, 2)))
        assertFalse(ValueEquality.equal(ColumnKind.BYTES, byteArrayOf(1, 2), byteArrayOf(1, 3)))
    }

    @Test
    fun `text and json equal by exact string`() {
        assertTrue(ValueEquality.equal(ColumnKind.TEXT, "a", "a"))
        assertFalse(ValueEquality.equal(ColumnKind.TEXT, "a", "A"))
        assertFalse(ValueEquality.equal(ColumnKind.TEXT, "a", "a "))
        assertTrue(ValueEquality.equal(ColumnKind.JSON, "{\"a\":1}", "{\"a\":1}"))
        assertFalse(ValueEquality.equal(ColumnKind.JSON, "{\"a\":1}", "{\"a\": 1}"))
    }

    @Test
    fun `temporal boolean and other use equals`() {
        assertTrue(ValueEquality.equal(ColumnKind.TEMPORAL, java.time.LocalDate.of(2020, 1, 1), java.time.LocalDate.of(2020, 1, 1)))
        assertFalse(ValueEquality.equal(ColumnKind.BOOLEAN, true, false))
        assertTrue(ValueEquality.equal(ColumnKind.OTHER, "x", "x"))
    }

    @Test
    fun `null equals only null`() {
        for (kind in ColumnKind.entries) {
            assertTrue(ValueEquality.equal(kind, null, null))
            assertFalse(ValueEquality.equal(kind, null, "x"))
            assertFalse(ValueEquality.equal(kind, "x", null))
        }
    }
}
