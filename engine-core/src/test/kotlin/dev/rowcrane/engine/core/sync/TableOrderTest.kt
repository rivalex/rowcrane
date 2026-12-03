package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.sync.SyncStopException.Reason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TableOrderTest {

    private fun names(tables: List<SyncTable>) = tables.map { it.name }

    @Test
    fun `chain puts parents before children`() {
        val c = table("c", listOf(fk("b")))
        val b = table("b", listOf(fk("a")))
        val a = table("a")
        assertEquals(listOf("a", "b", "c"), names(TableOrder.order(listOf(c, b, a))))
    }

    @Test
    fun `independent tables keep input order`() {
        val tables = listOf(table("z"), table("m"), table("a"))
        assertEquals(listOf("z", "m", "a"), names(TableOrder.order(tables)))
    }

    @Test
    fun `foreign key to a table not in the list is ignored`() {
        val tables = listOf(table("b", listOf(fk("outside"))), table("a"))
        assertEquals(listOf("b", "a"), names(TableOrder.order(tables)))
    }

    @Test
    fun `foreign key to another schema is not the same table`() {
        val tables = listOf(table("b", listOf(fk("a", "other"))), table("a"))
        assertEquals(listOf("b", "a"), names(TableOrder.order(tables)))
    }

    @Test
    fun `cycle stops with FK_CYCLE naming the tables`() {
        val tables = listOf(table("a", listOf(fk("b"))), table("b", listOf(fk("a"))), table("c"))
        val e = assertThrows<SyncStopException> { TableOrder.order(tables) }
        assertEquals(Reason.FK_CYCLE, e.reason)
        assertTrue(e.detail!!.contains("a") && e.detail!!.contains("b"))
    }

    @Test
    fun `a table that references itself is not a cycle and keeps its place among the others`() {
        val tables = listOf(table("child", listOf(fk("tree"))), table("tree", listOf(fk("tree"))), table("z"))
        assertEquals(listOf("tree", "child", "z"), names(TableOrder.order(tables)))
    }

    @Test
    fun `a self reference inside a cycle of two tables still stops naming only the cycle`() {
        val tables = listOf(table("a", listOf(fk("a"), fk("b"))), table("b", listOf(fk("a"))))
        val e = assertThrows<SyncStopException> { TableOrder.order(tables) }
        assertEquals(Reason.FK_CYCLE, e.reason)
        assertEquals("public.a, public.b", e.detail)
    }
}
