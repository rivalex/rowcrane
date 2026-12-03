package dev.rowcrane.engine.core.sync

import java.math.BigDecimal
import java.math.BigInteger

/** Value equality by column kind. Null equals only null. */
public object ValueEquality {

    public fun equal(kind: ColumnKind, a: Any?, b: Any?): Boolean {
        if (a == null || b == null) return a == null && b == null
        return when (kind) {
            ColumnKind.NUMBER -> toBigDecimal(a).compareTo(toBigDecimal(b)) == 0
            ColumnKind.BYTES -> a is ByteArray && b is ByteArray && a.contentEquals(b)
            ColumnKind.JSON, ColumnKind.TEXT -> a.toString() == b.toString()
            ColumnKind.TEMPORAL, ColumnKind.BOOLEAN, ColumnKind.OTHER -> a == b
        }
    }
}

internal fun toBigDecimal(value: Any): BigDecimal = when (value) {
    is BigDecimal -> value
    is BigInteger -> BigDecimal(value)
    is Int -> BigDecimal(value)
    is Long -> BigDecimal(value)
    is Short -> BigDecimal(value.toInt())
    is Byte -> BigDecimal(value.toInt())
    else -> BigDecimal(value.toString())
}
