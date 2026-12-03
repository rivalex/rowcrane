package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.SyncStopException.Reason
import dev.rowcrane.engine.core.Engine
import java.lang.reflect.Proxy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SyncChoicesTest {

    private fun column(name: String, notNull: Boolean = true) =
        ColumnDef(name, "text", notNull, null, null, null, null, null)

    private fun key(name: String, vararg columns: String) = KeyConstraint(name, columns.toList(), false, false)

    private fun def(
        name: String = "t",
        columns: List<ColumnDef>,
        primaryKey: KeyConstraint? = null,
        uniques: List<KeyConstraint> = emptyList(),
    ) = TableDef("public", name, null, null, false, columns, primaryKey, uniques, emptyList(), emptyList(), emptyList(), emptyList())

    @Test
    fun `match keys are the primary key then the unique keys that are all not null`() {
        val def = def(
            columns = listOf(column("id"), column("code"), column("slug", notNull = false), column("a"), column("b")),
            primaryKey = key("pk", "id"),
            uniques = listOf(key("u_code", "code"), key("u_slug", "slug"), key("u_ab", "a", "b"), key("u_id", "id"), key("u_mixed", "code", "slug")),
        )
        assertEquals(listOf(listOf("id"), listOf("code"), listOf("a", "b")), SyncChoices.matchKeys(def))
    }

    @Test
    fun `a table with no primary key offers its not null unique keys`() {
        val def = def(columns = listOf(column("code")), uniques = listOf(key("u", "code")))
        assertEquals(listOf(listOf("code")), SyncChoices.matchKeys(def))
    }

    @Test
    fun `a table with no usable key offers none and has no default choice`() {
        val def = def(columns = listOf(column("code", notNull = false)), uniques = listOf(key("u", "code")))
        assertTrue(SyncChoices.matchKeys(def).isEmpty())
        assertThrows<IllegalArgumentException> { SyncChoices.defaultChoice(def) }
    }

    @Test
    fun `default exclusions are the timestamp columns the table has`() {
        val both = def(columns = listOf(column("id"), column("updated_at"), column("created_at")))
        assertEquals(listOf("created_at", "updated_at"), SyncChoices.defaultExcluded(both))
        val one = def(columns = listOf(column("id"), column("updated_at")))
        assertEquals(listOf("updated_at"), SyncChoices.defaultExcluded(one))
        assertTrue(SyncChoices.defaultExcluded(def(columns = listOf(column("id")))).isEmpty())
    }

    @Test
    fun `default choice uses the primary key and copies the excluded columns`() {
        val def = def(
            columns = listOf(column("id"), column("created_at")),
            primaryKey = key("pk", "id"),
        )
        assertEquals(TableChoice(listOf("id"), setOf("created_at"), emptySet()), SyncChoices.defaultChoice(def))
    }

    @Test
    fun `a choice rejects a kept column that is not excluded and an empty key`() {
        assertThrows<IllegalArgumentException> { TableChoice(listOf("id"), setOf("a"), setOf("b")) }
        assertThrows<IllegalArgumentException> { TableChoice(emptyList(), emptySet(), emptySet()) }
    }

    @Test
    fun `sync tables pass the choice of each table to the dialect`() {
        val calls = mutableListOf<List<Any?>>()
        val dialect = Proxy.newProxyInstance(
            SyncDialect::class.java.classLoader,
            arrayOf(SyncDialect::class.java),
        ) { _, method, args ->
            check(method.name == "syncTable")
            val def = args[0] as TableDef
            calls += listOf(def.name, args[1], args[2], args[3])
            table(def.name)
        } as SyncDialect
        val a = def("a", listOf(column("id")))
        val b = def("b", listOf(column("id")))
        val choices = mapOf(
            "a" to TableChoice(listOf("id"), setOf("x", "y"), setOf("y")),
            "b" to TableChoice(listOf("id"), emptySet(), emptySet()),
        )
        val tables = SyncChoices.syncTables(dialect, listOf(a, b), choices)
        assertEquals(listOf("a", "b"), tables.map { it.name })
        assertEquals(
            listOf(
                listOf("a", listOf("id"), setOf("x", "y"), setOf("y")),
                listOf("b", listOf("id"), emptySet<String>(), emptySet<String>()),
            ),
            calls,
        )
    }

    @Test
    fun `sync tables need a choice for every table`() {
        val a = def("a", listOf(column("id")))
        val dialect = Proxy.newProxyInstance(
            SyncDialect::class.java.classLoader,
            arrayOf(SyncDialect::class.java),
        ) { _, _, _ -> error("not reached") } as SyncDialect
        assertThrows<IllegalArgumentException> { SyncChoices.syncTables(dialect, listOf(a), emptyMap()) }
    }

    @Test
    fun `column lists are split on commas and trimmed`() {
        assertEquals(setOf("a", "b"), SyncChoices.parseColumns(" a , b,, "))
        assertTrue(SyncChoices.parseColumns("  ").isEmpty())
    }

    @Test
    fun `check reports the first problem of a typed choice`() {
        val def = def(columns = listOf(column("id"), column("a"), column("b")))
        assertEquals(null, SyncChoices.check(def, listOf("id"), setOf("a", "b"), setOf("b")))
        assertEquals(
            ChoiceError(ChoiceProblem.UNKNOWN_COLUMN, "zzz"),
            SyncChoices.check(def, listOf("id"), setOf("zzz"), emptySet()),
        )
        assertEquals(
            ChoiceError(ChoiceProblem.KEPT_NOT_EXCLUDED, "b"),
            SyncChoices.check(def, listOf("id"), setOf("a"), setOf("b")),
        )
        assertEquals(
            ChoiceError(ChoiceProblem.KEPT_IS_KEY, "id"),
            SyncChoices.check(def, listOf("id"), setOf("id"), setOf("id")),
        )
    }

    @Test
    fun `every stop reason has its own message key`() {
        val keys = Reason.entries.map { SyncStopMessages.key(it) }
        assertEquals(Reason.entries.size, keys.toSet().size)
        assertTrue(keys.all { it.startsWith("error.sync.") })
    }

    @Test
    fun `same target on PostgreSQL compares data source, database and schema`() {
        fun same(targetId: String, targetDb: String?, targetSchema: String) =
            SyncChoices.sameTarget(Engine.POSTGRESQL, "ds", "app", "public", targetId, targetDb, targetSchema)
        assertTrue(same("ds", "app", "public"))
        assertTrue(same("ds", null, "public"))
        assertTrue(!same("ds", "other", "public"))
        assertTrue(!same("ds", "app", "audit"))
        assertTrue(!same("other", "app", "public"))
        assertTrue(SyncChoices.sameTarget(Engine.POSTGRESQL, "ds", null, "public", "ds", null, "public"))
        assertTrue(!SyncChoices.sameTarget(Engine.POSTGRESQL, "ds", null, "public", "ds", "x", "public"))
    }

    @Test
    fun `same target on MySQL ignores the database`() {
        assertTrue(SyncChoices.sameTarget(Engine.MYSQL, "ds", null, "shop", "ds", "anything", "shop"))
        assertTrue(!SyncChoices.sameTarget(Engine.MYSQL, "ds", null, "shop", "ds", null, "shop2"))
        assertTrue(!SyncChoices.sameTarget(Engine.MYSQL, "ds", null, "shop", "other", null, "shop"))
    }

    @Test
    fun `a SQL failure shows the data source and the SQLState, never the driver message`() {
        val text = SyncFailures.failure(java.sql.SQLException("value 'secret-row-value'", "40001"), "prod", "prod")
        assertEquals("error.sync.sql", text.key)
        assertTrue("40001" in text.args)
        assertTrue(text.args.none { "secret-row-value" in it })
        assertEquals("-", SyncFailures.failure(java.sql.SQLException("x"), "prod", "prod").args[1])
    }

    @Test
    fun `a unique key violation has its own text naming the target, never the driver message`() {
        val postgres = SyncFailures.failure(java.sql.SQLException("Key (group_key)=(secret-row-value)", "23505"), "src", "prod")
        assertEquals(FailureText("error.sync.unique.duplicate", listOf("prod")), postgres)
        val mysql = SyncFailures.failure(java.sql.SQLException("Duplicate entry 'secret-row-value'", "23000", 1062), "src", "prod")
        assertEquals(FailureText("error.sync.unique.duplicate", listOf("prod")), mysql)
        assertEquals("error.sync.sql", SyncFailures.failure(java.sql.SQLException("x", "23000", 1048), "src", "prod").key)
    }

    @Test
    fun `any other failure shows only its class name`() {
        val text = SyncFailures.failure(RuntimeException("secret"), "prod", "prod")
        assertEquals(FailureText("error.sync.failed", listOf("prod", "RuntimeException")), text)
    }

    @Test
    fun `a stop shows its detail, the read-only stop shows the target name`() {
        assertEquals(
            FailureText("error.sync.structure", listOf("t.c")),
            SyncFailures.failure(SyncStopException(Reason.STRUCTURE, "t.c"), "s", "tgt"),
        )
        assertEquals(
            FailureText("error.sync.read.only.target", listOf("tgt")),
            SyncFailures.failure(SyncStopException(Reason.READ_ONLY_TARGET, "id-1"), "s", "tgt"),
        )
        assertEquals(listOf(""), SyncFailures.failure(SyncStopException(Reason.ORDER, null), "s", "t").args)
    }

    @Test
    fun `key text shows null, bytes as hex and other values as text`() {
        assertEquals("NULL, 0x0aff, 7, a", KeyText.of(listOf(null, byteArrayOf(0x0a, 0xff.toByte()), 7, "a")))
    }
}
