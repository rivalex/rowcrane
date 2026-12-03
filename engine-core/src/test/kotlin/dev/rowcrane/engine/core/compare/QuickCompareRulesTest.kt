package dev.rowcrane.engine.core.compare

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.model.CheckConstraint
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.ForeignKey
import dev.rowcrane.engine.core.model.IndexDef
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.ColumnKind
import dev.rowcrane.engine.core.sync.Delete
import dev.rowcrane.engine.core.sync.Insert
import dev.rowcrane.engine.core.sync.SyncColumn
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.core.sync.Update
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QuickCompareRulesTest {

    private fun column(name: String, type: String = "int") = ColumnDef(name, type, true, null, null, null, null, null)

    private fun key(vararg columns: String) = KeyConstraint("k_" + columns.joinToString("_"), columns.toList(), false, false)

    private fun table(
        name: String,
        columns: List<ColumnDef> = listOf(column("id"), column("name", "text")),
        primaryKey: KeyConstraint? = key("id"),
        uniques: List<KeyConstraint> = emptyList(),
    ) = TableDef(
        "public", name, null, null, false, columns, primaryKey, uniques, emptyList(), emptyList(), emptyList(), emptyList(),
    )

    private fun pairs(a: List<TableDef>, b: List<TableDef>, sameEngine: Boolean = true) =
        QuickCompareRules.pairs(a, b, sameEngine)

    @Test
    fun `tables with the same name are paired and the others are listed by side`() {
        val result = pairs(
            listOf(table("zeta"), table("alpha"), table("only_a2"), table("only_a1")),
            listOf(table("zeta"), table("alpha"), table("only_b2"), table("only_b1")),
        )
        assertEquals(
            listOf("alpha", "zeta", "only_a1", "only_a2", "only_b1", "only_b2"),
            result.map { (it.a ?: it.b)!!.name },
        )
        assertEquals(
            listOf(
                CompareMode.ROWS, CompareMode.ROWS, CompareMode.ONLY_A, CompareMode.ONLY_A, CompareMode.ONLY_B,
                CompareMode.ONLY_B,
            ),
            result.map { it.mode },
        )
        assertNull(result[2].b)
        assertNull(result[4].a)
        assertNull(result[2].reason)
        assertEquals(emptyList<String>(), result[2].columns)
    }

    @Test
    fun `a table with no exact partner is paired when one table of each side has that name in lowercase`() {
        val result = pairs(listOf(table("Users")), listOf(table("users")))
        assertEquals(1, result.size)
        assertEquals("Users", result[0].a!!.name)
        assertEquals("users", result[0].b!!.name)
        assertEquals(CompareMode.ROWS, result[0].mode)
    }

    @Test
    fun `an exact name wins over a case-insensitive one`() {
        val result = pairs(listOf(table("Users"), table("users")), listOf(table("users")))
        assertEquals(listOf("users", "Users"), result.map { (it.a ?: it.b)!!.name })
        assertEquals(listOf(CompareMode.ROWS, CompareMode.ONLY_A), result.map { it.mode })
        assertEquals("users", result[0].b!!.name)
    }

    @Test
    fun `two case-insensitive candidates on a side stay unpaired`() {
        val result = pairs(listOf(table("Users"), table("USERS")), listOf(table("users")))
        assertEquals(listOf(CompareMode.ONLY_A, CompareMode.ONLY_A, CompareMode.ONLY_B), result.map { it.mode })
        val both = pairs(listOf(table("Users")), listOf(table("users"), table("USERS")))
        assertEquals(listOf(CompareMode.ONLY_A, CompareMode.ONLY_B, CompareMode.ONLY_B), both.map { it.mode })
    }

    @Test
    fun `same engine and the same primary key compare the rows`() {
        val pair = pairs(listOf(table("t")), listOf(table("t")))[0]
        assertEquals(CompareMode.ROWS, pair.mode)
        assertNull(pair.reason)
        assertEquals(listOf("id", "name"), pair.columns)
        assertEquals(emptyList<String>(), pair.notCompared)
    }

    @Test
    fun `different engines compare the counts`() {
        val pair = pairs(listOf(table("t")), listOf(table("t")), sameEngine = false)[0]
        assertEquals(CompareMode.COUNTS, pair.mode)
        assertEquals(CountsReason.DIFFERENT_ENGINES, pair.reason)
        assertEquals(emptyList<String>(), pair.columns)
        assertEquals(emptyList<String>(), pair.notCompared)
    }

    @Test
    fun `a side without a primary key compares the counts`() {
        val noKey = table("t", primaryKey = null)
        assertEquals(CountsReason.NO_PRIMARY_KEY, pairs(listOf(noKey), listOf(table("t")))[0].reason)
        assertEquals(CountsReason.NO_PRIMARY_KEY, pairs(listOf(table("t")), listOf(noKey))[0].reason)
    }

    @Test
    fun `primary keys on other columns or in another order compare the counts`() {
        val columns = listOf(column("id"), column("code"), column("name", "text"))
        val a = table("t", columns, key("id", "code"))
        assertEquals(
            CountsReason.DIFFERENT_PRIMARY_KEY,
            pairs(listOf(a), listOf(table("t", columns, key("code", "id"))))[0].reason,
        )
        assertEquals(
            CountsReason.DIFFERENT_PRIMARY_KEY,
            pairs(listOf(a), listOf(table("t", columns, key("id"))))[0].reason,
        )
    }

    @Test
    fun `a key column with another type compares the counts`() {
        val b = table("t", listOf(column("id", "bigint"), column("name", "text")))
        val pair = pairs(listOf(table("t")), listOf(b))[0]
        assertEquals(CompareMode.COUNTS, pair.mode)
        assertEquals(CountsReason.DIFFERENT_PRIMARY_KEY, pair.reason)
    }

    @Test
    fun `columns on one side only or with another type are not compared`() {
        val a = table("t", listOf(column("id"), column("name", "text"), column("only_a"), column("price", "int")))
        val b = table("t", listOf(column("price", "numeric"), column("id"), column("only_b"), column("name", "text")))
        val pair = pairs(listOf(a), listOf(b))[0]
        assertEquals(CompareMode.ROWS, pair.mode)
        assertEquals(listOf("id", "name"), pair.columns)
        assertEquals(listOf("only_a", "only_b", "price"), pair.notCompared)
    }

    @Test
    fun `commonDef keeps the given columns in order and drops foreign keys, checks and indexes`() {
        val columns = listOf(column("id"), column("a"), column("b"), column("c"))
        val def = table("t", columns, key("id"), uniques = listOf(key("a"), key("a", "b"), key("c"))).copy(
            checks = listOf(CheckConstraint("ck", "a > 0")),
            foreignKeys = listOf(ForeignKey("fk", listOf("a"), "public", "o", listOf("id"), deferrable = false, initiallyDeferred = false)),
            indexes = listOf(IndexDef("ix", "CREATE INDEX ix ON t (a)")),
        )
        val common = QuickCompareRules.commonDef(def, listOf("c", "id", "a"))
        assertEquals(listOf("c", "id", "a"), common.columns.map { it.name })
        assertEquals(listOf("k_a", "k_c"), common.uniques.map { it.name })
        assertEquals(key("id"), common.primaryKey)
        assertTrue(common.checks.isEmpty())
        assertTrue(common.foreignKeys.isEmpty())
        assertTrue(common.indexes.isEmpty())
    }

    @Test
    fun `the outcome of a row compare is identical only when nothing differs`() {
        fun rows(onlyA: Long, onlyB: Long, different: Long) =
            QuickCompareRules.outcome(CompareMode.ROWS, 5, 5, onlyA, onlyB, different)
        assertEquals(CompareOutcome.IDENTICAL, rows(0, 0, 0))
        assertEquals(CompareOutcome.DIFFERENT, rows(1, 0, 0))
        assertEquals(CompareOutcome.DIFFERENT, rows(0, 1, 0))
        assertEquals(CompareOutcome.DIFFERENT, rows(0, 0, 1))
    }

    @Test
    fun `the outcome of a count compare is by the two counts`() {
        assertEquals(CompareOutcome.SAME_COUNT, QuickCompareRules.outcome(CompareMode.COUNTS, 3, 3, 0, 0, 0))
        assertEquals(CompareOutcome.COUNT_DIFFERS, QuickCompareRules.outcome(CompareMode.COUNTS, 3, 4, 0, 0, 0))
    }

    @Test
    fun `an unpaired table has the outcome of its side`() {
        assertEquals(CompareOutcome.ONLY_A, QuickCompareRules.outcome(CompareMode.ONLY_A, 3, 0, 0, 0, 0))
        assertEquals(CompareOutcome.ONLY_B, QuickCompareRules.outcome(CompareMode.ONLY_B, 0, 3, 0, 0, 0))
    }

    @Test
    fun `each filter lists its tables`() {
        fun matches(filter: CompareFilter, mode: CompareMode, outcome: CompareOutcome) =
            QuickCompareRules.matches(filter, mode, outcome)
        for (outcome in CompareOutcome.entries) {
            assertTrue(matches(CompareFilter.ALL, CompareMode.ROWS, outcome))
        }
        assertTrue(matches(CompareFilter.DIFFERENT, CompareMode.ROWS, CompareOutcome.DIFFERENT))
        assertTrue(matches(CompareFilter.DIFFERENT, CompareMode.COUNTS, CompareOutcome.COUNT_DIFFERS))
        assertFalse(matches(CompareFilter.DIFFERENT, CompareMode.ROWS, CompareOutcome.IDENTICAL))
        assertFalse(matches(CompareFilter.DIFFERENT, CompareMode.COUNTS, CompareOutcome.SAME_COUNT))
        assertFalse(matches(CompareFilter.DIFFERENT, CompareMode.ONLY_A, CompareOutcome.ONLY_A))
        assertTrue(matches(CompareFilter.IDENTICAL, CompareMode.ROWS, CompareOutcome.IDENTICAL))
        assertFalse(matches(CompareFilter.IDENTICAL, CompareMode.COUNTS, CompareOutcome.SAME_COUNT))
        assertTrue(matches(CompareFilter.COUNTS_ONLY, CompareMode.COUNTS, CompareOutcome.SAME_COUNT))
        assertTrue(matches(CompareFilter.COUNTS_ONLY, CompareMode.COUNTS, CompareOutcome.COUNT_DIFFERS))
        assertFalse(matches(CompareFilter.COUNTS_ONLY, CompareMode.ROWS, CompareOutcome.DIFFERENT))
        assertTrue(matches(CompareFilter.ONE_SIDE, CompareMode.ONLY_A, CompareOutcome.ONLY_A))
        assertTrue(matches(CompareFilter.ONE_SIDE, CompareMode.ONLY_B, CompareOutcome.ONLY_B))
        assertFalse(matches(CompareFilter.ONE_SIDE, CompareMode.ROWS, CompareOutcome.DIFFERENT))
    }

    @Test
    fun `the name filter is a case-insensitive contains and a blank text matches all`() {
        assertTrue(QuickCompareRules.nameMatches("Order_Items", "item"))
        assertTrue(QuickCompareRules.nameMatches("orders", "ORD"))
        assertFalse(QuickCompareRules.nameMatches("orders", "users"))
        assertTrue(QuickCompareRules.nameMatches("orders", ""))
        assertTrue(QuickCompareRules.nameMatches("orders", "   "))
    }

    @Test
    fun `the same schema of the same data source cannot be compared`() {
        assertFalse(QuickCompareRules.canCompare(Engine.POSTGRESQL, "ds", "shop", "public", Engine.POSTGRESQL, "ds", "shop", "public"))
        assertFalse(QuickCompareRules.canCompare(Engine.MYSQL, "ds", null, "shop", Engine.MYSQL, "ds", "other", "shop"))
        assertTrue(QuickCompareRules.canCompare(Engine.POSTGRESQL, "ds", "shop", "public", Engine.POSTGRESQL, "ds", "shop", "audit"))
        assertTrue(QuickCompareRules.canCompare(Engine.POSTGRESQL, "ds", "shop", "public", Engine.POSTGRESQL, "ds", "other", "public"))
        assertTrue(QuickCompareRules.canCompare(Engine.POSTGRESQL, "ds", "shop", "public", Engine.POSTGRESQL, "ds2", "shop", "public"))
    }

    @Test
    fun `a blank schema cannot be compared`() {
        assertFalse(QuickCompareRules.canCompare(Engine.POSTGRESQL, "a", "d", "", Engine.POSTGRESQL, "b", "d", "public"))
        assertFalse(QuickCompareRules.canCompare(Engine.POSTGRESQL, "a", "d", "public", Engine.POSTGRESQL, "b", "d", " "))
    }

    @Test
    fun `different engines can be compared even with the same names`() {
        assertTrue(QuickCompareRules.canCompare(Engine.POSTGRESQL, "ds", "shop", "shop", Engine.MYSQL, "ds", null, "shop"))
    }

    @Test
    fun `the notice depends on the engines`() {
        assertEquals("dialog.compare.notice.same", QuickCompareRules.noticeKey(Engine.MYSQL, Engine.MYSQL))
        assertEquals("dialog.compare.notice.engines", QuickCompareRules.noticeKey(Engine.MYSQL, Engine.POSTGRESQL))
    }

    private fun layout(vararg names: String, json: Set<String> = emptySet()) = SyncTable(
        "public", "t",
        names.map { SyncColumn(it, if (it in json) ColumnKind.JSON else ColumnKind.TEXT, true, false, true) },
        listOf(names[0]), listOf(names[0]), emptyList(), null, emptyList(), emptyList(), emptyList(),
    )

    @Test
    fun `a row only in A shows the A values`() {
        assertEquals(
            listOf(
                CompareLine("id", 1, null, hasA = true, hasB = false, differs = false),
                CompareLine("name", "x", null, hasA = true, hasB = false, differs = false),
            ),
            QuickCompareRules.detail(Insert(listOf(1), listOf(1, "x")), layout("id", "name")),
        )
    }

    @Test
    fun `a row only in B shows the B values`() {
        assertEquals(
            listOf(
                CompareLine("id", null, 1, hasA = false, hasB = true, differs = false),
                CompareLine("name", null, "x", hasA = false, hasB = true, differs = false),
            ),
            QuickCompareRules.detail(Delete(listOf(1), listOf(1, "x")), layout("id", "name")),
        )
    }

    @Test
    fun `a different row shows every column with both values and marks the changed ones`() {
        val update = Update(listOf(1), listOf(1, "b", "same"), listOf(1, "a", "same"), listOf("name"))
        assertEquals(
            listOf(
                CompareLine("id", 1, 1, hasA = true, hasB = true, differs = false),
                CompareLine("name", "a", "b", hasA = true, hasB = true, differs = true),
                CompareLine("code", "same", "same", hasA = true, hasB = true, differs = false),
            ),
            QuickCompareRules.detail(update, layout("id", "name", "code")),
        )
    }

    @Test
    fun `a JSON column is read from its original text`() {
        val update = Update(
            listOf(1), listOf(1, "{n}", "{\"a\":1}"), listOf(1, "{n}", "{\"a\": 2}"), listOf("doc"),
        )
        val lines = QuickCompareRules.detail(update, layout("id", "doc", json = setOf("doc")))
        assertEquals(
            CompareLine("doc", "{\"a\": 2}", "{\"a\":1}", hasA = true, hasB = true, differs = true),
            lines[1],
        )
    }
}
