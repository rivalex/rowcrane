package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.TableDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SyncProfilesTest {

    private fun column(name: String) = ColumnDef(name, "int", true, null, null, null, null, null)

    private fun table(name: String, columns: List<String> = listOf("id", "code", "updated_at"), keyed: Boolean = true, unique: List<String>? = null) =
        TableDef(
            "public", name, null, null, false, columns.map { column(it) },
            if (keyed) KeyConstraint("pk", listOf("id"), false, false) else null,
            listOfNotNull(unique?.let { KeyConstraint("uq", it, false, false) }), emptyList(), emptyList(), emptyList(), emptyList(),
        )

    private fun profile(name: String = "Daily", engine: Engine = Engine.POSTGRESQL, sourceId: String = "ds1") = SyncProfile(
        name, engine, ProfileEndpoint(sourceId, "app", "public"), ProfileEndpoint("ds2", "app", "public"),
        setOf(Operation.UPDATE, Operation.INSERT),
        mapOf("users" to TableChoice(listOf("id"), setOf("updated_at", "code"), setOf("code"))),
    )

    @Test
    fun `names are trimmed, not blank, at most 100 characters`() {
        assertEquals(NameProblem.BLANK, SyncProfiles.nameProblem("   "))
        assertEquals(NameProblem.TOO_LONG, SyncProfiles.nameProblem("a".repeat(101)))
        assertNull(SyncProfiles.nameProblem("a".repeat(100)))
        assertNull(SyncProfiles.nameProblem("  " + "a".repeat(100) + "  "))
    }

    @Test
    fun `an existing name is found ignoring case`() {
        assertEquals("Daily", SyncProfiles.replaces(" daily ", listOf("Weekly", "Daily")))
        assertNull(SyncProfiles.replaces("Monthly", listOf("Weekly", "Daily")))
    }

    @Test
    fun `only the profiles of the engine and source are offered, by name`() {
        val all = listOf(profile("b"), profile("A"), profile("c", sourceId = "other"), profile("d", engine = Engine.MYSQL))
        assertEquals(listOf("A", "b"), SyncProfiles.forSource(all, Engine.POSTGRESQL, "ds1").map { it.name })
    }

    @Test
    fun `pick keeps an offered value and records a missing one`() {
        val missing = mutableListOf<Missing>()
        assertEquals("app", SyncProfiles.pick("app", listOf("app", "x"), MissingKind.SOURCE_DATABASE, missing))
        assertNull(SyncProfiles.pick("gone", listOf("app"), MissingKind.SOURCE_SCHEMA, missing))
        assertNull(SyncProfiles.pick(null, listOf("app"), MissingKind.TARGET_DATABASE, missing))
        assertEquals(listOf(Missing(MissingKind.SOURCE_SCHEMA, "gone")), missing)
    }

    @Test
    fun `table choices keep what still fits and default the rest`() {
        val saved = mapOf(
            "users" to TableChoice(listOf("id"), setOf("updated_at"), emptySet()),
            "orders" to TableChoice(listOf("code"), emptySet(), emptySet()),
            "items" to TableChoice(listOf("id"), setOf("code", "gone"), emptySet()),
            "dropped" to TableChoice(listOf("id"), emptySet(), emptySet()),
            "logs" to TableChoice(listOf("id"), emptySet(), emptySet()),
        )
        val defs = listOf(table("users"), table("orders"), table("items"), table("logs", keyed = false))
        val missing = mutableListOf<Missing>()
        val choices = SyncProfiles.tableChoices(saved, defs, missing)
        assertEquals(TableChoice(listOf("id"), setOf("updated_at"), emptySet()), choices["users"])
        assertEquals(SyncChoices.defaultChoice(table("orders")), choices["orders"])
        assertEquals(SyncChoices.defaultChoice(table("items")), choices["items"])
        assertEquals(setOf("users", "orders", "items"), choices.keys)
        assertEquals(
            listOf(
                Missing(MissingKind.KEY, "orders"), Missing(MissingKind.KEY, "items"),
                Missing(MissingKind.TABLE, "dropped"), Missing(MissingKind.KEY, "logs"),
            ),
            missing,
        )
    }

    @Test
    fun `a unique key still offered is kept`() {
        val saved = mapOf("users" to TableChoice(listOf("code"), emptySet(), emptySet()))
        val missing = mutableListOf<Missing>()
        val choices = SyncProfiles.tableChoices(saved, listOf(table("users", unique = listOf("code"))), missing)
        assertEquals(saved, choices)
        assertEquals(emptyList<Missing>(), missing)
    }

    @Test
    fun `a profile round-trips through its stored form`() {
        val p = profile()
        val raw = SyncProfiles.encode(p)
        assertEquals(listOf("INSERT", "UPDATE"), raw.operations)
        assertEquals(p, SyncProfiles.decode(raw))
        val mysql = p.copy(engine = Engine.MYSQL, source = ProfileEndpoint("ds1", null, "app"), operations = emptySet(), tables = emptyMap())
        assertEquals(mysql, SyncProfiles.decode(SyncProfiles.encode(mysql)))
    }

    @Test
    fun `invalid stored forms do not decode`() {
        val raw = SyncProfiles.encode(profile())
        assertNull(SyncProfiles.decode(raw.copy(name = " ")))
        assertNull(SyncProfiles.decode(raw.copy(name = "x".repeat(101))))
        assertNull(SyncProfiles.decode(raw.copy(engine = "ORACLE")))
        assertNull(SyncProfiles.decode(raw.copy(sourceId = "")))
        assertNull(SyncProfiles.decode(raw.copy(sourceSchema = " ")))
        assertNull(SyncProfiles.decode(raw.copy(targetId = " ")))
        assertNull(SyncProfiles.decode(raw.copy(targetSchema = "")))
        assertNull(SyncProfiles.decode(raw.copy(operations = listOf("TRUNCATE"))))
        assertNull(SyncProfiles.decode(raw.copy(tables = listOf(RawChoice("users", emptyList(), emptyList(), emptyList())))))
        assertNull(SyncProfiles.decode(raw.copy(tables = listOf(RawChoice("users", listOf("id"), emptyList(), listOf("code"))))))
        assertNull(SyncProfiles.decode(raw.copy(tables = listOf(RawChoice(" ", listOf("id"), emptyList(), emptyList())))))
        val twice = RawChoice("users", listOf("id"), emptyList(), emptyList())
        assertNull(SyncProfiles.decode(raw.copy(tables = listOf(twice, twice))))
    }

    @Test
    fun `a decoded name is trimmed`() {
        assertEquals("Daily", SyncProfiles.decode(SyncProfiles.encode(profile()).copy(name = "  Daily "))?.name)
    }
}
