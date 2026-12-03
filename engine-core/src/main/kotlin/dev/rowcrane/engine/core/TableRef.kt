package dev.rowcrane.engine.core

/**
 * Reference to a table, optionally qualified by a schema.
 *
 * @property schema schema name, or null when the table is referenced without one.
 * @property name table name.
 */
public data class TableRef(
    public val schema: String?,
    public val name: String,
) {
    init {
        require(name.isNotBlank()) { "Table name must not be blank" }
        require(schema == null || schema.isNotBlank()) { "Schema name must be null or not blank" }
    }
}
