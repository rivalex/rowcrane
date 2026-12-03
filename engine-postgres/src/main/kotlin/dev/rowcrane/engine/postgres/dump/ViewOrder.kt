package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef

/**
 * Orders views so that a view comes after every view it selects from. Pure: the dependencies are read from the
 * catalog by [PostgresDumpCatalog.viewOrder].
 */
public object ViewOrder {

    /**
     * Returns [views] with each view after the views it depends on, otherwise in the given order.
     * [dependencies] maps a view to the views it selects from; entries that are not in [views] are ignored.
     *
     * @throws IllegalStateException when the dependencies form a cycle (PostgreSQL cannot create one).
     */
    public fun sort(views: List<TableRef>, dependencies: Map<TableRef, Set<TableRef>>): List<TableRef> {
        val known = views.toSet()
        val done = LinkedHashSet<TableRef>()
        while (done.size < views.size) {
            val next = views.firstOrNull { view ->
                view !in done && dependencies[view].orEmpty().all { it == view || it !in known || it in done }
            }
            checkNotNull(next) { "Views depend on each other in a cycle: " + views.filter { it !in done } }
            done.add(next)
        }
        return done.toList()
    }
}
