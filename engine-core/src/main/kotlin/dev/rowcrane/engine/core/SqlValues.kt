package dev.rowcrane.engine.core

/**
 * Normalization of JDBC values, so every [DbSession] delivers the same shapes to the engine.
 */
public object SqlValues {

    /**
     * Turns a [java.sql.Array] or an `Array<*>` into a [List] of its elements, recursively for nested arrays.
     * Every other value is returned unchanged. Call it while the result set is open: a [java.sql.Array]
     * is unusable once its result set is closed.
     */
    public fun normalize(value: Any?): Any? = when (value) {
        is java.sql.Array -> normalize(value.array)
        is Array<*> -> value.map { normalize(it) }
        else -> value
    }
}
