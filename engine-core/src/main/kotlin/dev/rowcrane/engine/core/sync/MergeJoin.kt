package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.sync.SyncStopException.Reason

/** Maximum number of changes held in memory for one table. */
public const val MAX_CHANGES: Int = 200_000

public sealed interface Change {
    public val key: List<Any?>
}

public data class Insert(override val key: List<Any?>, public val after: List<Any?>) : Change

public data class Update(
    override val key: List<Any?>,
    public val before: List<Any?>,
    public val after: List<Any?>,
    public val changed: List<String>,
) : Change

public data class Delete(override val key: List<Any?>, public val before: List<Any?>) : Change

/**
 * Result of comparing one table.
 *
 * @property unchanged matched rows with no difference in the compared columns.
 * @property sourceNullKeys source rows with a null in the key, never in [changes].
 * @property targetNullKeys target rows with a null in the key, never in [changes].
 * @property idDrift updates whose natural key values differ; above zero the run must stop.
 */
public data class TableDiff(
    public val changes: List<Change>,
    public val unchanged: Int,
    public val sourceNullKeys: Int,
    public val targetNullKeys: Int,
    public val idDrift: Int,
)

/**
 * Streaming merge-join of two row iterators ordered by the table key, in the column order of `table.columns`.
 * Only the first `table.columns.size` values of a row are compared; any values after them travel unchanged in the
 * rows of [Insert], [Update] and [Delete].
 * Exception details name the table and columns only, never values.
 */
public fun diff(table: SyncTable, source: Iterator<List<Any?>>, target: Iterator<List<Any?>>): TableDiff {
    val where = whereOf(table)
    val changes = ArrayList<Change>()
    val tally = merge(table, source, target, onRowRead = {}) { change ->
        changes.add(change)
        if (changes.size > MAX_CHANGES) throw SyncStopException(Reason.TOO_MANY_CHANGES, where)
    }
    return TableDiff(
        changes,
        tally.unchanged.toInt(),
        tally.sourceNullKeys.toInt(),
        tally.targetNullKeys.toInt(),
        tally.idDrift.toInt(),
    )
}

/**
 * Result of [compareRows].
 *
 * @property onlyA rows present only in A (an [Insert] in [listed]).
 * @property onlyB rows present only in B (a [Delete] in [listed]).
 * @property different rows present on both sides with a difference in the compared columns (an [Update] in [listed]).
 * @property same rows present on both sides with no difference in the compared columns.
 * @property nullKeysA rows of A with a null in the key, never counted elsewhere.
 * @property nullKeysB rows of B with a null in the key, never counted elsewhere.
 * @property listed the first changes in key order, as many as the list limit allows.
 */
public data class RowComparison(
    public val onlyA: Long,
    public val onlyB: Long,
    public val different: Long,
    public val same: Long,
    public val nullKeysA: Long,
    public val nullKeysB: Long,
    public val listed: List<Change>,
)

private const val CANCEL_CHECK_EVERY: Long = 10_000

/**
 * Compares two row iterators ordered by the table key like [diff], with A as the source and B as the target
 * ([Insert] = only in A, [Delete] = only in B, [Update] = different, before = B row, after = A row).
 * Unlike [diff] there is no ceiling on the counts: only the first [listLimit] changes are kept in memory.
 * [checkCanceled] is called once before the first row and then every 10,000 rows read from either side; whatever
 * it throws propagates. Exception details name the table and columns only, never values.
 */
public fun compareRows(
    table: SyncTable,
    a: Iterator<List<Any?>>,
    b: Iterator<List<Any?>>,
    listLimit: Int,
    checkCanceled: () -> Unit,
): RowComparison {
    val listed = ArrayList<Change>()
    var onlyA = 0L
    var onlyB = 0L
    var different = 0L
    var read = 0L
    checkCanceled()
    val tally = merge(
        table,
        a,
        b,
        onRowRead = {
            read++
            if (read % CANCEL_CHECK_EVERY == 0L) checkCanceled()
        },
    ) { change ->
        when (change) {
            is Insert -> onlyA++
            is Delete -> onlyB++
            is Update -> different++
        }
        if (listed.size < listLimit) listed.add(change)
    }
    return RowComparison(onlyA, onlyB, different, tally.unchanged, tally.sourceNullKeys, tally.targetNullKeys, listed)
}

private fun whereOf(table: SyncTable): String =
    "${table.schema}.${table.name} (key ${table.key.joinToString(",")})"

private class MergeTally(
    val unchanged: Long,
    val sourceNullKeys: Long,
    val targetNullKeys: Long,
    val idDrift: Long,
)

/** The merge loop shared by [diff] and [compareRows]: reports each change to [onChange] and returns the tallies. */
private fun merge(
    table: SyncTable,
    source: Iterator<List<Any?>>,
    target: Iterator<List<Any?>>,
    onRowRead: () -> Unit,
    onChange: (Change) -> Unit,
): MergeTally {
    val names = table.columns.map { it.name }
    val kindOf = table.columns.associate { it.name to it.kind }
    fun index(column: String): Int {
        val i = names.indexOf(column)
        require(i >= 0) { "Column $column is not a column of ${table.schema}.${table.name}" }
        return i
    }
    val keyIdx = table.key.map(::index)
    val compareIdx = table.compare.map(::index)
    val naturalIdx = table.naturalKey?.map(::index)
    val order = KeyOrder(table.key.map { kindOf.getValue(it) })
    val where = whereOf(table)

    class Side(val rows: Iterator<List<Any?>>) {
        var nullKeys = 0L
        var previous: List<Any?>? = null
        var row: List<Any?>? = null
        var key: List<Any?>? = null

        fun advance() {
            row = null
            key = null
            while (rows.hasNext()) {
                val r = rows.next()
                onRowRead()
                val k = keyIdx.map { r[it] }
                if (k.any { it == null }) {
                    nullKeys++
                    continue
                }
                val p = previous
                if (p != null) {
                    val c = order.compare(k, p)
                    if (c < 0) throw SyncStopException(Reason.ORDER, where)
                    if (c == 0) throw SyncStopException(Reason.DUPLICATE_KEY, where)
                }
                previous = k
                row = r
                key = k
                return
            }
        }
    }

    val src = Side(source)
    val tgt = Side(target)
    var unchanged = 0L
    var drift = 0L

    src.advance()
    tgt.advance()
    while (src.row != null || tgt.row != null) {
        val sk = src.key
        val tk = tgt.key
        val c = when {
            sk == null -> 1
            tk == null -> -1
            else -> order.compare(sk, tk)
        }
        when {
            c < 0 -> {
                onChange(Insert(sk!!, src.row!!))
                src.advance()
            }
            c > 0 -> {
                onChange(Delete(tk!!, tgt.row!!))
                tgt.advance()
            }
            else -> {
                val s = src.row!!
                val t = tgt.row!!
                val changed = table.compare.filterIndexed { n, column ->
                    val i = compareIdx[n]
                    !ValueEquality.equal(kindOf.getValue(column), s[i], t[i])
                }
                if (changed.isEmpty()) {
                    unchanged++
                } else {
                    if (naturalIdx != null) {
                        val natural = table.naturalKey!!
                        val differs = naturalIdx.indices.any { n ->
                            !ValueEquality.equal(kindOf.getValue(natural[n]), s[naturalIdx[n]], t[naturalIdx[n]])
                        }
                        if (differs) drift++
                    }
                    onChange(Update(sk!!, t, s, changed))
                }
                src.advance()
                tgt.advance()
            }
        }
    }
    return MergeTally(unchanged, src.nullKeys, tgt.nullKeys, drift)
}
