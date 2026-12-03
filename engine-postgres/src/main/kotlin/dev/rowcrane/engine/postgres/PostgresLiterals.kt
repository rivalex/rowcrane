package dev.rowcrane.engine.postgres

/**
 * Rendering of PostgreSQL literals for generated SQL.
 */
public object PostgresLiterals {

    /**
     * Renders [value] as a string literal. Without a backslash it is `'...'` with quotes doubled, which means the same
     * whatever `standard_conforming_strings` is. With a backslash it is an escape string (`E'...'`) doubling every
     * backslash and every quote.
     *
     * @throws IllegalArgumentException when the value contains a NUL character.
     */
    public fun quote(value: String): String {
        require('\u0000' !in value) { "Literal must not contain a NUL character" }
        val quoted = value.replace("'", "''")
        return if ('\\' in value) "E'" + quoted.replace("\\", "\\\\") + "'" else "'$quoted'"
    }
}
