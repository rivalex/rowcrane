package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ViewOrderTest {

    private fun v(name: String) = TableRef("app", name)

    @Test
    fun `three chained views given in reverse order come out dependencies first`() {
        val a = v("a")
        val b = v("b")
        val c = v("c")
        // a selects from b, b selects from c.
        val sorted = ViewOrder.sort(listOf(a, b, c), mapOf(a to setOf(b), b to setOf(c)))
        assertEquals(listOf(c, b, a), sorted)
    }

    @Test
    fun `unrelated views keep their order and a dependency on another schema is honoured`() {
        val x = TableRef("one", "x")
        val y = TableRef("two", "y")
        val z = TableRef("one", "z")
        assertEquals(listOf(y, x, z), ViewOrder.sort(listOf(x, y, z), mapOf(x to setOf(y))))
        assertEquals(listOf(x, y, z), ViewOrder.sort(listOf(x, y, z), emptyMap()))
    }

    @Test
    fun `a dependency on something that is not a dumped view is ignored`() {
        val a = v("a")
        assertEquals(listOf(a), ViewOrder.sort(listOf(a), mapOf(a to setOf(v("table_like")))))
    }

    @Test
    fun `a cycle is refused`() {
        val a = v("a")
        val b = v("b")
        assertThrows(IllegalStateException::class.java) {
            ViewOrder.sort(listOf(a, b), mapOf(a to setOf(b), b to setOf(a)))
        }
    }
}
