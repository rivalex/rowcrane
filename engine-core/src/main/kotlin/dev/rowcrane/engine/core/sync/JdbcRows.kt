package dev.rowcrane.engine.core.sync

import java.sql.Connection
import java.sql.ResultSet

private const val FETCH_SIZE = 1000

internal fun <T> rows(connection: Connection, sql: String, table: SyncTable, block: (Iterator<List<Any?>>) -> T): T =
    connection.createStatement().use { st ->
        st.fetchSize = FETCH_SIZE
        st.executeQuery(sql).use { rs ->
            block(iterator(rs, table.columns.size + table.columns.count { it.kind == ColumnKind.JSON }))
        }
    }

internal fun iterator(rs: ResultSet, width: Int): Iterator<List<Any?>> = object : Iterator<List<Any?>> {
    private var peeked = false
    private var has = false

    override fun hasNext(): Boolean {
        if (!peeked) {
            has = rs.next()
            peeked = true
        }
        return has
    }

    override fun next(): List<Any?> {
        if (!hasNext()) throw NoSuchElementException()
        peeked = false
        return List(width) { rs.getObject(it + 1) }
    }
}

/** Runs [block], then ends the transaction with a rollback and puts the connection settings back. */
internal fun <T> restoring(connection: Connection, block: () -> T): T {
    val autoCommit = connection.autoCommit
    val readOnly = connection.isReadOnly
    val isolation = connection.transactionIsolation
    try {
        return block()
    } finally {
        runCatching { connection.rollback() }
        runCatching { connection.isReadOnly = readOnly }
        runCatching { connection.transactionIsolation = isolation }
        runCatching { connection.autoCommit = autoCommit }
    }
}
