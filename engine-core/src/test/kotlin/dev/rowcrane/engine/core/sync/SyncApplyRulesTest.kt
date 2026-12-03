package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Environment
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncApplyRulesTest {

    private val all = setOf(Operation.INSERT, Operation.UPDATE, Operation.DELETE)
    private val noDelete = setOf(Operation.INSERT, Operation.UPDATE)

    private fun request(excluded: Map<String, Set<List<Any?>>> = emptyMap()) = SyncRequest(
        "s", "sdb", "public", "t", "tdb", "public", all, listOf(table("a")), excluded,
    )

    private fun preview(vararg changes: Change) = Preview(
        listOf(TablePreview("a", changes.toList(), TableCounts(changes.size, 0, 0), 0, 0, 0)), "fp",
    )

    @Test
    fun `a confirmation is needed for production and unknown only`() {
        assertEquals(Confirmation.NONE, SyncApplyRules.confirmation(Environment.LOCAL, noDelete))
        assertEquals(Confirmation.NONE, SyncApplyRules.confirmation(Environment.DEV, noDelete))
        assertEquals(Confirmation.NONE, SyncApplyRules.confirmation(Environment.STAGING, noDelete))
        assertEquals(Confirmation.CONFIRM, SyncApplyRules.confirmation(Environment.PRODUCTION, noDelete))
        assertEquals(Confirmation.CONFIRM, SyncApplyRules.confirmation(Environment.UNKNOWN, noDelete))
    }

    @Test
    fun `the typed name is needed when safeguards apply and delete is on`() {
        assertEquals(Confirmation.TYPED_NAME, SyncApplyRules.confirmation(Environment.PRODUCTION, all))
        assertEquals(Confirmation.TYPED_NAME, SyncApplyRules.confirmation(Environment.UNKNOWN, all))
        assertEquals(Confirmation.CONFIRM, SyncApplyRules.confirmation(Environment.STAGING, all))
        assertEquals(Confirmation.CONFIRM, SyncApplyRules.confirmation(Environment.LOCAL, all))
    }

    @Test
    fun `the expected name is the database, or the schema when there is no database`() {
        assertEquals("shop", SyncApplyRules.expectedName(Engine.POSTGRESQL, "shop", "public"))
        assertEquals("shop", SyncApplyRules.expectedName(Engine.MYSQL, null, "shop"))
        assertNull(SyncApplyRules.expectedName(Engine.POSTGRESQL, null, "public"))
    }

    @Test
    fun `the typed text must equal the name exactly`() {
        assertTrue(SyncApplyRules.typedMatches("shop", "shop"))
        assertFalse(SyncApplyRules.typedMatches("Shop", "shop"))
        assertFalse(SyncApplyRules.typedMatches(" shop", "shop"))
        assertFalse(SyncApplyRules.typedMatches("shop ", "shop"))
        assertFalse(SyncApplyRules.typedMatches("", "shop"))
        assertFalse(SyncApplyRules.typedMatches(null, "shop"))
    }

    @Test
    fun `the apply request is the compared one with the excluded rows added`() {
        val compared = request(mapOf("a" to setOf(listOf<Any?>(1))))
        val applied = SyncApplyRules.withExcluded(compared, mapOf("a" to setOf(listOf<Any?>(2)), "b" to setOf(listOf<Any?>(3)), "c" to emptySet()))
        assertEquals(mapOf("a" to setOf(listOf<Any?>(1), listOf<Any?>(2)), "b" to setOf(listOf<Any?>(3))), applied.excluded)
        assertEquals(compared.copy(excluded = applied.excluded), applied)
    }

    @Test
    fun `the approved fingerprint follows the excluded rows and equals the preview one when none are excluded`() {
        val changes = arrayOf<Change>(Insert(listOf(1), listOf(1, "x")), Insert(listOf(2), listOf(2, "y")))
        val preview = preview(*changes).let { it.copy(fingerprint = Fingerprint.compute(request(), mapOf("a" to it.tables[0].changes))) }
        assertEquals(preview.fingerprint, SyncApplyRules.approvedFingerprint(request(), preview))
        val excluding = request(mapOf("a" to setOf(listOf<Any?>(2))))
        assertNotEquals(preview.fingerprint, SyncApplyRules.approvedFingerprint(excluding, preview))
        val only = preview(changes[0])
        assertEquals(
            Fingerprint.compute(excluding, mapOf("a" to only.tables[0].changes)),
            SyncApplyRules.approvedFingerprint(excluding, preview),
        )
    }

    @Test
    fun `the changes to write are the listed ones minus the excluded keys`() {
        val preview = preview(Insert(listOf(1), listOf(1)), Insert(listOf(2), listOf(2)))
        assertEquals(2, SyncApplyRules.changesToWrite(request(), preview))
        assertEquals(1, SyncApplyRules.changesToWrite(request(mapOf("a" to setOf(listOf<Any?>(2)))), preview))
        assertEquals(0, SyncApplyRules.changesToWrite(request(mapOf("a" to setOf(listOf<Any?>(1), listOf<Any?>(2)))), preview))
    }

    @Test
    fun `applied names counts per table, duration and the undo file`() {
        val text = SyncApplyRules.outcome(
            ApplyResult.Applied(
                linkedMapOf("a" to TableCounts(1, 2, 3), "b" to TableCounts(0, 0, 4)), Path.of("/u/x.sql.gz"), 1234,
            ),
        )
        assertEquals("notification.sync.applied", text.key)
        assertEquals(listOf("a +1 ~2 -3; b +0 ~0 -4", "1.2 s", "/u/x.sql.gz"), text.args)
        assertEquals(OutcomeSeverity.INFO, text.severity)
    }

    @Test
    fun `the duration is in milliseconds below one second and in seconds with one decimal and the unit from there`() {
        fun duration(millis: Long) = SyncApplyRules.outcome(ApplyResult.Applied(linkedMapOf(), Path.of("/u/x.sql.gz"), millis)).args[1]
        assertEquals("0 ms", duration(0))
        assertEquals("850 ms", duration(850))
        assertEquals("999 ms", duration(999))
        assertEquals("1.0 s", duration(1000))
        assertEquals("1.2 s", duration(1234))
        assertEquals("12.5 s", duration(12_500))
    }

    @Test
    fun `changed and lock timeout are warnings without arguments`() {
        val changed = SyncApplyRules.outcome(ApplyResult.Changed(Preview(emptyList(), "x")))
        assertEquals("notification.sync.changed", changed.key)
        assertTrue(changed.args.isEmpty())
        assertEquals(OutcomeSeverity.WARNING, changed.severity)
        val busy = SyncApplyRules.outcome(ApplyResult.LockTimeout)
        assertEquals("notification.sync.lock.timeout", busy.key)
        assertTrue(busy.args.isEmpty())
        assertEquals(OutcomeSeverity.WARNING, busy.severity)
    }

    @Test
    fun `an uncertain commit is an error that names the undo file`() {
        val text = SyncApplyRules.outcome(ApplyResult.CommitUncertain(Path.of("/u/x.sql.gz")))
        assertEquals("error.sync.commit.uncertain", text.key)
        assertEquals(listOf("/u/x.sql.gz"), text.args)
        assertEquals(OutcomeSeverity.ERROR, text.severity)
    }
}
