package dev.rowcrane.engine.core.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DumpWizardTest {
    @Test
    fun `next follows the order and ends after FILE`() {
        assertEquals(DumpStep.TABLES, DumpWizard.next(DumpStep.SOURCE))
        assertEquals(DumpStep.FILE, DumpWizard.next(DumpStep.TABLES))
        assertNull(DumpWizard.next(DumpStep.FILE))
    }

    @Test
    fun `previous follows the order and ends before SOURCE`() {
        assertNull(DumpWizard.previous(DumpStep.SOURCE))
        assertEquals(DumpStep.SOURCE, DumpWizard.previous(DumpStep.TABLES))
        assertEquals(DumpStep.TABLES, DumpWizard.previous(DumpStep.FILE))
    }

    @Test
    fun `only FILE is last`() {
        assertFalse(DumpWizard.isLast(DumpStep.SOURCE))
        assertFalse(DumpWizard.isLast(DumpStep.TABLES))
        assertTrue(DumpWizard.isLast(DumpStep.FILE))
    }

    @Test
    fun `SOURCE advances only with a database chosen`() {
        assertTrue(DumpWizard.canAdvance(DumpStep.SOURCE, true, false, false, false))
        assertFalse(DumpWizard.canAdvance(DumpStep.SOURCE, false, true, true, true))
    }

    @Test
    fun `TABLES advances only with tables read and one dumped`() {
        assertTrue(DumpWizard.canAdvance(DumpStep.TABLES, false, true, true, false))
        assertFalse(DumpWizard.canAdvance(DumpStep.TABLES, true, false, true, true))
        assertFalse(DumpWizard.canAdvance(DumpStep.TABLES, true, true, false, true))
    }

    @Test
    fun `FILE advances only with the file ready, tables read and one dumped`() {
        assertTrue(DumpWizard.canAdvance(DumpStep.FILE, false, true, true, true))
        assertFalse(DumpWizard.canAdvance(DumpStep.FILE, true, true, true, false))
        assertFalse(DumpWizard.canAdvance(DumpStep.FILE, true, false, true, true))
        assertFalse(DumpWizard.canAdvance(DumpStep.FILE, true, true, false, true))
    }

    @Test
    fun `tables are read when none were read or another database was`() {
        assertTrue(DumpWizard.mustReadTables("app", null))
        assertFalse(DumpWizard.mustReadTables("app", "app"))
        assertTrue(DumpWizard.mustReadTables("app", "other"))
    }

    @Test
    fun `the selection applies only to the initial database`() {
        assertTrue(DumpWizard.selectionApplies("app", "app"))
        assertFalse(DumpWizard.selectionApplies("other", "app"))
    }

    @Test
    fun `databases keeps the list when it holds the current one`() {
        assertEquals(listOf("a", "b"), DumpWizard.databases(listOf("a", "b"), "b"))
    }

    @Test
    fun `databases puts a missing current one first`() {
        assertEquals(listOf("c", "a", "b"), DumpWizard.databases(listOf("a", "b"), "c"))
    }
}
