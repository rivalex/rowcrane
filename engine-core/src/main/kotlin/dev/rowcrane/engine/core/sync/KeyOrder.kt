package dev.rowcrane.engine.core.sync

/**
 * Orders key value lists column by column. TEXT compares UTF-8 bytes as unsigned, NUMBER compares the
 * `BigDecimal` value, BYTES compares unsigned lexicographically, other kinds use their natural order.
 * A null in a key is never compared: callers count such rows instead (see [diff]).
 *
 * @property kinds the kinds of the key columns, in key order.
 */
public class KeyOrder(
    public val kinds: List<ColumnKind>,
) : Comparator<List<Any?>> {

    override fun compare(a: List<Any?>, b: List<Any?>): Int {
        require(a.size == kinds.size && b.size == kinds.size) { "Key size does not match the key columns" }
        for (i in kinds.indices) {
            val x = requireNotNull(a[i]) { "A key value must not be null" }
            val y = requireNotNull(b[i]) { "A key value must not be null" }
            val c = compareValue(kinds[i], x, y)
            if (c != 0) return c
        }
        return 0
    }

    private fun compareValue(kind: ColumnKind, x: Any, y: Any): Int = when (kind) {
        ColumnKind.TEXT -> compareUnsigned(x.toString().toByteArray(Charsets.UTF_8), y.toString().toByteArray(Charsets.UTF_8))
        ColumnKind.NUMBER -> toBigDecimal(x).compareTo(toBigDecimal(y))
        ColumnKind.BYTES -> compareUnsigned(x as ByteArray, y as ByteArray)
        else -> {
            @Suppress("UNCHECKED_CAST")
            (x as Comparable<Any>).compareTo(y)
        }
    }

    private fun compareUnsigned(x: ByteArray, y: ByteArray): Int {
        val n = minOf(x.size, y.size)
        for (i in 0 until n) {
            val c = (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
            if (c != 0) return c
        }
        return x.size - y.size
    }
}
