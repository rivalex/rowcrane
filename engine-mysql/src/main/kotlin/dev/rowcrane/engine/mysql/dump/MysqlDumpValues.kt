package dev.rowcrane.engine.mysql.dump

import java.io.OutputStream

/** How a column value is written in a generated `INSERT`. */
public enum class ValueKind {
    /** The server's text, unquoted: numbers and `YEAR`. */
    BARE,

    /** `X'..'` hexadecimal: binary, `BIT` and spatial values. */
    HEX,

    /** `'..'` with backslash escapes: everything else (text, dates, times, JSON, enums, sets). */
    QUOTED,
}

/**
 * Rules for writing column values, taken as the server's own text bytes, into SQL for the `mysql` client.
 */
public object MysqlDumpValues {

    private val BARE_TYPES = setOf(
        "TINYINT", "SMALLINT", "MEDIUMINT", "INT", "INTEGER", "BIGINT", "DECIMAL", "NUMERIC", "DEC", "FIXED",
        "FLOAT", "DOUBLE", "REAL", "YEAR", "BOOL", "BOOLEAN",
    )

    private val HEX_TYPES = setOf(
        "BINARY", "VARBINARY", "TINYBLOB", "BLOB", "MEDIUMBLOB", "LONGBLOB", "BIT", "GEOMETRY", "POINT",
        "LINESTRING", "POLYGON", "MULTIPOINT", "MULTILINESTRING", "MULTIPOLYGON", "GEOMETRYCOLLECTION",
        "GEOMCOLLECTION",
    )

    private val NULL_BYTES = "NULL".toByteArray(Charsets.US_ASCII)
    private val HEX_DIGITS = "0123456789ABCDEF".toByteArray(Charsets.US_ASCII)

    /** Fixed-size chunk, flushed when full: it never grows, whatever the value size. */
    private val buffers = ThreadLocal.withInitial { ByteArray(8192) }

    /** Kind of a column from its JDBC type name (a trailing `UNSIGNED` or `ZEROFILL` is ignored). */
    public fun kind(columnTypeName: String): ValueKind {
        val base = columnTypeName.trim().uppercase().substringBefore(' ')
        return when (base) {
            in BARE_TYPES -> ValueKind.BARE
            in HEX_TYPES -> ValueKind.HEX
            else -> ValueKind.QUOTED
        }
    }

    /** Writes [bytes] as one SQL value of [kind]; `null` is written as `NULL` whatever the kind. */
    public fun write(out: OutputStream, bytes: ByteArray?, kind: ValueKind) {
        if (bytes == null) {
            out.write(NULL_BYTES)
            return
        }
        when (kind) {
            ValueKind.BARE -> out.write(bytes)
            ValueKind.HEX -> writeHex(out, bytes)
            ValueKind.QUOTED -> writeQuoted(out, bytes)
        }
    }

    private fun writeHex(out: OutputStream, bytes: ByteArray) {
        val buffer = buffers.get()
        var n = 0
        buffer[n++] = 'X'.code.toByte()
        buffer[n++] = '\''.code.toByte()
        for (b in bytes) {
            if (n + 2 > buffer.size) {
                out.write(buffer, 0, n)
                n = 0
            }
            val v = b.toInt() and 0xFF
            buffer[n++] = HEX_DIGITS[v ushr 4]
            buffer[n++] = HEX_DIGITS[v and 0x0F]
        }
        if (n + 1 > buffer.size) {
            out.write(buffer, 0, n)
            n = 0
        }
        buffer[n++] = '\''.code.toByte()
        out.write(buffer, 0, n)
    }

    private fun writeQuoted(out: OutputStream, bytes: ByteArray) {
        val buffer = buffers.get()
        var n = 0
        buffer[n++] = '\''.code.toByte()
        for (b in bytes) {
            val escape = when (b.toInt()) {
                0 -> '0'
                '\''.code -> '\''
                '\\'.code -> '\\'
                '\n'.code -> 'n'
                '\r'.code -> 'r'
                26 -> 'Z'
                else -> null
            }
            if (escape == null) {
                if (n + 1 > buffer.size) {
                    out.write(buffer, 0, n)
                    n = 0
                }
                buffer[n++] = b
            } else {
                if (n + 2 > buffer.size) {
                    out.write(buffer, 0, n)
                    n = 0
                }
                buffer[n++] = '\\'.code.toByte()
                buffer[n++] = escape.code.toByte()
            }
        }
        if (n + 1 > buffer.size) {
            out.write(buffer, 0, n)
            n = 0
        }
        buffer[n++] = '\''.code.toByte()
        out.write(buffer, 0, n)
    }
}
