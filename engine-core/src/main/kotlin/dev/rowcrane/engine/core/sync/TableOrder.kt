package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.sync.SyncStopException.Reason

/** Orders tables by foreign keys. Inserts and updates run in [order], deletes in its reverse. */
public object TableOrder {

    /**
     * Parents before children, stable for unrelated tables. A table that references itself is not a cycle: its rows
     * are ordered inside the table by [SyncRun]. Throws FK_CYCLE on a cycle between two or more tables.
     */
    public fun order(tables: List<SyncTable>): List<SyncTable> {
        val parentsOf = tables.mapIndexed { i, child ->
            child.foreignKeys.mapNotNull { fk ->
                tables.indexOfFirst { it.schema == fk.refSchema && it.name == fk.refTable }.takeIf { it >= 0 && it != i }
            }.toSet()
        }
        val done = LinkedHashSet<Int>()
        while (done.size < tables.size) {
            val next = tables.indices.firstOrNull { it !in done && done.containsAll(parentsOf[it]) }
            if (next == null) {
                val names = tables.indices.filter { it !in done }.joinToString(", ") { "${tables[it].schema}.${tables[it].name}" }
                throw SyncStopException(Reason.FK_CYCLE, names)
            }
            done.add(next)
        }
        return done.map { tables[it] }
    }
}
