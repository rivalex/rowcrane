package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DumpTableChoiceTest {
    private val users = TableRef("public", "users")
    private val orders = TableRef("public", "orders")
    private val sessions = TableRef("public", "sessions")
    private val plain = TableRef(null, "Plain")
    private val all = listOf(users, orders, sessions, plain)

    private fun choice(selected: Set<TableRef> = emptySet(), remembered: Set<TableRef>? = null) =
        DumpTableChoice(all, selected, remembered)

    @Test
    fun `no selection checks every Dump and unchecks Data on Laravel tables when nothing is remembered`() {
        val c = choice()
        assertTrue(all.indices.all { c.dump(it) })
        assertEquals(listOf(true, true, false, true), all.indices.map { c.data(it) })
    }

    @Test
    fun `a remembered empty set unchecks no Data, Laravel included`() {
        val c = choice(remembered = emptySet())
        assertTrue(all.indices.all { c.data(it) })
    }

    @Test
    fun `a selection checks only the selected rows and ignores a selected table not listed`() {
        val c = choice(selected = setOf(orders, TableRef("public", "gone")))
        assertEquals(listOf(false, true, false, false), all.indices.map { c.dump(it) })
    }

    @Test
    fun `Data is editable only with Dump and for a content that holds data`() {
        val c = choice(selected = setOf(users))
        assertTrue(c.dataEditable(0, DumpContent.STRUCTURE_AND_DATA))
        assertTrue(c.dataEditable(0, DumpContent.DATA))
        assertFalse(c.dataEditable(0, DumpContent.STRUCTURE))
        assertFalse(c.dataEditable(1, DumpContent.STRUCTURE_AND_DATA))
    }

    @Test
    fun `setData on a row that is not editable only stores the value`() {
        val c = choice(selected = setOf(users))
        c.setData(1, false)
        assertFalse(c.data(1))
        assertFalse(c.dump(1))
    }

    @Test
    fun `options gives null tables when every row is dumped and the dumped set when one is not`() {
        val c = choice()
        assertNull(c.options(DumpContent.STRUCTURE_AND_DATA).tables)
        assertEquals(setOf(sessions), c.options(DumpContent.STRUCTURE_AND_DATA).dataExcluded)
        c.setDump(1, false)
        assertEquals(setOf(users, sessions, plain), c.options(DumpContent.STRUCTURE_AND_DATA).tables)
    }

    @Test
    fun `a row without Dump and without Data is not in dataExcluded`() {
        val c = choice()
        c.setDump(2, false)
        c.setDump(1, false)
        c.setData(1, false)
        val options = c.options(DumpContent.STRUCTURE_AND_DATA)
        assertEquals(setOf(users, plain), options.tables)
        assertEquals(emptySet<TableRef>(), options.dataExcluded)
    }

    @Test
    fun `visible is case-insensitive and matches the schema qualified name`() {
        val c = choice()
        assertEquals(listOf(0), c.visible("USERS"))
        assertEquals(listOf(0, 1, 2), c.visible(" public. "))
        assertEquals(listOf(3), c.visible("plain"))
    }

    @Test
    fun `visible treats regex characters as plain text`() {
        val c = choice()
        assertEquals(emptyList<Int>(), c.visible(".*"))
        assertEquals(emptyList<Int>(), c.visible("["))
    }

    @Test
    fun `visible shows everything for a blank filter`() {
        assertEquals(listOf(0, 1, 2, 3), choice().visible("  "))
    }

    @Test
    fun `setDumpAll, setDataAll and defaultExclusions touch only the given indexes`() {
        val c = choice(remembered = emptySet())
        c.setDumpAll(listOf(0, 1), false)
        assertEquals(listOf(false, false, true, true), all.indices.map { c.dump(it) })
        c.setDataAll(listOf(3), false)
        assertEquals(listOf(true, true, true, false), all.indices.map { c.data(it) })
        c.defaultExclusions(listOf(0, 1))
        assertTrue(c.data(2))
        c.defaultExclusions(listOf(2))
        assertFalse(c.data(2))
        assertTrue(c.data(0))
    }

    @Test
    fun `defaultExclusions leaves the Data of a non-Laravel row unchanged`() {
        val c = choice(remembered = emptySet())
        c.setData(0, false)
        c.setData(1, true)
        c.defaultExclusions(listOf(0, 1))
        assertFalse(c.data(0))
        assertTrue(c.data(1))
    }

    @Test
    fun `custom default names drive the first-time Data and the button`() {
        val c = DumpTableChoice(all, emptySet(), null, setOf("orders"))
        assertEquals(listOf(true, false, true, true), all.indices.map { c.data(it) })
        c.setDataAll(all.indices.toList(), true)
        c.defaultExclusions(all.indices.toList())
        assertEquals(listOf(true, false, true, true), all.indices.map { c.data(it) })
    }

    @Test
    fun `empty default names uncheck no Data`() {
        val c = DumpTableChoice(all, emptySet(), null, emptySet())
        assertTrue(all.indices.all { c.data(it) })
        c.defaultExclusions(all.indices.toList())
        assertTrue(all.indices.all { c.data(it) })
    }

    @Test
    fun `rememberedAfter is null for STRUCTURE`() {
        assertNull(choice().rememberedAfter(emptySet(), DumpContent.STRUCTURE))
    }

    @Test
    fun `rememberedAfter keeps the previous choice of a row that is not dumped`() {
        val c = choice()
        c.setDump(1, false)
        assertEquals(setOf(orders, sessions), c.rememberedAfter(setOf(orders), DumpContent.DATA))
    }

    @Test
    fun `rememberedAfter replaces the choice of a dumped row`() {
        val c = choice()
        c.setData(0, false)
        c.setData(2, true)
        assertEquals(setOf(users), c.rememberedAfter(setOf(sessions), DumpContent.STRUCTURE_AND_DATA))
    }

    @Test
    fun `rememberedAfter drops a previous table that is no longer listed`() {
        val c = choice()
        assertEquals(setOf(sessions), c.rememberedAfter(setOf(TableRef("public", "gone"), sessions), DumpContent.DATA))
    }

    @Test
    fun `rememberedAfter starts from the Laravel defaults when previous is null`() {
        val c = choice()
        c.setDump(2, false)
        assertEquals(setOf(sessions), c.rememberedAfter(null, DumpContent.DATA))
    }

    @Test
    fun `summary for no table dumped`() {
        val c = choice()
        c.setDumpAll(all.indices.toList(), false)
        assertEquals(MessageText("dialog.dump.summary.none", emptyList()), c.summary(DumpContent.DATA))
    }

    @Test
    fun `summary for the whole database`() {
        assertEquals(
            MessageText("dialog.dump.summary.whole", listOf("4", "3")),
            choice().summary(DumpContent.STRUCTURE_AND_DATA),
        )
    }

    @Test
    fun `summary for some tables`() {
        val c = choice()
        c.setDump(0, false)
        assertEquals(MessageText("dialog.dump.summary.some", listOf("3", "4", "2")), c.summary(DumpContent.STRUCTURE_AND_DATA))
    }

    @Test
    fun `with DATA a dumped table without Data is not counted as in the file`() {
        val c = choice()
        c.setDump(0, false)
        assertEquals(2, c.inFileCount(DumpContent.DATA))
        assertEquals(3, c.inFileCount(DumpContent.STRUCTURE_AND_DATA))
        assertEquals(3, c.inFileCount(DumpContent.STRUCTURE))
        assertEquals(MessageText("dialog.dump.summary.some", listOf("2", "4", "2")), c.summary(DumpContent.DATA))
        assertEquals(MessageText("dialog.dump.summary.whole", listOf("3", "3")), choice().summary(DumpContent.DATA))
    }

    @Test
    fun `summary counts no data for STRUCTURE`() {
        assertEquals(MessageText("dialog.dump.summary.whole", listOf("4", "0")), choice().summary(DumpContent.STRUCTURE))
    }

    @Test
    fun `recap of the whole database includes the other objects unless the content is data only`() {
        val c = choice()
        assertEquals(
            DumpRecap(
                MessageText("dialog.dump.recap.tables.whole", listOf("4")),
                "3",
                MessageText("dialog.dump.recap.objects.included", emptyList()),
            ),
            c.recap(DumpContent.STRUCTURE_AND_DATA),
        )
        assertEquals(MessageText("dialog.dump.recap.objects.included", emptyList()), c.recap(DumpContent.STRUCTURE).objects)
        assertEquals("0", c.recap(DumpContent.STRUCTURE).withData)
        assertEquals(MessageText("dialog.dump.recap.objects.left", emptyList()), c.recap(DumpContent.DATA).objects)
        assertEquals(MessageText("dialog.dump.recap.tables.whole", listOf("3")), c.recap(DumpContent.DATA).tables)
    }

    @Test
    fun `recap of some tables leaves the other objects out`() {
        val c = choice()
        c.setDump(0, false)
        assertEquals(
            DumpRecap(
                MessageText("dialog.dump.recap.tables.some", listOf("3", "4")),
                "2",
                MessageText("dialog.dump.recap.objects.left", emptyList()),
            ),
            c.recap(DumpContent.STRUCTURE_AND_DATA),
        )
    }

    @Test
    fun `an empty list is not whole`() {
        val c = DumpTableChoice(emptyList(), emptySet(), null)
        assertFalse(c.isWhole())
        assertFalse(c.anyDumped())
        assertEquals(0, c.dumpedCount())
    }
}
