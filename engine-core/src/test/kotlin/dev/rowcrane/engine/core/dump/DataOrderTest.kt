package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DataOrderTest {

    private fun t(name: String) = TableRef("s", name)

    @Test
    fun `a child that sorts before its parent comes after it`() {
        val result = DataOrder.sort(listOf(t("a_child"), t("z_parent")), mapOf(t("a_child") to setOf(t("z_parent"))))
        assertEquals(listOf(t("z_parent"), t("a_child")), result.order)
        assertEquals(emptyList<TableRef>(), result.cycle)
    }

    @Test
    fun `unrelated tables keep the given order`() {
        val tables = listOf(t("c"), t("a"), t("b"))
        assertEquals(tables, DataOrder.sort(tables, emptyMap()).order)
    }

    @Test
    fun `a chain is ordered from the root`() {
        val result = DataOrder.sort(
            listOf(t("a"), t("b"), t("c")),
            mapOf(t("a") to setOf(t("b")), t("b") to setOf(t("c"))),
        )
        assertEquals(listOf(t("c"), t("b"), t("a")), result.order)
    }

    @Test
    fun `a two table cycle keeps the given order and is listed`() {
        val result = DataOrder.sort(
            listOf(t("b"), t("a")),
            mapOf(t("a") to setOf(t("b")), t("b") to setOf(t("a"))),
        )
        assertEquals(listOf(t("b"), t("a")), result.order)
        assertEquals(listOf(t("b"), t("a")), result.cycle)
    }

    @Test
    fun `a self reference is listed and does not block the table`() {
        val result = DataOrder.sort(listOf(t("tree"), t("leaf")), mapOf(t("tree") to setOf(t("tree"))))
        assertEquals(listOf(t("tree"), t("leaf")), result.order)
        assertEquals(listOf(t("tree")), result.cycle)
    }

    @Test
    fun `a cycle comes after its parents and before its children`() {
        val result = DataOrder.sort(
            listOf(t("child"), t("x"), t("y"), t("root")),
            mapOf(
                t("child") to setOf(t("x")),
                t("x") to setOf(t("y"), t("root")),
                t("y") to setOf(t("x")),
            ),
        )
        assertEquals(listOf(t("root"), t("x"), t("y"), t("child")), result.order)
        assertEquals(listOf(t("x"), t("y")), result.cycle)
    }

    @Test
    fun `a table outside the list is ignored`() {
        val result = DataOrder.sort(listOf(t("a")), mapOf(t("a") to setOf(t("gone"))))
        assertEquals(listOf(t("a")), result.order)
        assertEquals(emptyList<TableRef>(), result.cycle)
    }
}
