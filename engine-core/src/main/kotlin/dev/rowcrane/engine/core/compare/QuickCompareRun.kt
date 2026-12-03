package dev.rowcrane.engine.core.compare

import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.RowComparison
import dev.rowcrane.engine.core.sync.SyncDialect
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.core.sync.compareRows
import dev.rowcrane.engine.core.sync.restoring
import dev.rowcrane.engine.core.sync.rows
import java.sql.Connection

/**
 * The result of one compared table.
 *
 * @property rowsA the row count of side A; for [CompareMode.ROWS] the rows only in A, different, same and with a null
 * key. Null when A has no such table.
 * @property rowsB likewise for side B.
 * @property rows the comparison of the rows; null unless the mode is [CompareMode.ROWS].
 * @property layout the A table the rows were read with; null unless the mode is [CompareMode.ROWS].
 */
public data class TableComparison(
    public val pair: TablePair,
    public val rowsA: Long?,
    public val rowsB: Long?,
    public val rows: RowComparison?,
    public val layout: SyncTable?,
    public val outcome: CompareOutcome,
)

/**
 * Runs Quick Compare: reads both sides inside a read-only snapshot transaction each and writes nothing. [dialectA] and
 * [dialectB] belong to the engines of side A and side B.
 */
public class QuickCompareRun(
    private val dialectA: SyncDialect,
    private val dialectB: SyncDialect,
) {

    /**
     * Compares the tables of [defsA] and [defsB] pair by pair in the order of [QuickCompareRules.pairs]. [listLimit]
     * is the number of differences kept per table; the counts are always complete. [checkCanceled] is called before
     * each table and while the rows are read; whatever it throws propagates, and both connections get their settings
     * back.
     */
    public fun run(
        a: Connection,
        b: Connection,
        defsA: List<TableDef>,
        defsB: List<TableDef>,
        sameEngine: Boolean,
        listLimit: Int,
        checkCanceled: () -> Unit,
    ): List<TableComparison> = restoring(a) {
        restoring(b) {
            try {
                dialectA.beginSnapshot(a)
                dialectB.beginSnapshot(b)
                QuickCompareRules.pairs(defsA, defsB, sameEngine).map { pair ->
                    checkCanceled()
                    compare(a, b, pair, listLimit, checkCanceled)
                }
            } finally {
                runCatching { dialectA.endSnapshot(a) }
                runCatching { dialectB.endSnapshot(b) }
            }
        }
    }

    private fun compare(
        a: Connection,
        b: Connection,
        pair: TablePair,
        listLimit: Int,
        checkCanceled: () -> Unit,
    ): TableComparison = when (pair.mode) {
        CompareMode.ROWS -> compareTable(a, b, pair, listLimit, checkCanceled)
        CompareMode.COUNTS -> {
            val rowsA = count(a, dialectA, pair.a!!)
            val rowsB = count(b, dialectB, pair.b!!)
            TableComparison(pair, rowsA, rowsB, null, null, QuickCompareRules.outcome(pair.mode, rowsA, rowsB, 0, 0, 0))
        }
        CompareMode.ONLY_A -> {
            val rowsA = count(a, dialectA, pair.a!!)
            TableComparison(pair, rowsA, null, null, null, QuickCompareRules.outcome(pair.mode, rowsA, 0, 0, 0, 0))
        }
        CompareMode.ONLY_B -> {
            val rowsB = count(b, dialectB, pair.b!!)
            TableComparison(pair, null, rowsB, null, null, QuickCompareRules.outcome(pair.mode, 0, rowsB, 0, 0, 0))
        }
    }

    private fun compareTable(
        a: Connection,
        b: Connection,
        pair: TablePair,
        listLimit: Int,
        checkCanceled: () -> Unit,
    ): TableComparison {
        val defA = pair.a!!
        val defB = pair.b!!
        val key = defA.primaryKey!!.columns
        val tableA = dialectA.syncTable(QuickCompareRules.commonDef(defA, pair.columns), key, emptySet())
            .copy(naturalKey = null)
        val tableB = dialectB.syncTable(QuickCompareRules.commonDef(defB, pair.columns), key, emptySet())
            .copy(naturalKey = null)
        val result = rows(a, dialectA.orderedRead(tableA, false), tableA) { rowsOfA ->
            rows(b, dialectB.orderedRead(tableB, false), tableB) { rowsOfB ->
                compareRows(tableA, rowsOfA, rowsOfB, listLimit, checkCanceled)
            }
        }
        val rowsA = result.onlyA + result.different + result.same + result.nullKeysA
        val rowsB = result.onlyB + result.different + result.same + result.nullKeysB
        val outcome = QuickCompareRules.outcome(pair.mode, rowsA, rowsB, result.onlyA, result.onlyB, result.different)
        return TableComparison(pair, rowsA, rowsB, result, tableA, outcome)
    }

    private fun count(connection: Connection, dialect: SyncDialect, def: TableDef): Long =
        connection.createStatement().use { st ->
            st.executeQuery(dialect.countRows(def.schema, def.name)).use { rs ->
                check(rs.next()) { "The row count of ${def.schema}.${def.name} returned no row" }
                rs.getLong(1)
            }
        }
}
