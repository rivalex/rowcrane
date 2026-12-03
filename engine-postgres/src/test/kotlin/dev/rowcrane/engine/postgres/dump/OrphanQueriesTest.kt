package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** The text of the orphan row queries. The server side of them is in [PostgresRestoreOrphanTest]. */
class OrphanQueriesTest {

    private val child = TableRef("app", "child")
    private val parent = TableRef("app", "parent")
    private val EQ = OrphanQueries.Operator("pg_catalog", "=")

    private val oneColumn = "c.\"parent_id\" IS NOT NULL AND NOT EXISTS " +
        "(SELECT 1 FROM \"app\".\"parent\" AS p WHERE p.\"id\" OPERATOR(\"pg_catalog\".=) c.\"parent_id\")"
    private val twoColumnsSimple = "c.\"a\" IS NOT NULL AND c.\"b\" IS NOT NULL AND NOT EXISTS " +
        "(SELECT 1 FROM \"app\".\"parent\" AS p WHERE p.\"x\" OPERATOR(\"pg_catalog\".=) c.\"a\" AND p.\"y\" OPERATOR(\"pg_catalog\".=) c.\"b\")"
    private val twoColumnsFull = "($twoColumnsSimple) OR " +
        "((c.\"a\" IS NULL OR c.\"b\" IS NULL) AND (c.\"a\" IS NOT NULL OR c.\"b\" IS NOT NULL))"

    @Test
    fun `count for one column`() {
        assertEquals(
            "SELECT count(*) FROM \"app\".\"child\" AS c WHERE $oneColumn",
            OrphanQueries.count(child, parent, listOf("parent_id"), listOf("id"), listOf(EQ), OrphanQueries.MATCH_SIMPLE),
        )
    }

    @Test
    fun `delete for one column`() {
        assertEquals(
            "DELETE FROM \"app\".\"child\" AS c WHERE $oneColumn",
            OrphanQueries.delete(child, parent, listOf("parent_id"), listOf("id"), listOf(EQ), OrphanQueries.MATCH_SIMPLE),
        )
    }

    @Test
    fun `match full with one column is the simple condition, since no row can be partly null`() {
        assertEquals(
            OrphanQueries.count(child, parent, listOf("parent_id"), listOf("id"), listOf(EQ), OrphanQueries.MATCH_SIMPLE),
            OrphanQueries.count(child, parent, listOf("parent_id"), listOf("id"), listOf(EQ), OrphanQueries.MATCH_FULL),
        )
    }

    @Test
    fun `count and delete for two columns, match simple`() {
        assertEquals(
            "SELECT count(*) FROM \"app\".\"child\" AS c WHERE $twoColumnsSimple",
            OrphanQueries.count(child, parent, listOf("a", "b"), listOf("x", "y"), listOf(EQ, EQ), OrphanQueries.MATCH_SIMPLE),
        )
        assertEquals(
            "DELETE FROM \"app\".\"child\" AS c WHERE $twoColumnsSimple",
            OrphanQueries.delete(child, parent, listOf("a", "b"), listOf("x", "y"), listOf(EQ, EQ), OrphanQueries.MATCH_SIMPLE),
        )
    }

    @Test
    fun `count and delete for two columns, match full also take a partly null key`() {
        assertEquals(
            "SELECT count(*) FROM \"app\".\"child\" AS c WHERE $twoColumnsFull",
            OrphanQueries.count(child, parent, listOf("a", "b"), listOf("x", "y"), listOf(EQ, EQ), OrphanQueries.MATCH_FULL),
        )
        assertEquals(
            "DELETE FROM \"app\".\"child\" AS c WHERE $twoColumnsFull",
            OrphanQueries.delete(child, parent, listOf("a", "b"), listOf("x", "y"), listOf(EQ, EQ), OrphanQueries.MATCH_FULL),
        )
    }

    @Test
    fun `the column lists follow the order given, not the alphabet`() {
        assertEquals(
            "SELECT count(*) FROM \"app\".\"child\" AS c WHERE c.\"b\" IS NOT NULL AND c.\"a\" IS NOT NULL AND NOT EXISTS " +
                "(SELECT 1 FROM \"app\".\"parent\" AS p WHERE p.\"y\" OPERATOR(\"pg_catalog\".=) c.\"b\" AND p.\"x\" OPERATOR(\"pg_catalog\".=) c.\"a\")",
            OrphanQueries.count(child, parent, listOf("b", "a"), listOf("y", "x"), listOf(EQ, EQ), OrphanQueries.MATCH_SIMPLE),
        )
    }

    @Test
    fun `identifiers are quoted`() {
        val sql = OrphanQueries.count(TableRef("we\"ird", "Child Table"), TableRef(null, "Parent"), listOf("Col\"1"), listOf("id"), listOf(EQ), OrphanQueries.MATCH_SIMPLE)
        assertEquals(
            "SELECT count(*) FROM \"we\"\"ird\".\"Child Table\" AS c WHERE c.\"Col\"\"1\" IS NOT NULL AND NOT EXISTS " +
                "(SELECT 1 FROM \"Parent\" AS p WHERE p.\"id\" OPERATOR(\"pg_catalog\".=) c.\"Col\"\"1\")",
            sql,
        )
    }

    @Test
    fun `the operator of the key is used, schema qualified`() {
        assertEquals(
            "SELECT count(*) FROM \"app\".\"child\" AS c WHERE c.\"pid\" IS NOT NULL AND NOT EXISTS " +
                "(SELECT 1 FROM \"app\".\"parent\" AS p WHERE p.\"id\" OPERATOR(\"my\"\"s\".<=>) c.\"pid\")",
            OrphanQueries.count(child, parent, listOf("pid"), listOf("id"), listOf(OrphanQueries.Operator("my\"s", "<=>")), OrphanQueries.MATCH_SIMPLE),
        )
    }

    @Test
    fun `an operator name that is not made of operator characters is refused`() {
        assertThrows(IllegalArgumentException::class.java) { OrphanQueries.Operator("public", "=) OR (1=1") }
        assertThrows(IllegalArgumentException::class.java) { OrphanQueries.Operator("public", "") }
        assertThrows(IllegalArgumentException::class.java) { OrphanQueries.Operator("public", "a") }
    }

    @Test
    fun `an unknown match type or unequal column lists are refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            OrphanQueries.count(child, parent, listOf("a"), listOf("x"), listOf(EQ), 'p')
        }
        assertThrows(IllegalArgumentException::class.java) {
            OrphanQueries.delete(child, parent, listOf("a", "b"), listOf("x"), listOf(EQ, EQ), OrphanQueries.MATCH_SIMPLE)
        }
        assertThrows(IllegalArgumentException::class.java) {
            OrphanQueries.delete(child, parent, emptyList(), emptyList(), emptyList(), OrphanQueries.MATCH_SIMPLE)
        }
    }
}
