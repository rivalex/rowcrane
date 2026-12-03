package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.model.ForeignKey
import dev.rowcrane.engine.core.model.TableDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MysqlDumpCatalogTest {

    private fun table(name: String, engine: String?, unsupported: List<String> = emptyList(), foreignKeys: List<ForeignKey> = emptyList()) =
        TableDef(
            schema = "shop", name = name, owner = null, comment = null, unlogged = false, columns = emptyList(),
            primaryKey = null, uniques = emptyList(), checks = emptyList(), foreignKeys = foreignKeys, indexes = emptyList(),
            unsupported = unsupported, engine = engine,
        )

    @Test
    fun `engines other than InnoDB, MyISAM and MEMORY are unsupported`() {
        assertFalse(MysqlDumpCatalog.unsupportedEngine("InnoDB"))
        assertFalse(MysqlDumpCatalog.unsupportedEngine("MyISAM"))
        assertFalse(MysqlDumpCatalog.unsupportedEngine("MEMORY"))
        assertTrue(MysqlDumpCatalog.unsupportedEngine("CSV"))
        assertTrue(MysqlDumpCatalog.unsupportedEngine(null))
    }

    @Test
    fun `only InnoDB is inside the snapshot`() {
        assertFalse(MysqlDumpCatalog.outsideSnapshot("innodb"))
        assertTrue(MysqlDumpCatalog.outsideSnapshot("MyISAM"))
        assertTrue(MysqlDumpCatalog.outsideSnapshot("MEMORY"))
    }

    @Test
    fun `the algorithm comes from the first words of SHOW CREATE VIEW`() {
        assertEquals("MERGE", MysqlDumpCatalog.viewAlgorithm("CREATE ALGORITHM=MERGE DEFINER=`root`@`localhost` SQL SECURITY DEFINER VIEW `v` AS select 1"))
        assertEquals("TEMPTABLE", MysqlDumpCatalog.viewAlgorithm("CREATE ALGORITHM=TEMPTABLE DEFINER=`a`@`b` VIEW `v` AS select 1"))
        assertEquals("UNDEFINED", MysqlDumpCatalog.viewAlgorithm("CREATE VIEW `v` AS select 1"))
    }

    @Test
    fun `a view comes after the views it uses`() {
        val texts = linkedMapOf(
            "a_top" to "select * from `b_base`",
            "b_base" to "select * from `t`",
            "c_other" to "select 1",
        )
        assertEquals(listOf("b_base", "a_top", "c_other"), MysqlDumpCatalog.viewOrder(texts, ignoreCase = false))
        assertEquals(listOf("b_base", "a_top", "c_other"), MysqlDumpCatalog.viewOrder(texts.mapValues { it.value.replace("b_base", "B_BASE") }, ignoreCase = true))
    }

    @Test
    fun `a view that names itself is not a cycle`() {
        assertEquals(listOf("v"), MysqlDumpCatalog.viewOrder(mapOf("v" to "select `v`.`id` from `t` `v`"), ignoreCase = false))
    }

    @Test
    fun `model findings name the table, the unsupported label, the foreign key and the view`() {
        val fk = ForeignKey("fk_other", listOf("a"), "elsewhere", "t", listOf("id"), deferrable = false, initiallyDeferred = false)
        val own = ForeignKey("fk_own", listOf("a"), "shop", "t", listOf("id"), deferrable = false, initiallyDeferred = false)
        val found = MysqlDumpCatalog.modelFindings(
            listOf(
                table("plain", "InnoDB", foreignKeys = listOf(own)),
                table("csv", "CSV"),
                table("part", "InnoDB", unsupported = listOf("partitioned table")),
                table("trig", "InnoDB", unsupported = listOf("triggers")),
                table("linked", "InnoDB", foreignKeys = listOf(fk)),
            ),
            mapOf("v_one" to setOf("elsewhere"), "v_two" to emptySet()),
            ignoreCase = false,
        )
        assertEquals(
            listOf(
                "CSV table csv",
                "partitioned table part",
                "foreign key to another database linked.fk_other",
                "view reading another database v_one",
            ),
            found,
        )
    }

    @Test
    fun `a foreign key to the same database with another case is not foreign when names ignore case`() {
        val fk = ForeignKey("fk", listOf("a"), "SHOP", "t", listOf("id"), deferrable = false, initiallyDeferred = false)
        assertEquals(emptyList<String>(), MysqlDumpCatalog.modelFindings(listOf(table("x", "InnoDB", foreignKeys = listOf(fk))), emptyMap(), ignoreCase = true))
        assertEquals(1, MysqlDumpCatalog.modelFindings(listOf(table("x", "InnoDB", foreignKeys = listOf(fk))), emptyMap(), ignoreCase = false).size)
    }

    @Test
    fun `a view statement has no definer and keeps algorithm, security and check option`() {
        assertEquals(
            "CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW `we``ird` AS select 1 AS `a` WITH CASCADED CHECK OPTION;\n",
            MysqlDumpCatalog.createView("we`ird", "MERGE", "INVOKER", "CASCADED", "select 1 AS `a`;\n"),
        )
        assertEquals(
            "CREATE ALGORITHM=UNDEFINED SQL SECURITY DEFINER VIEW `v` AS select 1;\n",
            MysqlDumpCatalog.createView("v", "UNDEFINED", null, null, "select 1"),
        )
    }

    @Test
    fun `a view statement refuses a word the server does not use`() {
        assertThrows(IllegalArgumentException::class.java) { MysqlDumpCatalog.createView("v", "MERGE; DROP", "DEFINER", null, "select 1") }
        assertThrows(IllegalArgumentException::class.java) { MysqlDumpCatalog.createView("v", "MERGE", "ROOT", null, "select 1") }
        assertThrows(IllegalArgumentException::class.java) { MysqlDumpCatalog.createView("v", "MERGE", "DEFINER", "ALL", "select 1") }
    }
}
