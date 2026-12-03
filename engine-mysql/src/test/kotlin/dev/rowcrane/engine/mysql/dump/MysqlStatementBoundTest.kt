package dev.rowcrane.engine.mysql.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MysqlStatementBoundTest {

    /** Sizes of the statements, in rows, the bound makes of rows with the given text sizes. */
    private fun statements(rowSizes: List<Int>): List<Int> {
        val bound = MysqlStatementBound()
        val rows = mutableListOf<Int>()
        for (size in rowSizes) {
            if (bound.beginRow(size)) rows += 0
            rows[rows.lastIndex]++
        }
        return rows
    }

    @Test
    fun `1001 small rows end at 1000 rows`() {
        assertEquals(listOf(1000, 1), statements(List(1001) { 20 }))
    }

    @Test
    fun `rows of 300 KB end at 1 MiB of text`() {
        assertEquals(listOf(3, 3, 3, 1), statements(List(10) { 300 * 1000 }))
    }

    @Test
    fun `one row of 2 MiB is a statement of its own`() {
        assertEquals(listOf(2, 1, 2), statements(listOf(10, 10, 2 * 1024 * 1024, 10, 10)))
    }

    @Test
    fun `the first row always starts a statement and reset starts over`() {
        val bound = MysqlStatementBound()
        assertEquals(true, bound.beginRow(10))
        assertEquals(false, bound.beginRow(10))
        bound.reset()
        assertEquals(true, bound.beginRow(10))
    }
}
