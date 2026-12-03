package dev.rowcrane.engine.core.compare

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.Change
import dev.rowcrane.engine.core.sync.Delete
import dev.rowcrane.engine.core.sync.Insert
import dev.rowcrane.engine.core.sync.SyncChoices
import dev.rowcrane.engine.core.sync.SyncPreviewRules
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.core.sync.Update

/** What is compared for one table: its rows, only its row count, or nothing because the table has no partner. */
public enum class CompareMode { ROWS, COUNTS, ONLY_A, ONLY_B }

/** Why a paired table is compared by row count only. */
public enum class CountsReason { NO_PRIMARY_KEY, DIFFERENT_PRIMARY_KEY, DIFFERENT_ENGINES }

/**
 * A table of side A and its partner on side B (either is null for an unpaired table).
 *
 * @property reason why only the counts are compared; null unless [mode] is [CompareMode.COUNTS].
 * @property columns the compared columns in the order of A, primary key included; empty unless [mode] is
 * [CompareMode.ROWS].
 * @property notCompared the columns of either side that are not in [columns], sorted; empty unless [mode] is
 * [CompareMode.ROWS].
 */
public data class TablePair(
    public val a: TableDef?,
    public val b: TableDef?,
    public val mode: CompareMode,
    public val reason: CountsReason?,
    public val columns: List<String>,
    public val notCompared: List<String>,
)

/** The result of one compared table. */
public enum class CompareOutcome { IDENTICAL, DIFFERENT, SAME_COUNT, COUNT_DIFFERS, ONLY_A, ONLY_B }

/** The filter of the result list. */
public enum class CompareFilter { ALL, DIFFERENT, IDENTICAL, COUNTS_ONLY, ONE_SIDE }

/**
 * One column of a selected difference. [hasA] and [hasB] tell which side holds a value: a row only in A has the A one
 * only, a row only in B the B one only, a different row both. [differs] marks a column whose values differ.
 */
public data class CompareLine(
    public val column: String,
    public val a: Any?,
    public val b: Any?,
    public val hasA: Boolean,
    public val hasB: Boolean,
    public val differs: Boolean,
)

/** The rules of Quick Compare: pairing, mode and reason, compared columns, outcome, filters and the dialog checks. */
public object QuickCompareRules {

    /**
     * Pairs the tables of [a] and [b]: by exact name first, then case-insensitively when exactly one table of each
     * side is left with that lowercase name. Paired tables come first in the name order of A, then the tables only in
     * A, then the ones only in B, each by name.
     *
     * A pair is [CompareMode.ROWS] when [sameEngine], both primary keys exist and have the same columns in the same
     * order, and every key column is on both sides with the same type; otherwise [CompareMode.COUNTS] with the reason
     * [CountsReason.DIFFERENT_ENGINES], [CountsReason.NO_PRIMARY_KEY] (a side without one) or
     * [CountsReason.DIFFERENT_PRIMARY_KEY]. The compared columns are the columns of A whose name is in B with the same
     * type.
     */
    public fun pairs(a: List<TableDef>, b: List<TableDef>, sameEngine: Boolean): List<TablePair> {
        val byNameB = b.associateBy { it.name }
        val matched = mutableListOf<Pair<TableDef, TableDef>>()
        val leftA = mutableListOf<TableDef>()
        for (table in a) {
            val partner = byNameB[table.name]
            if (partner == null) leftA += table else matched += table to partner
        }
        val exactB = matched.map { it.second.name }.toSet()
        val leftB = b.filter { it.name !in exactB }

        val groupsA = leftA.groupBy { it.name.lowercase() }
        val groupsB = leftB.groupBy { it.name.lowercase() }
        val pairedA = mutableSetOf<String>()
        val pairedB = mutableSetOf<String>()
        for ((lower, tablesA) in groupsA) {
            val tablesB = groupsB[lower] ?: continue
            if (tablesA.size == 1 && tablesB.size == 1) {
                matched += tablesA[0] to tablesB[0]
                pairedA += tablesA[0].name
                pairedB += tablesB[0].name
            }
        }

        val paired = matched.sortedBy { it.first.name }.map { (ta, tb) -> pair(ta, tb, sameEngine) }
        val onlyA = leftA.filter { it.name !in pairedA }.sortedBy { it.name }
            .map { TablePair(it, null, CompareMode.ONLY_A, null, emptyList(), emptyList()) }
        val onlyB = leftB.filter { it.name !in pairedB }.sortedBy { it.name }
            .map { TablePair(null, it, CompareMode.ONLY_B, null, emptyList(), emptyList()) }
        return paired + onlyA + onlyB
    }

    private fun pair(a: TableDef, b: TableDef, sameEngine: Boolean): TablePair {
        val keyA = a.primaryKey
        val keyB = b.primaryKey
        val reason = when {
            !sameEngine -> CountsReason.DIFFERENT_ENGINES
            keyA == null || keyB == null -> CountsReason.NO_PRIMARY_KEY
            !sameKey(a, b, keyA.columns, keyB.columns) -> CountsReason.DIFFERENT_PRIMARY_KEY
            else -> null
        }
        if (reason != null) return TablePair(a, b, CompareMode.COUNTS, reason, emptyList(), emptyList())
        val typesB = b.columns.associate { it.name to it.type }
        val columns = a.columns.filter { typesB[it.name] == it.type }.map { it.name }
        val notCompared = (a.columns.map { it.name } + b.columns.map { it.name }).filter { it !in columns }.distinct().sorted()
        return TablePair(a, b, CompareMode.ROWS, null, columns, notCompared)
    }

    private fun sameKey(a: TableDef, b: TableDef, keyA: List<String>, keyB: List<String>): Boolean {
        if (keyA != keyB) return false
        val typesA = a.columns.associate { it.name to it.type }
        val typesB = b.columns.associate { it.name to it.type }
        return keyA.all { typesA[it] != null && typesA[it] == typesB[it] }
    }

    /**
     * [def] with only [columns], in that order, no foreign keys, checks or indexes, and only the unique keys whose
     * columns are all kept.
     */
    public fun commonDef(def: TableDef, columns: List<String>): TableDef {
        val byName = def.columns.associateBy { it.name }
        val kept = columns.mapNotNull { byName[it] }
        val names = kept.map { it.name }.toSet()
        return def.copy(
            columns = kept,
            uniques = def.uniques.filter { u -> u.columns.all { it in names } },
            checks = emptyList(),
            foreignKeys = emptyList(),
            indexes = emptyList(),
        )
    }

    /**
     * The outcome of one table. For [CompareMode.ROWS] it is [CompareOutcome.IDENTICAL] when [onlyA], [onlyB] and
     * [different] are all zero, else [CompareOutcome.DIFFERENT]. For [CompareMode.COUNTS] it is
     * [CompareOutcome.SAME_COUNT] when [rowsA] equals [rowsB], else [CompareOutcome.COUNT_DIFFERS]. An unpaired table
     * is [CompareOutcome.ONLY_A] or [CompareOutcome.ONLY_B].
     */
    public fun outcome(
        mode: CompareMode,
        rowsA: Long,
        rowsB: Long,
        onlyA: Long,
        onlyB: Long,
        different: Long,
    ): CompareOutcome = when (mode) {
        CompareMode.ROWS ->
            if (onlyA == 0L && onlyB == 0L && different == 0L) CompareOutcome.IDENTICAL else CompareOutcome.DIFFERENT
        CompareMode.COUNTS -> if (rowsA == rowsB) CompareOutcome.SAME_COUNT else CompareOutcome.COUNT_DIFFERS
        CompareMode.ONLY_A -> CompareOutcome.ONLY_A
        CompareMode.ONLY_B -> CompareOutcome.ONLY_B
    }

    /** True when a table with [mode] and [outcome] is listed under [filter]. */
    public fun matches(filter: CompareFilter, mode: CompareMode, outcome: CompareOutcome): Boolean = when (filter) {
        CompareFilter.ALL -> true
        CompareFilter.DIFFERENT -> outcome == CompareOutcome.DIFFERENT || outcome == CompareOutcome.COUNT_DIFFERS
        CompareFilter.IDENTICAL -> outcome == CompareOutcome.IDENTICAL
        CompareFilter.COUNTS_ONLY -> mode == CompareMode.COUNTS
        CompareFilter.ONE_SIDE -> outcome == CompareOutcome.ONLY_A || outcome == CompareOutcome.ONLY_B
    }

    /** Case-insensitive contains; a blank [text] matches every name. */
    public fun nameMatches(name: String, text: String): Boolean =
        text.isBlank() || name.contains(text, ignoreCase = true)

    /**
     * True when the two sides can be compared: both schemas are chosen and, with the same engine, they are not the same
     * schema of the same data source.
     */
    public fun canCompare(
        engineA: Engine,
        idA: String,
        databaseA: String?,
        schemaA: String,
        engineB: Engine,
        idB: String,
        databaseB: String?,
        schemaB: String,
    ): Boolean {
        if (schemaA.isBlank() || schemaB.isBlank()) return false
        return engineA != engineB || !SyncChoices.sameTarget(engineA, idA, databaseA, schemaA, idB, databaseB, schemaB)
    }

    /** The bundle key of the banner: `dialog.compare.notice.same` for one engine, `dialog.compare.notice.engines` otherwise. */
    public fun noticeKey(engineA: Engine, engineB: Engine): String =
        if (engineA == engineB) "dialog.compare.notice.same" else "dialog.compare.notice.engines"

    /**
     * The lines of [change], one per column of [table] in order, read in the row layout of [table]. A row only in A
     * (an [Insert]) fills A, a row only in B (a [Delete]) fills B, a different row (an [Update], whose before is the B
     * row and after the A row) fills both and marks the changed columns. A column without a value in the row is left
     * out.
     */
    public fun detail(change: Change, table: SyncTable): List<CompareLine> {
        val index = SyncPreviewRules.rowIndex(table)
        return table.columns.mapNotNull { c ->
            val i = index.getValue(c.name)
            when (change) {
                is Insert ->
                    if (i >= change.after.size) null
                    else CompareLine(c.name, change.after[i], null, hasA = true, hasB = false, differs = false)
                is Delete ->
                    if (i >= change.before.size) null
                    else CompareLine(c.name, null, change.before[i], hasA = false, hasB = true, differs = false)
                is Update ->
                    if (i >= change.before.size || i >= change.after.size) null
                    else CompareLine(
                        c.name, change.after[i], change.before[i], hasA = true, hasB = true, differs = c.name in change.changed,
                    )
            }
        }
    }
}
