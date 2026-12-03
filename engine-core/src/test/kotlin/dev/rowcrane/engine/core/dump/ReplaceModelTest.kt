package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ReplaceModelTest {
    private val table = TableRef("public", "orders")

    @Test
    fun `an orphan foreign key allows every choice by default`() {
        val key = OrphanForeignKey("fk", table, TableRef("public", "customers"), 3)
        assertEquals(OrphanChoice.entries.toSet(), key.allowedChoices)
    }

    @Test
    fun `an orphan foreign key keeps the choices it is given`() {
        val key = OrphanForeignKey("fk", table, TableRef("public", "customers"), 3, setOf(OrphanChoice.ABORT))
        assertEquals(setOf(OrphanChoice.ABORT), key.allowedChoices)
    }

    @Test
    fun `backup mismatch message names the table and both counts`() {
        assertEquals(
            "Restore stopped, backup of public.orders has 5 rows but the table has 7",
            RestoreBackupMismatchException(table, 5, 7).message,
        )
    }
}
