package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import java.util.BitSet

/**
 * Orders the data of a dump by foreign keys, parents before children, so that the rows load into a database that
 * already has its foreign keys. Pure: the keys come from the model.
 */
public object DataOrder {

    /**
     * @property order every table, each after the tables it references, otherwise in the given order.
     * @property cycle the tables that are part of a foreign-key cycle or reference themselves, in the given order.
     */
    public class Result(public val order: List<TableRef>, public val cycle: List<TableRef>)

    /**
     * Sorts [tables]. [parents] maps a table to the tables its foreign keys reference; entries that are not in
     * [tables] are ignored. Tables that depend on each other in a cycle (a table that references itself counts as
     * one) keep the given order among themselves and are listed in [Result.cycle]; the cycle as a whole still comes
     * after the tables it references and before the tables that reference it.
     */
    public fun sort(tables: List<TableRef>, parents: Map<TableRef, Set<TableRef>>): Result {
        val index = HashMap<TableRef, Int>()
        tables.forEachIndexed { i, t -> index.putIfAbsent(t, i) }
        val parentIndexes = tables.map { t -> parents[t].orEmpty().mapNotNull { index[it] }.toSet() }

        // reach[i]: the tables that i references directly or through other tables (i only when it is in a cycle).
        val reach = tables.indices.map { start ->
            val seen = BitSet(tables.size)
            val stack = ArrayDeque<Int>()
            parentIndexes[start].forEach { stack.addLast(it) }
            while (stack.isNotEmpty()) {
                val next = stack.removeLast()
                if (seen.get(next)) continue
                seen.set(next)
                parentIndexes[next].forEach { if (!seen.get(it)) stack.addLast(it) }
            }
            seen
        }
        val inCycle = tables.indices.filter { reach[it].get(it) }
        // A component is the smallest index of the tables that reach each other.
        val component = IntArray(tables.size) { i ->
            if (!reach[i].get(i)) i else tables.indices.first { j -> j == i || (reach[i].get(j) && reach[j].get(i)) }
        }
        val members = tables.indices.groupBy { component[it] }
        val unitParents = members.mapValues { (unit, indexes) ->
            indexes.flatMap { parentIndexes[it] }.map { component[it] }.filter { it != unit }.toSet()
        }

        val done = HashSet<Int>()
        val order = ArrayList<TableRef>(tables.size)
        val units = members.keys.sorted()
        while (done.size < units.size) {
            val next = units.first { it !in done && done.containsAll(unitParents.getValue(it)) }
            done.add(next)
            members.getValue(next).forEach { order.add(tables[it]) }
        }
        return Result(order, inCycle.map { tables[it] })
    }
}
