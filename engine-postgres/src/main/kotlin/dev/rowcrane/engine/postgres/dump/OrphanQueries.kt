package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.postgres.PostgresIdentifiers

/**
 * The SQL that finds and removes the orphan rows of a foreign key: the rows of the referencing table that the key
 * refuses. Pure text; the restore runs it. The referencing table has the alias `c`, the referenced table `p`.
 *
 * A row is an orphan when, by the rule of the key's match type, it needs a referenced row and none exists:
 * - `MATCH SIMPLE` (`s`): every key column is not null and no referenced row has the same values.
 * - `MATCH FULL` (`f`): the same, and also a row where some but not all key columns are null.
 */
internal object OrphanQueries {

    const val MATCH_SIMPLE = 's'
    const val MATCH_FULL = 'f'

    /**
     * The equality operator of one key column pair, as the key stores it (`pg_constraint.conpfeqop`). The restore runs
     * with an empty `search_path`, so a plain `=` would resolve in `pg_catalog` only and compare other types, for
     * example `citext`, as text.
     */
    data class Operator(val schema: String, val name: String) {
        init {
            require(name.isNotEmpty() && name.all { it in OPERATOR_CHARACTERS }) { "Unsupported operator name" }
        }

        /** `OPERATOR("schema".name)`; the name is made of operator characters only, so it needs no quoting. */
        fun render(): String = "OPERATOR(${PostgresIdentifiers.quote(schema)}.$name)"
    }

    private const val OPERATOR_CHARACTERS = "+-*/<>=~!@#%^&|`?"

    /** `SELECT count(*)` of the orphan rows of the key of [table] towards [referenced]. */
    fun count(
        table: TableRef,
        referenced: TableRef,
        columns: List<String>,
        referencedColumns: List<String>,
        operators: List<Operator>,
        matchType: Char,
    ): String =
        "SELECT count(*) FROM ${PostgresIdentifiers.qualified(table)} AS c WHERE " +
            orphanCondition(referenced, columns, referencedColumns, operators, matchType)

    /** `DELETE` of the orphan rows of the key of [table] towards [referenced]. */
    fun delete(
        table: TableRef,
        referenced: TableRef,
        columns: List<String>,
        referencedColumns: List<String>,
        operators: List<Operator>,
        matchType: Char,
    ): String =
        "DELETE FROM ${PostgresIdentifiers.qualified(table)} AS c WHERE " +
            orphanCondition(referenced, columns, referencedColumns, operators, matchType)

    private fun orphanCondition(
        referenced: TableRef,
        columns: List<String>,
        referencedColumns: List<String>,
        operators: List<Operator>,
        matchType: Char,
    ): String {
        require(matchType == MATCH_SIMPLE || matchType == MATCH_FULL) { "Unsupported foreign key match type" }
        require(columns.isNotEmpty() && columns.size == referencedColumns.size && columns.size == operators.size) { "A foreign key needs matching column lists" }
        val child = columns.map { "c." + PostgresIdentifiers.quote(it) }
        val parent = referencedColumns.map { "p." + PostgresIdentifiers.quote(it) }
        val allSet = child.joinToString(" AND ") { "$it IS NOT NULL" }
        val missing = "NOT EXISTS (SELECT 1 FROM ${PostgresIdentifiers.qualified(referenced)} AS p WHERE " +
            parent.indices.joinToString(" AND ") { "${parent[it]} ${operators[it].render()} ${child[it]}" } + ")"
        val simple = "$allSet AND $missing"
        if (matchType == MATCH_SIMPLE || columns.size == 1) return simple
        val someNull = child.joinToString(" OR ") { "$it IS NULL" }
        return "($simple) OR (($someNull) AND (${child.joinToString(" OR ") { "$it IS NOT NULL" }}))"
    }
}
