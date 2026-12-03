package dev.rowcrane.engine.core.compare

import dev.rowcrane.engine.core.sync.Delete
import dev.rowcrane.engine.core.sync.Insert
import dev.rowcrane.engine.core.sync.KeyText
import dev.rowcrane.engine.core.sync.MaskRules
import dev.rowcrane.engine.core.sync.SyncCsv
import dev.rowcrane.engine.core.sync.Update
import dev.rowcrane.engine.core.sync.ValueText

/**
 * The CSV of a Quick Compare result (RFC 4180): one line per listed difference with the table, where the row is (`only
 * in A`, `only in B` or `different`), the key and the columns that differ, then a column, A value and B value triple
 * per column of the row. The file is written with [SyncCsv.write]. It holds row data, so it is never logged. The
 * values of the columns the [MaskRules] name, and the key and every value of a table whose rows are masked as a whole,
 * are written as [MaskRules.MASK]; a null stays empty.
 */
public object QuickCompareCsv {

    private const val EOL = "\r\n"
    private val FIXED = listOf("table", "where", "key", "differing columns")
    private val TRIPLE = listOf("column", "A value", "B value")

    public fun csv(tables: List<TableComparison>, mask: MaskRules): String {
        class Line(val fixed: List<String>, val triples: List<List<String>>)

        val lines = ArrayList<Line>()
        for (table in tables) {
            val rows = table.rows ?: continue
            val layout = table.layout ?: continue
            val name = table.pair.a?.name ?: continue
            val wholeRow = mask.wholeRow(name)
            for (change in rows.listed) {
                val where = when (change) {
                    is Insert -> "only in A"
                    is Delete -> "only in B"
                    is Update -> "different"
                }
                val differing = (change as? Update)?.changed?.joinToString(", ").orEmpty()
                val key = if (mask.key(name, layout.key)) MaskRules.MASK else KeyText.of(change.key)
                val triples = QuickCompareRules.detail(change, layout).map { line ->
                    val masked = wholeRow || mask.column(name, line.column)
                    listOf(
                        line.column,
                        if (line.hasA) text(line.a, masked) else "",
                        if (line.hasB) text(line.b, masked) else "",
                    )
                }
                lines.add(Line(listOf(name, where, key, differing), triples))
            }
        }
        val width = lines.maxOfOrNull { it.triples.size } ?: 0
        val header = FIXED + List(width) { TRIPLE }.flatten()
        val out = StringBuilder()
        out.append(header.joinToString(",") { SyncCsv.field(it) }).append(EOL)
        for (line in lines) {
            val fields = ArrayList<String>(line.fixed)
            line.triples.forEach { fields.addAll(it) }
            while (fields.size < header.size) fields.add("")
            out.append(fields.joinToString(",") { SyncCsv.field(it) }).append(EOL)
        }
        return out.toString()
    }

    /** A null stays empty, so the file still tells a value that is set from one that is not. */
    private fun text(value: Any?, masked: Boolean): String =
        if (masked && value != null) MaskRules.MASK else ValueText.plain(value)
}
