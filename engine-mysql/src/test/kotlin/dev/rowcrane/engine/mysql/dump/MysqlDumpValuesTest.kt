package dev.rowcrane.engine.mysql.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class MysqlDumpValuesTest {

    private fun render(bytes: ByteArray?, kind: ValueKind): String {
        val out = ByteArrayOutputStream()
        MysqlDumpValues.write(out, bytes, kind)
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun text(value: String) = value.toByteArray(Charsets.UTF_8)

    @Test
    fun `column types map to their kind`() {
        for (name in listOf("TINYINT", "SMALLINT", "MEDIUMINT", "INT", "INTEGER", "BIGINT", "INT UNSIGNED",
            "BIGINT UNSIGNED", "DECIMAL", "FLOAT", "DOUBLE", "YEAR", "NUMERIC", "DEC", "FIXED", "REAL", "BOOL",
            "BOOLEAN", "TINYINT UNSIGNED", "DECIMAL UNSIGNED", "DOUBLE UNSIGNED")) {
            assertEquals(ValueKind.BARE, MysqlDumpValues.kind(name), name)
        }
        for (name in listOf("BINARY", "VARBINARY", "TINYBLOB", "BLOB", "MEDIUMBLOB", "LONGBLOB", "BIT", "GEOMETRY",
            "POINT", "LINESTRING", "POLYGON", "MULTIPOINT", "MULTILINESTRING", "MULTIPOLYGON",
            "GEOMETRYCOLLECTION", "GEOMCOLLECTION")) {
            assertEquals(ValueKind.HEX, MysqlDumpValues.kind(name), name)
        }
        for (name in listOf("CHAR", "VARCHAR", "TEXT", "LONGTEXT", "DATE", "DATETIME", "TIMESTAMP", "TIME", "JSON",
            "ENUM", "SET", "TINYTEXT", "MEDIUMTEXT", "UNKNOWN")) {
            assertEquals(ValueKind.QUOTED, MysqlDumpValues.kind(name), name)
        }
    }

    @Test
    fun `column type name is matched without case`() {
        assertEquals(ValueKind.BARE, MysqlDumpValues.kind("bigint unsigned"))
        assertEquals(ValueKind.HEX, MysqlDumpValues.kind("blob"))
    }

    @Test
    fun `NULL is written whatever the kind`() {
        for (kind in ValueKind.entries) assertEquals("NULL", render(null, kind))
    }

    @Test
    fun `bare values are the server text`() {
        assertEquals("2026", render(text("2026"), ValueKind.BARE))
        assertEquals("1e308", render(text("1e308"), ValueKind.BARE))
        assertEquals("-12.50", render(text("-12.50"), ValueKind.BARE))
    }

    @Test
    fun `dates and times are quoted as the server wrote them`() {
        assertEquals("'0000-00-00'", render(text("0000-00-00"), ValueKind.QUOTED))
        assertEquals("'0000-00-00 00:00:00.000'", render(text("0000-00-00 00:00:00.000"), ValueKind.QUOTED))
        assertEquals("'-838:59:59.00'", render(text("-838:59:59.00"), ValueKind.QUOTED))
    }

    @Test
    fun `the escape table covers NUL quote backslash newline carriage return and byte 26`() {
        val bytes = byteArrayOf(0x00, 0x27, 0x5C, 0x1A, 0x0A, 0x0D)
        assertEquals("'\\0\\'\\\\\\Z\\n\\r'", render(bytes, ValueKind.QUOTED))
    }

    @Test
    fun `plain and multi-byte text is copied unchanged`() {
        assertEquals("'caffÃ¨ â\u0082¬'", render(text("caffè €"), ValueKind.QUOTED))
        assertEquals("''", render(ByteArray(0), ValueKind.QUOTED))
    }

    @Test
    fun `a BIT byte is hexadecimal`() {
        assertEquals("X'15'", render(byteArrayOf(0x15), ValueKind.HEX))
        assertEquals("X'00FFA0'", render(byteArrayOf(0x00, 0xFF.toByte(), 0xA0.toByte()), ValueKind.HEX))
    }

    @Test
    fun `an empty BLOB is X with two quotes`() {
        assertEquals("X''", render(ByteArray(0), ValueKind.HEX))
    }

    @Test
    fun `a value larger than the reusable buffer is written whole`() {
        val quotedBytes = ByteArray(100_000) { if (it % 3 == 0) 0x27 else 0x61 }
        val expectedQuoted = "'" + (0 until 100_000).joinToString("") { if (it % 3 == 0) "\\'" else "a" } + "'"
        assertEquals(expectedQuoted, render(quotedBytes, ValueKind.QUOTED))

        val shiftedBytes = ByteArray(100_000) { if (it % 3 == 2) 0x27 else 0x61 }
        val expectedShifted = "'" + (0 until 100_000).joinToString("") { if (it % 3 == 2) "\\'" else "a" } + "'"
        assertEquals(expectedShifted, render(shiftedBytes, ValueKind.QUOTED))

        val hexBytes = ByteArray(100_000) { (it * 31).toByte() }
        val expectedHex = "X'" + hexBytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) } + "'"
        assertEquals(expectedHex, render(hexBytes, ValueKind.HEX))

        assertEquals("'a'", render(text("a"), ValueKind.QUOTED))
    }
}
