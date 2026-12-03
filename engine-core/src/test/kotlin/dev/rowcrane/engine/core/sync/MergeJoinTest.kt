package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.sync.SyncStopException.Reason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MergeJoinTest {

    private val t = table("users")

    private fun row(id: Any?, name: String?, code: String?): List<Any?> = listOf(id, name, code)

    private fun run(source: List<List<Any?>>, target: List<List<Any?>>, table: SyncTable = t) =
        diff(table, source.iterator(), target.iterator())

    @Test
    fun `row only in source is an insert`() {
        val d = run(listOf(row(1, "a", "x")), emptyList())
        assertEquals(listOf<Change>(Insert(listOf(1), row(1, "a", "x"))), d.changes)
    }

    @Test
    fun `row only in target is a delete`() {
        val d = run(emptyList(), listOf(row(1, "a", "x")))
        assertEquals(listOf<Change>(Delete(listOf(1), row(1, "a", "x"))), d.changes)
    }

    @Test
    fun `matched row with different columns is an update naming them`() {
        val d = run(listOf(row(1, "a", "y")), listOf(row(1, "a", "x")))
        assertEquals(listOf<Change>(Update(listOf(1), row(1, "a", "x"), row(1, "a", "y"), listOf("code"))), d.changes)
        assertEquals(0, d.unchanged)
    }

    @Test
    fun `equal rows are counted as unchanged`() {
        val d = run(listOf(row(1, "a", "x"), row(2, "b", "y")), listOf(row(1, "a", "x"), row(2, "b", "y")))
        assertTrue(d.changes.isEmpty())
        assertEquals(2, d.unchanged)
    }

    @Test
    fun `merge interleaves inserts updates and deletes`() {
        val d = run(
            listOf(row(1, "a", "x"), row(3, "c", "z"), row(4, "d", "w")),
            listOf(row(1, "a", "x"), row(2, "b", "y"), row(4, "D", "w")),
        )
        assertEquals(1, d.unchanged)
        assertEquals(listOf("Delete", "Insert", "Update"), d.changes.map { it::class.simpleName!! }.sorted())
        assertEquals(listOf(listOf<Any?>(2), listOf(3), listOf(4)), d.changes.map { it.key })
    }

    @Test
    fun `null keys are counted per side and never in changes`() {
        val d = run(
            listOf(row(null, "a", "x"), row(1, "a", "x"), row(null, "b", "x")),
            listOf(row(null, "c", "x"), row(1, "a", "x")),
        )
        assertEquals(2, d.sourceNullKeys)
        assertEquals(1, d.targetNullKeys)
        assertTrue(d.changes.isEmpty())
        assertEquals(1, d.unchanged)
    }

    @Test
    fun `lower key stops with ORDER`() {
        val e = assertThrows<SyncStopException> { run(listOf(row(2, "a", "x"), row(1, "a", "x")), emptyList()) }
        assertEquals(Reason.ORDER, e.reason)
        val e2 = assertThrows<SyncStopException> { run(emptyList(), listOf(row(2, "a", "x"), row(1, "a", "x"))) }
        assertEquals(Reason.ORDER, e2.reason)
    }

    @Test
    fun `text keys are ordered by UTF-8 bytes`() {
        val text = t.copy(columns = listOf(col("id"), col("name"), col("code")))
        val d = run(listOf(row("\uFFFF", "a", "x"), row("\uD800\uDC00", "b", "y")), emptyList(), text)
        assertEquals(listOf<Change>(
            Insert(listOf("\uFFFF"), row("\uFFFF", "a", "x")),
            Insert(listOf("\uD800\uDC00"), row("\uD800\uDC00", "b", "y")),
        ), d.changes)
    }

    @Test
    fun `equal key stops with DUPLICATE_KEY`() {
        val e = assertThrows<SyncStopException> { run(listOf(row(1, "a", "x"), row(1, "b", "x")), emptyList()) }
        assertEquals(Reason.DUPLICATE_KEY, e.reason)
    }

    @Test
    fun `exception detail names the table and never row values`() {
        val e = assertThrows<SyncStopException> { run(listOf(row(77, "secret", "x"), row(77, "secret", "x")), emptyList()) }
        val detail = e.detail!!
        assertTrue(detail.contains("users"))
        assertFalse(detail.contains("77"))
        assertFalse(detail.contains("secret"))
    }

    @Test
    fun `natural key difference on an update counts as id drift`() {
        val nk = table("users", naturalKey = listOf("code"))
        val d = run(listOf(row(1, "a", "y")), listOf(row(1, "a", "x")), nk)
        assertEquals(1, d.idDrift)
        val same = run(listOf(row(1, "b", "x")), listOf(row(1, "a", "x")), nk)
        assertEquals(0, same.idDrift)
    }

    @Test
    fun `no id drift without a natural key`() {
        val d = run(listOf(row(1, "a", "y")), listOf(row(1, "a", "x")))
        assertEquals(0, d.idDrift)
    }

    @Test
    fun `more than the change cap stops with TOO_MANY_CHANGES`() {
        val rows = (1..MAX_CHANGES + 1).asSequence().map { row(it, "a", "x") }
        val e = assertThrows<SyncStopException> { diff(t, rows.iterator(), emptyList<List<Any?>>().iterator()) }
        assertEquals(Reason.TOO_MANY_CHANGES, e.reason)
        val ok = diff(t, (1..MAX_CHANGES).asSequence().map { row(it, "a", "x") }.iterator(), emptyList<List<Any?>>().iterator())
        assertEquals(MAX_CHANGES, ok.changes.size)
    }

    @Test
    fun `values after the table columns travel unchanged and are not compared`() {
        val d = run(
            listOf(row(1, "a", "x") + "s1", row(2, "a", "y") + "s2", row(3, "c", "z") + "s3"),
            listOf(row(1, "a", "x") + "t1", row(2, "a", "x") + "t2", row(4, "d", "w") + "t4"),
        )
        // Row 1 differs only in the trailing value: unchanged, not an update.
        assertEquals(1, d.unchanged)
        assertEquals(
            listOf<Change>(
                Update(listOf(2), row(2, "a", "x") + "t2", row(2, "a", "y") + "s2", listOf("code")),
                Insert(listOf(3), row(3, "c", "z") + "s3"),
                Delete(listOf(4), row(4, "d", "w") + "t4"),
            ),
            d.changes,
        )
    }

    private fun compare(
        a: List<List<Any?>>,
        b: List<List<Any?>>,
        listLimit: Int = 100,
        checkCanceled: () -> Unit = {},
    ) = compareRows(t, a.iterator(), b.iterator(), listLimit, checkCanceled)

    private val mixedA = listOf(row(1, "a", "x"), row(3, "c", "z"), row(4, "d", "w"), row(5, "e", "v"))
    private val mixedB = listOf(row(1, "a", "x"), row(2, "b", "y"), row(4, "D", "w"), row(6, "f", "u"))

    @Test
    fun `compareRows counts only in A only in B different and same`() {
        val r = compare(mixedA, mixedB)
        assertEquals(2, r.onlyA)
        assertEquals(2, r.onlyB)
        assertEquals(1, r.different)
        assertEquals(1, r.same)
        assertEquals(
            listOf<Change>(
                Delete(listOf(2), row(2, "b", "y")),
                Insert(listOf(3), row(3, "c", "z")),
                Update(listOf(4), row(4, "D", "w"), row(4, "d", "w"), listOf("name")),
                Insert(listOf(5), row(5, "e", "v")),
                Delete(listOf(6), row(6, "f", "u")),
            ),
            r.listed,
        )
    }

    @Test
    fun `compareRows list limit 0 lists nothing and still counts`() {
        val r = compare(mixedA, mixedB, listLimit = 0)
        assertTrue(r.listed.isEmpty())
        assertEquals(2, r.onlyA)
        assertEquals(2, r.onlyB)
        assertEquals(1, r.different)
        assertEquals(1, r.same)
    }

    @Test
    fun `compareRows list limit 2 keeps the first two changes in key order`() {
        val r = compare(mixedA, mixedB, listLimit = 2)
        assertEquals(listOf(listOf<Any?>(2), listOf(3)), r.listed.map { it.key })
        assertEquals(2, r.onlyA)
        assertEquals(2, r.onlyB)
        assertEquals(1, r.different)
    }

    @Test
    fun `compareRows list limit above the number of changes lists them all`() {
        val r = compare(mixedA, mixedB, listLimit = 1000)
        assertEquals(5, r.listed.size)
    }

    @Test
    fun `compareRows counts more changes than the diff ceiling without a stop`() {
        val total = MAX_CHANGES + 5
        val rows = (1..total).asSequence().map { row(it, "a", "x") }
        val r = compareRows(t, rows.iterator(), emptyList<List<Any?>>().iterator(), 3, {})
        assertEquals(total.toLong(), r.onlyA)
        assertEquals(0, r.onlyB)
        assertEquals(3, r.listed.size)
    }

    @Test
    fun `compareRows stops with ORDER and DUPLICATE_KEY`() {
        val order = assertThrows<SyncStopException> { compare(listOf(row(2, "a", "x"), row(1, "a", "x")), emptyList()) }
        assertEquals(Reason.ORDER, order.reason)
        val order2 = assertThrows<SyncStopException> { compare(emptyList(), listOf(row(2, "a", "x"), row(1, "a", "x"))) }
        assertEquals(Reason.ORDER, order2.reason)
        val dup = assertThrows<SyncStopException> { compare(listOf(row(1, "a", "x"), row(1, "b", "x")), emptyList()) }
        assertEquals(Reason.DUPLICATE_KEY, dup.reason)
        val dup2 = assertThrows<SyncStopException> { compare(emptyList(), listOf(row(1, "a", "x"), row(1, "b", "x"))) }
        assertEquals(Reason.DUPLICATE_KEY, dup2.reason)
    }

    @Test
    fun `compareRows counts null keys per side and never as changes`() {
        val r = compare(
            listOf(row(null, "a", "x"), row(1, "a", "x"), row(null, "b", "x")),
            listOf(row(null, "c", "x"), row(1, "a", "x")),
        )
        assertEquals(2, r.nullKeysA)
        assertEquals(1, r.nullKeysB)
        assertEquals(1, r.same)
        assertEquals(0, r.onlyA + r.onlyB + r.different)
        assertTrue(r.listed.isEmpty())
    }

    @Test
    fun `compareRows calls checkCanceled before the first row and every 10000 rows read`() {
        var calls = 0
        compare(emptyList(), emptyList(), checkCanceled = { calls++ })
        assertEquals(1, calls)

        calls = 0
        val a = (1..15_000).map { row(it, "a", "x") }
        val b = (1..15_000).map { row(it, "a", "x") }
        compare(a, b, checkCanceled = { calls++ })
        // Once before the first row, then after 10,000, 20,000 and 30,000 rows read: 30,000 rows in total.
        assertEquals(4, calls)
    }

    @Test
    fun `compareRows propagates what checkCanceled throws`() {
        val before = assertThrows<IllegalStateException> {
            compare(mixedA, mixedB, checkCanceled = { throw IllegalStateException("canceled") })
        }
        assertEquals("canceled", before.message)

        var calls = 0
        val rows = (1..25_000).map { row(it, "a", "x") }
        val later = assertThrows<IllegalStateException> {
            compare(rows, emptyList(), checkCanceled = { if (++calls == 2) throw IllegalStateException("stop") })
        }
        assertEquals("stop", later.message)
    }
}
