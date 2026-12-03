package dev.rowcrane.engine.mysql.dump

/**
 * Decides when a multi-row `INSERT` ends: after [maxRows] rows or [maxBytes] bytes of text, whichever comes first.
 * A row larger than [maxBytes] is a statement of its own. One instance follows one table; it is not thread-safe.
 */
public class MysqlStatementBound(
    private val maxRows: Int = MAX_ROWS,
    private val maxBytes: Int = MAX_BYTES,
) {
    private var rows = 0
    private var bytes = 0L

    /**
     * Registers a row of [rowBytes] bytes of text. Returns `true` when a new `INSERT` statement must start with this
     * row (the previous one, if any, ends before it), `false` when the row joins the current statement.
     */
    public fun beginRow(rowBytes: Int): Boolean {
        val startsNew = rows == 0 || rows >= maxRows || bytes + rowBytes > maxBytes
        if (startsNew) {
            rows = 1
            bytes = rowBytes.toLong()
        } else {
            rows++
            bytes += rowBytes
        }
        return startsNew
    }

    /** Forgets the current statement: the next row starts a new one. */
    public fun reset() {
        rows = 0
        bytes = 0
    }

    public companion object {
        public const val MAX_ROWS: Int = 1_000
        public const val MAX_BYTES: Int = 1024 * 1024
    }
}
