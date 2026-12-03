package dev.rowcrane.engine.core.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ProgressTextTest {
    @Test
    fun `a dump before its first table shows the phase`() {
        assertEquals(MessageText("task.dump.line.phase", listOf("structure")), ProgressText.dump("structure", null, 0, 0, 0))
    }

    @Test
    fun `a dump shows the table, its position and the rows`() {
        assertEquals(
            MessageText("task.dump.line", listOf("data", "orders", "3", "12", "4500")),
            ProgressText.dump("data", "orders", 3, 12, 4500),
        )
    }

    @Test
    fun `a restore shows the phase and the percentage with no decimals`() {
        assertEquals(MessageText("task.restore.line.phase", listOf("checks", "0")), ProgressText.restore("checks", null, null, 0, 0, 0.0))
        assertEquals(MessageText("task.restore.line.phase", listOf("data", "43")), ProgressText.restore("data", null, null, 0, 0, 0.4349))
        assertEquals(MessageText("task.restore.line.phase", listOf("data", "44")), ProgressText.restore("data", null, null, 0, 0, 0.4351))
        assertEquals(MessageText("task.restore.line.phase", listOf("data", "100")), ProgressText.restore("data", null, null, 0, 0, 1.0))
    }

    @Test
    fun `a restore shows the statement kind when there is no table`() {
        assertEquals(
            MessageText("task.restore.line.statement", listOf("structure", "CREATE TABLE", "12")),
            ProgressText.restore("structure", "CREATE TABLE", null, 0, 0, 0.12),
        )
    }

    @Test
    fun `a restore shows the table and its position`() {
        assertEquals(
            MessageText("task.restore.line.table", listOf("data", "orders", "2", "35", "50")),
            ProgressText.restore("data", "CREATE TABLE", "orders", 2, 35, 0.5),
        )
    }

    @Test
    fun `a fraction outside zero to one is kept in range`() {
        assertEquals("100", ProgressText.restore("data", null, null, 0, 0, 1.7).args.last())
        assertEquals("0", ProgressText.restore("data", null, null, 0, 0, -0.2).args.last())
    }
}
