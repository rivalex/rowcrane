package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.SyncDialogRules.Blocked
import dev.rowcrane.engine.core.sync.SyncDialogRules.Endpoint
import dev.rowcrane.engine.core.sync.SyncDialogRules.Problem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncWizardTest {

    private fun table(name: String, keyed: Boolean = true) = TableDef(
        "public", name, null, null, false,
        listOf(ColumnDef("id", "int", true, null, null, null, null, null)),
        if (keyed) KeyConstraint("pk", listOf("id"), false, false) else null,
        emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
    )

    @Test
    fun `steps run source, target, tables, options`() {
        assertEquals(SyncStep.TARGET, SyncWizard.next(SyncStep.SOURCE))
        assertEquals(SyncStep.TABLES, SyncWizard.next(SyncStep.TARGET))
        assertEquals(SyncStep.OPTIONS, SyncWizard.next(SyncStep.TABLES))
        assertNull(SyncWizard.next(SyncStep.OPTIONS))
        assertNull(SyncWizard.previous(SyncStep.SOURCE))
        assertEquals(SyncStep.TABLES, SyncWizard.previous(SyncStep.OPTIONS))
        assertTrue(SyncWizard.isLast(SyncStep.OPTIONS))
        assertFalse(SyncWizard.isLast(SyncStep.TABLES))
    }

    @Test
    fun `every problem has its step`() {
        assertEquals(SyncStep.SOURCE, SyncWizard.stepOf(Problem.NO_SOURCE_SCHEMA))
        for (p in listOf(Problem.NO_TARGET, Problem.TARGET_READ_ONLY, Problem.NO_TARGET_SCHEMA, Problem.SAME_TARGET)) {
            assertEquals(SyncStep.TARGET, SyncWizard.stepOf(p))
        }
        assertEquals(SyncStep.TABLES, SyncWizard.stepOf(Problem.NO_TABLE))
        assertEquals(SyncStep.TABLES, SyncWizard.stepOf(Problem.NO_KEY))
        assertEquals(SyncStep.OPTIONS, SyncWizard.stepOf(Problem.NO_OPERATION))
    }

    @Test
    fun `a step shows only its own first reason`() {
        val blocked = listOf(Blocked(Problem.NO_TABLE), Blocked(Problem.NO_TARGET), Blocked(Problem.NO_OPERATION))
        assertNull(SyncWizard.blockedOn(SyncStep.SOURCE, blocked))
        assertEquals(Blocked(Problem.NO_TARGET), SyncWizard.blockedOn(SyncStep.TARGET, blocked))
        assertEquals(Blocked(Problem.NO_TABLE), SyncWizard.blockedOn(SyncStep.TABLES, blocked))
        assertEquals(Blocked(Problem.NO_OPERATION), SyncWizard.blockedOn(SyncStep.OPTIONS, blocked))
    }

    @Test
    fun `next needs the step and every earlier step clean`() {
        val onTables = listOf(Blocked(Problem.NO_TABLE))
        assertTrue(SyncWizard.canAdvance(SyncStep.SOURCE, onTables, false))
        assertTrue(SyncWizard.canAdvance(SyncStep.TARGET, onTables, false))
        assertFalse(SyncWizard.canAdvance(SyncStep.TABLES, onTables, false))
        assertFalse(SyncWizard.canAdvance(SyncStep.OPTIONS, onTables, false))
        assertFalse(SyncWizard.canAdvance(SyncStep.SOURCE, listOf(Blocked(Problem.NO_SOURCE_SCHEMA)), false))
        assertTrue(SyncWizard.canAdvance(SyncStep.OPTIONS, emptyList(), false))
    }

    @Test
    fun `a choice error blocks tables and options only`() {
        assertTrue(SyncWizard.canAdvance(SyncStep.TARGET, emptyList(), true))
        assertFalse(SyncWizard.canAdvance(SyncStep.TABLES, emptyList(), true))
        assertFalse(SyncWizard.canAdvance(SyncStep.OPTIONS, emptyList(), true))
    }

    @Test
    fun `the filter ignores case and a blank text keeps all`() {
        val names = listOf("users", "user_roles", "Orders")
        assertEquals(names, SyncWizard.filter(names, "  "))
        assertEquals(listOf("users", "user_roles"), SyncWizard.filter(names, "USER"))
        assertEquals(listOf("Orders"), SyncWizard.filter(names, " ord "))
        assertEquals(emptyList<String>(), SyncWizard.filter(names, "zzz"))
    }

    private val source = Endpoint("ds1", "app", "public")

    private fun all(
        source: Endpoint = this.source,
        target: Endpoint? = Endpoint("ds2", "app", "public"),
        readOnly: Boolean = false,
        checked: List<TableDef> = listOf(table("a")),
        operations: Int = 2,
    ) = SyncDialogRules.blockedAll(Engine.POSTGRESQL, source, target, "Prod", readOnly, checked, operations)

    @Test
    fun `blockedAll lists every reason in the order blocked checks them`() {
        val reasons = all(
            source = Endpoint("ds1", "app", null), target = Endpoint("ds2", "app", "public"), readOnly = true,
            checked = emptyList(), operations = 0,
        )
        assertEquals(
            listOf(Problem.NO_SOURCE_SCHEMA, Problem.NO_TABLE, Problem.TARGET_READ_ONLY, Problem.NO_OPERATION),
            reasons.map { it.problem },
        )
        assertEquals("Prod", reasons[2].detail)
    }

    @Test
    fun `blockedAll leaves out the same target when a schema is missing`() {
        assertEquals(listOf(Problem.NO_TARGET), all(target = null).map { it.problem })
        assertEquals(listOf(Problem.NO_TARGET_SCHEMA), all(target = Endpoint("ds1", "app", null)).map { it.problem })
        assertEquals(listOf(Problem.SAME_TARGET), all(target = Endpoint("ds1", "app", "public")).map { it.problem })
    }

    @Test
    fun `blockedAll names the keyless tables and blocked returns its first reason`() {
        val reasons = all(checked = listOf(table("a"), table("b", keyed = false), table("c", keyed = false)))
        assertEquals(listOf(Blocked(Problem.NO_KEY, "b, c")), reasons)
        assertEquals(
            Blocked(Problem.NO_TABLE),
            SyncDialogRules.blocked(Engine.POSTGRESQL, source, null, null, false, emptyList(), 0),
        )
        assertTrue(all().isEmpty())
    }
}
