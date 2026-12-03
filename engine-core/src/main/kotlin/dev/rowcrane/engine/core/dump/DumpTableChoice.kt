package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import java.util.Locale

/**
 * The choice of the dump dialog grid: for every listed table, whether it is dumped and whether its data is dumped.
 * Rows are addressed by their index in [tables], which keeps the given order.
 *
 * @param tables the tables listed, in display order.
 * @param selected tables checked at the start; when empty, every table is checked. A table not listed is ignored.
 * @param remembered tables whose data was left out last time, or null for the first time: the default names apply.
 * @param defaultNames names of the tables whose data is left out the first time and by [defaultExclusions].
 */
public class DumpTableChoice(
    public val tables: List<TableRef>,
    selected: Set<TableRef>,
    remembered: Set<TableRef>?,
    private val defaultNames: Set<String> = DumpDefaults.DEFAULT_DATA_EXCLUDED,
) {
    private val dumpFlags: BooleanArray = BooleanArray(tables.size) { selected.isEmpty() || tables[it] in selected }
    private val dataFlags: BooleanArray

    init {
        val excluded = remembered ?: DumpDefaults.dataExcludedFirstTime(tables, defaultNames)
        dataFlags = BooleanArray(tables.size) { tables[it] !in excluded }
    }

    /** True when row [index] is dumped. */
    public fun dump(index: Int): Boolean = dumpFlags[index]

    /** True when the data of row [index] is dumped. */
    public fun data(index: Int): Boolean = dataFlags[index]

    /** Checks or unchecks Dump of row [index]. */
    public fun setDump(index: Int, value: Boolean) {
        dumpFlags[index] = value
    }

    /** Stores the Data value of row [index], also when the row is not editable. */
    public fun setData(index: Int, value: Boolean) {
        dataFlags[index] = value
    }

    /** The Data box of row [index] can be changed only when the row is dumped and [content] holds data. */
    public fun dataEditable(index: Int, content: DumpContent): Boolean = dump(index) && content != DumpContent.STRUCTURE

    /** The indexes of the rows whose name contains the trimmed [filter], ignoring case; a blank filter shows every row. */
    public fun visible(filter: String): List<Int> {
        val needle = filter.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return tables.indices.toList()
        return tables.indices.filter { qualifiedName(tables[it]).lowercase(Locale.ROOT).contains(needle) }
    }

    /** Sets Dump of the rows at [indexes]. */
    public fun setDumpAll(indexes: List<Int>, value: Boolean) {
        indexes.forEach { dumpFlags[it] = value }
    }

    /** Sets Data of the rows at [indexes]. */
    public fun setDataAll(indexes: List<Int>, value: Boolean) {
        indexes.forEach { dataFlags[it] = value }
    }

    /** Unchecks Data of the tables named in the default names among the rows at [indexes]; every other row is left unchanged. */
    public fun defaultExclusions(indexes: List<Int>) {
        indexes.filter { tables[it].name in defaultNames }.forEach { dataFlags[it] = false }
    }

    /** True when the tables are not empty and every row is dumped. */
    public fun isWhole(): Boolean = tables.isNotEmpty() && dumpFlags.all { it }

    /** The number of rows dumped. */
    public fun dumpedCount(): Int = dumpFlags.count { it }

    /** The number of rows dumped with their data; 0 for a structure-only [content]. */
    public fun withDataCount(content: DumpContent): Int =
        if (content == DumpContent.STRUCTURE) 0 else tables.indices.count { dumpFlags[it] && dataFlags[it] }

    /**
     * The number of tables the file holds: with a data-only [content] the file has no structure, so a dumped row without
     * Data is not in it; otherwise every dumped row.
     */
    public fun inFileCount(content: DumpContent): Int =
        if (content == DumpContent.DATA) withDataCount(content) else dumpedCount()

    /** True when at least one row is dumped. */
    public fun anyDumped(): Boolean = dumpFlags.any { it }

    /** The options of the dump: no table list when every row is dumped; a row not dumped is never in dataExcluded. */
    public fun options(content: DumpContent): DumpOptions {
        val dumped = dumpedRefs()
        val withoutData = dumpedWithoutData()
        return DumpOptions(content, if (isWhole()) null else dumped, withoutData)
    }

    /**
     * The tables whose data is remembered for the next dialog: null for a structure-only [content]. Otherwise the
     * [previous] choice (or the default names when null) restricted to the listed tables, with the dumped rows
     * replaced by their current choice.
     */
    public fun rememberedAfter(previous: Set<TableRef>?, content: DumpContent): Set<TableRef>? {
        if (content == DumpContent.STRUCTURE) return null
        val base = previous ?: DumpDefaults.dataExcludedFirstTime(tables, defaultNames)
        return (base intersect tables.toSet()) - dumpedRefs() + dumpedWithoutData()
    }

    /** The summary line of the dialog. */
    public fun summary(content: DumpContent): MessageText {
        val n = tables.size.toString()
        return when {
            !anyDumped() -> MessageText("dialog.dump.summary.none", emptyList())
            isWhole() -> MessageText(
                "dialog.dump.summary.whole",
                listOf(inFileCount(content).toString(), withDataCount(content).toString()),
            )
            else -> MessageText(
                "dialog.dump.summary.some",
                listOf(inFileCount(content).toString(), n, withDataCount(content).toString()),
            )
        }
    }

    /**
     * The values of the summary of the last wizard step: the tables in the file ("k of n", or "n" for the whole
     * database), how many with data, and whether views and the other objects are in the file (only for the whole
     * database with a content that holds the structure).
     */
    public fun recap(content: DumpContent): DumpRecap = DumpRecap(
        tables = if (isWhole()) {
            MessageText("dialog.dump.recap.tables.whole", listOf(inFileCount(content).toString()))
        } else {
            MessageText("dialog.dump.recap.tables.some", listOf(inFileCount(content).toString(), tables.size.toString()))
        },
        withData = withDataCount(content).toString(),
        objects = MessageText(
            if (isWhole() && content != DumpContent.DATA) "dialog.dump.recap.objects.included" else "dialog.dump.recap.objects.left",
            emptyList(),
        ),
    )

    private fun dumpedRefs(): Set<TableRef> = tables.filterIndexed { i, _ -> dumpFlags[i] }.toSet()

    private fun dumpedWithoutData(): Set<TableRef> =
        tables.filterIndexed { i, _ -> dumpFlags[i] && !dataFlags[i] }.toSet()

    private fun qualifiedName(table: TableRef): String =
        if (table.schema == null) table.name else "${table.schema}.${table.name}"
}

/** The values of the wizard summary: [tables] and [objects] are messages, [withData] a count. */
public data class DumpRecap(val tables: MessageText, val withData: String, val objects: MessageText)
