package dev.rowcrane.engine.core.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RestoreWizardTest {
    private val choice = CheckedChoice(RestoreMode.REPLACE_TABLES, "ds1", "app")
    private val other = CheckedChoice(RestoreMode.REPLACE_TABLES, "ds1", "other")
    private val blocker = RestoreBlocker(BlockerKind.DATABASE_MISSING, listOf("app"))

    private fun advance(
        step: RestoreStep,
        fileNamed: Boolean = true,
        readOnly: Boolean = false,
        choiceComplete: Boolean = true,
        checked: CheckedChoice? = choice,
        blockers: List<RestoreBlocker>? = emptyList(),
    ): Boolean = RestoreWizard.canAdvance(step, fileNamed, readOnly, choiceComplete, checked, choice, blockers)

    @Test
    fun `next follows the order and ends after CHECK`() {
        assertEquals(RestoreStep.TARGET, RestoreWizard.next(RestoreStep.DUMP))
        assertEquals(RestoreStep.CHECK, RestoreWizard.next(RestoreStep.TARGET))
        assertNull(RestoreWizard.next(RestoreStep.CHECK))
    }

    @Test
    fun `previous follows the order and ends before DUMP`() {
        assertNull(RestoreWizard.previous(RestoreStep.DUMP))
        assertEquals(RestoreStep.DUMP, RestoreWizard.previous(RestoreStep.TARGET))
        assertEquals(RestoreStep.TARGET, RestoreWizard.previous(RestoreStep.CHECK))
    }

    @Test
    fun `only CHECK is last`() {
        assertFalse(RestoreWizard.isLast(RestoreStep.DUMP))
        assertFalse(RestoreWizard.isLast(RestoreStep.TARGET))
        assertTrue(RestoreWizard.isLast(RestoreStep.CHECK))
    }

    @Test
    fun `a new database needs a name that is not blank`() {
        assertTrue(RestoreWizard.choiceComplete(RestoreMode.NEW_DATABASE, "copy", null))
        assertFalse(RestoreWizard.choiceComplete(RestoreMode.NEW_DATABASE, "", "app"))
        assertFalse(RestoreWizard.choiceComplete(RestoreMode.NEW_DATABASE, "   ", "app"))
    }

    @Test
    fun `the other modes need a database that is not null or blank`() {
        for (mode in listOf(RestoreMode.EMPTY_DATABASE, RestoreMode.REPLACE_TABLES)) {
            assertTrue(RestoreWizard.choiceComplete(mode, "", "app"))
            assertFalse(RestoreWizard.choiceComplete(mode, "copy", null))
            assertFalse(RestoreWizard.choiceComplete(mode, "copy", ""))
            assertFalse(RestoreWizard.choiceComplete(mode, "copy", "  "))
        }
    }

    @Test
    fun `DUMP advances only when the file was read`() {
        assertTrue(advance(RestoreStep.DUMP, fileNamed = true))
        assertFalse(advance(RestoreStep.DUMP, fileNamed = false))
    }

    @Test
    fun `TARGET advances when the source is writable and the choice complete`() {
        assertTrue(advance(RestoreStep.TARGET))
        assertFalse(advance(RestoreStep.TARGET, readOnly = true))
        assertFalse(advance(RestoreStep.TARGET, choiceComplete = false))
        assertFalse(advance(RestoreStep.TARGET, readOnly = true, choiceComplete = false))
    }

    @Test
    fun `CHECK advances only for the checked choice without blockers`() {
        assertTrue(advance(RestoreStep.CHECK))
        assertFalse(advance(RestoreStep.CHECK, readOnly = true))
        assertFalse(advance(RestoreStep.CHECK, checked = null))
        assertFalse(advance(RestoreStep.CHECK, checked = other))
        assertFalse(advance(RestoreStep.CHECK, blockers = null))
        assertFalse(advance(RestoreStep.CHECK, blockers = listOf(blocker)))
    }

    @Test
    fun `the file is read when none was read`() {
        val stamp = FileStamp(10, 1000)
        assertTrue(RestoreWizard.mustRead("/a.gz", null, null, stamp))
    }

    @Test
    fun `the file is read when another path is given`() {
        val stamp = FileStamp(10, 1000)
        assertTrue(RestoreWizard.mustRead("/b.gz", "/a.gz", stamp, stamp))
    }

    @Test
    fun `the file is read when the stamp changed or cannot be read`() {
        val stamp = FileStamp(10, 1000)
        assertTrue(RestoreWizard.mustRead("/a.gz", "/a.gz", stamp, FileStamp(11, 1000)))
        assertTrue(RestoreWizard.mustRead("/a.gz", "/a.gz", stamp, FileStamp(10, 2000)))
        assertTrue(RestoreWizard.mustRead("/a.gz", "/a.gz", stamp, null))
        assertTrue(RestoreWizard.mustRead("/a.gz", "/a.gz", null, stamp))
    }

    @Test
    fun `the file is not read again when path and stamp are the same`() {
        val stamp = FileStamp(10, 1000)
        assertFalse(RestoreWizard.mustRead("/a.gz", "/a.gz", stamp, FileStamp(10, 1000)))
    }

    @Test
    fun `the check runs unless the shown check is the current choice`() {
        assertTrue(RestoreWizard.mustCheck(null, choice))
        assertTrue(RestoreWizard.mustCheck(other, choice))
        assertTrue(RestoreWizard.mustCheck(choice.copy(mode = RestoreMode.EMPTY_DATABASE), choice))
        assertFalse(RestoreWizard.mustCheck(choice, choice.copy()))
    }

    @Test
    fun `the start folder is the remembered one, else home`() {
        assertEquals("/dumps", RestoreWizard.startFolder("/dumps", "/home/me"))
        assertEquals("/home/me", RestoreWizard.startFolder(null, "/home/me"))
        assertEquals("/home/me", RestoreWizard.startFolder("", "/home/me"))
        assertEquals("/home/me", RestoreWizard.startFolder("  ", "/home/me"))
    }
}
