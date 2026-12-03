package dev.rowcrane.engine.mysql

/**
 * Rendering of MySQL literals for generated SQL.
 */
public object MysqlLiterals {

    /**
     * Renders [value] as a string literal for DDL: `'...'` with every backslash and every single quote doubled.
     * It assumes the server does not run with `NO_BACKSLASH_ESCAPES`.
     *
     * @throws IllegalArgumentException when the value contains a NUL character.
     */
    public fun quote(value: String): String {
        require('\u0000' !in value) { "Literal must not contain a NUL character" }
        return "'" + value.replace("\\", "\\\\").replace("'", "''") + "'"
    }

    /**
     * Renders [value] as `CONVERT(X'<hex>' USING utf8mb4)`, a string expression that means the same whatever
     * `sql_mode` is. For catalog queries, where a name is compared with a column.
     *
     * @throws IllegalArgumentException when the value contains a NUL character.
     */
    public fun nameValue(value: String): String {
        require('\u0000' !in value) { "Literal must not contain a NUL character" }
        val hex = value.toByteArray(Charsets.UTF_8).joinToString("") { "%02X".format(it) }
        return "CONVERT(X'$hex' USING utf8mb4)"
    }
}
