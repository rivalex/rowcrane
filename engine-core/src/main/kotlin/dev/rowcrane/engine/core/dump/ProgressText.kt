package dev.rowcrane.engine.core.dump

import java.util.Locale

/** The one line of text of the progress of a dump or a restore, built from the fields the engine reports. */
public object ProgressText {
    /** Key `task.dump.line.phase`, or `task.dump.line` once a table has started. */
    public fun dump(phase: String, table: String?, index: Int, total: Int, rows: Long): MessageText =
        if (table == null) {
            MessageText("task.dump.line.phase", listOf(phase))
        } else {
            MessageText("task.dump.line", listOf(phase, table, index.toString(), total.toString(), rows.toString()))
        }

    /**
     * Key `task.restore.line.table` when a [table] is loading, `task.restore.line.statement` when only a [kind] of
     * statement is known, else `task.restore.line.phase`. The last argument is the percentage with no decimals.
     */
    public fun restore(phase: String, kind: String?, table: String?, index: Int, total: Int, fraction: Double): MessageText {
        val percent = String.format(Locale.ROOT, "%.0f", fraction.coerceIn(0.0, 1.0) * 100)
        return when {
            table != null ->
                MessageText("task.restore.line.table", listOf(phase, table, index.toString(), total.toString(), percent))
            kind != null -> MessageText("task.restore.line.statement", listOf(phase, kind, percent))
            else -> MessageText("task.restore.line.phase", listOf(phase, percent))
        }
    }
}
