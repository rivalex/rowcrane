package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.SyncDialogRules.Blocked
import dev.rowcrane.engine.core.sync.SyncDialogRules.Endpoint
import dev.rowcrane.engine.core.sync.SyncDialogRules.Problem
import dev.rowcrane.engine.core.sync.SyncDialogRules.TargetOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SyncDialogRulesTest {

    private fun node(kind: TreeNodeKind, name: String, database: String? = null, schema: String? = null, ds: String = "ds1") =
        TreeNode(kind, ds, database, schema, name)

    private fun table(name: String, keyed: Boolean = true) = TableDef(
        "public", name, null, null, false,
        listOf(ColumnDef("id", "int", true, null, null, null, null, null)),
        if (keyed) KeyConstraint("pk", listOf("id"), false, false) else null,
        emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
    )

    private val source = Endpoint("ds1", "app", "public")

    private fun blocked(
        engine: Engine = Engine.POSTGRESQL,
        source: Endpoint = this.source,
        target: Endpoint? = Endpoint("ds2", "app", "public"),
        readOnly: Boolean = false,
        checked: List<TableDef> = listOf(table("a")),
        operations: Int = 2,
    ) = SyncDialogRules.blocked(engine, source, target, "Prod", readOnly, checked, operations)

    @Test
    fun `a data source alone is a valid selection with no database, schema or table`() {
        assertEquals(
            SelectionScope("ds1", null, null, emptyList()),
            SyncDialogRules.scope(Engine.POSTGRESQL, listOf(node(TreeNodeKind.DATA_SOURCE, "ds"))),
        )
    }

    @Test
    fun `tables of one schema give the database, the schema and the table names`() {
        val nodes = listOf(
            node(TreeNodeKind.TABLE, "a", "app", "public"),
            node(TreeNodeKind.TABLE, "b", "app", "public"),
            node(TreeNodeKind.TABLE, "a", "app", "public"),
        )
        assertEquals(SelectionScope("ds1", "app", "public", listOf("a", "b")), SyncDialogRules.scope(Engine.POSTGRESQL, nodes))
    }

    @Test
    fun `a database node carries its own name as the database`() {
        assertEquals(
            SelectionScope("ds1", "app", null, emptyList()),
            SyncDialogRules.scope(Engine.POSTGRESQL, listOf(node(TreeNodeKind.DATABASE, "app"))),
        )
    }

    @Test
    fun `a schema node with tables of that schema is one scope`() {
        val nodes = listOf(
            node(TreeNodeKind.SCHEMA, "public", "app", "public"),
            node(TreeNodeKind.TABLE, "a", "app", "public"),
        )
        assertEquals(SelectionScope("ds1", "app", "public", listOf("a")), SyncDialogRules.scope(Engine.POSTGRESQL, nodes))
    }

    @Test
    fun `several data sources, databases or schemas are not one scope`() {
        assertNull(
            SyncDialogRules.scope(
                Engine.POSTGRESQL,
                listOf(node(TreeNodeKind.TABLE, "a", "app", "public"), node(TreeNodeKind.TABLE, "b", "app", "public", ds = "ds2")),
            ),
        )
        assertNull(
            SyncDialogRules.scope(
                Engine.POSTGRESQL,
                listOf(node(TreeNodeKind.DATABASE, "app"), node(TreeNodeKind.DATABASE, "other")),
            ),
        )
        assertNull(
            SyncDialogRules.scope(
                Engine.POSTGRESQL,
                listOf(node(TreeNodeKind.TABLE, "a", "app", "public"), node(TreeNodeKind.TABLE, "b", "app", "sales")),
            ),
        )
        assertNull(
            SyncDialogRules.scope(
                Engine.POSTGRESQL,
                listOf(node(TreeNodeKind.SCHEMA, "public", "app", "public"), node(TreeNodeKind.TABLE, "b", "other", "public")),
            ),
        )
    }

    @Test
    fun `an empty selection and tables without a schema are not a scope`() {
        assertNull(SyncDialogRules.scope(Engine.POSTGRESQL, emptyList()))
        assertNull(SyncDialogRules.scope(Engine.POSTGRESQL, listOf(node(TreeNodeKind.TABLE, "a", "app", null))))
    }

    @Test
    fun `in MySQL a database node is the schema and the database stays null`() {
        assertEquals(
            SelectionScope("ds1", null, "shop", emptyList()),
            SyncDialogRules.scope(Engine.MYSQL, listOf(node(TreeNodeKind.DATABASE, "shop", "shop"))),
        )
        assertEquals(
            SelectionScope("ds1", null, "shop", listOf("a")),
            SyncDialogRules.scope(
                Engine.MYSQL,
                listOf(node(TreeNodeKind.DATABASE, "shop", "shop"), node(TreeNodeKind.TABLE, "a", "shop", "shop")),
            ),
        )
        assertNull(
            SyncDialogRules.scope(
                Engine.MYSQL,
                listOf(node(TreeNodeKind.DATABASE, "shop"), node(TreeNodeKind.DATABASE, "blog")),
            ),
        )
    }

    @Test
    fun `tables selected in the tree start checked only on the selected scope`() {
        val all = listOf("a", "b", "c")
        assertEquals(listOf("a", "c"), SyncDialogRules.preselected(all, listOf("c", "a", "gone"), true).toList())
        assertEquals(emptySet<String>(), SyncDialogRules.preselected(all, listOf("a"), false))
        assertEquals(emptySet<String>(), SyncDialogRules.preselected(all, emptyList(), true))
    }

    @Test
    fun `select all checks only the tables with a usable match key`() {
        val defs = listOf(table("a"), table("b", keyed = false), table("c"))
        assertEquals(listOf("a", "c"), SyncDialogRules.checkable(defs).toList())
        assertEquals(emptySet<String>(), SyncDialogRules.checkable(emptyList()))
    }

    @Test
    fun `every problem has its own message key`() {
        val expected = mapOf(
            Problem.NO_SOURCE_SCHEMA to "dialog.sync.error.no.source.schema",
            Problem.NO_TABLE to "dialog.sync.error.no.table",
            Problem.NO_TARGET to "dialog.sync.error.no.target",
            Problem.TARGET_READ_ONLY to "dialog.sync.error.read.only.target",
            Problem.NO_TARGET_SCHEMA to "dialog.sync.error.no.schema",
            Problem.SAME_TARGET to "dialog.sync.error.same.target",
            Problem.NO_OPERATION to "dialog.sync.error.no.operation",
            Problem.NO_KEY to "error.sync.table.no.key",
        )
        Problem.entries.forEach { assertEquals(expected.getValue(it), SyncDialogRules.messageKey(it)) }
        assertEquals(Problem.entries.size, Problem.entries.map { SyncDialogRules.messageKey(it) }.toSet().size)
    }

    @Test
    fun `the PostgreSQL schema preset is the wanted one, then public, then the first`() {
        val schemas = listOf("alpha", "public", "zeta")
        assertEquals("zeta", SyncDialogRules.presetSchema(Engine.POSTGRESQL, schemas, "zeta"))
        assertEquals("public", SyncDialogRules.presetSchema(Engine.POSTGRESQL, schemas, "missing"))
        assertEquals("public", SyncDialogRules.presetSchema(Engine.POSTGRESQL, schemas, null))
        assertEquals("alpha", SyncDialogRules.presetSchema(Engine.POSTGRESQL, listOf("alpha", "zeta"), null))
        assertNull(SyncDialogRules.presetSchema(Engine.POSTGRESQL, emptyList(), "public"))
    }

    @Test
    fun `the MySQL schema preset is the wanted one, then the first, never public`() {
        val schemas = listOf("alpha", "public", "zeta")
        assertEquals("zeta", SyncDialogRules.presetSchema(Engine.MYSQL, schemas, "zeta"))
        assertEquals("alpha", SyncDialogRules.presetSchema(Engine.MYSQL, schemas, "missing"))
        assertEquals("alpha", SyncDialogRules.presetSchema(Engine.MYSQL, schemas, null))
        assertNull(SyncDialogRules.presetSchema(Engine.MYSQL, emptyList(), "public"))
    }

    @Test
    fun `a preset is the first preferred entry that is listed, else the first one`() {
        val options = listOf("alpha", "public", "zeta")
        assertEquals("zeta", SyncDialogRules.preset(options, "zeta", "public"))
        assertEquals("public", SyncDialogRules.preset(options, null, "public"))
        assertEquals("public", SyncDialogRules.preset(options, "missing", "public"))
        assertEquals("alpha", SyncDialogRules.preset(options, "missing"))
        assertNull(SyncDialogRules.preset(emptyList(), "public"))
    }

    @Test
    fun `targets are ordered by name ignoring case, then by id`() {
        val ordered = SyncDialogRules.orderTargets(
            listOf(
                TargetOption("3", "beta", true),
                TargetOption("2", "Alpha", false),
                TargetOption("1", "alpha", false),
                TargetOption("4", "Alpha", false),
            ),
        )
        assertEquals(listOf("1", "2", "4", "3"), ordered.map { it.id })
        assertEquals(true, ordered.last().readOnly)
    }

    @Test
    fun `a complete choice is not blocked`() {
        assertNull(blocked())
    }

    @Test
    fun `a read-only target cannot be confirmed and the message names it`() {
        assertEquals(Blocked(Problem.TARGET_READ_ONLY, "Prod"), blocked(readOnly = true))
    }

    @Test
    fun `the problems are reported in order`() {
        assertEquals(Blocked(Problem.NO_SOURCE_SCHEMA), blocked(source = Endpoint("ds1", "app", null)))
        assertEquals(Blocked(Problem.NO_TABLE), blocked(checked = emptyList()))
        assertEquals(Blocked(Problem.NO_TARGET), blocked(target = null))
        assertEquals(Blocked(Problem.NO_TARGET_SCHEMA), blocked(target = Endpoint("ds2", "app", null)))
        assertEquals(Blocked(Problem.NO_OPERATION), blocked(operations = 0))

        // Two problems at once: the earlier one is reported.
        val noSchema = Endpoint("ds1", "app", null)
        assertEquals(Blocked(Problem.NO_SOURCE_SCHEMA), blocked(source = noSchema, checked = emptyList()))
        assertEquals(Blocked(Problem.NO_TABLE), blocked(checked = emptyList(), target = null))
        assertEquals(Blocked(Problem.TARGET_READ_ONLY, "Prod"), blocked(readOnly = true, target = Endpoint("ds2", "app", null)))
        assertEquals(Blocked(Problem.TARGET_READ_ONLY, "Prod"), blocked(readOnly = true, target = Endpoint("ds1", "app", "public")))
        assertEquals(Blocked(Problem.SAME_TARGET), blocked(target = Endpoint("ds1", "app", "public"), operations = 0))
        assertEquals(Blocked(Problem.NO_OPERATION), blocked(operations = 0, checked = listOf(table("k", keyed = false))))
    }

    @Test
    fun `the target must differ from the source by data source, database or schema`() {
        assertEquals(Blocked(Problem.SAME_TARGET), blocked(target = Endpoint("ds1", "app", "public")))
        assertEquals(Blocked(Problem.SAME_TARGET), blocked(target = Endpoint("ds1", null, "public")))
        assertNull(blocked(target = Endpoint("ds1", "other", "public")))
        assertNull(blocked(target = Endpoint("ds1", "app", "sales")))
        assertNull(blocked(target = Endpoint("ds2", "app", "public")))
    }

    @Test
    fun `in MySQL the same data source and schema is the same target whatever the database`() {
        val mysqlSource = Endpoint("ds1", null, "shop")
        assertEquals(
            Blocked(Problem.SAME_TARGET),
            blocked(Engine.MYSQL, mysqlSource, Endpoint("ds1", "ignored", "shop")),
        )
        assertNull(blocked(Engine.MYSQL, mysqlSource, Endpoint("ds1", null, "blog")))
    }

    @Test
    fun `a checked table without a usable match key blocks and is named`() {
        assertEquals(
            Blocked(Problem.NO_KEY, "b, c"),
            blocked(checked = listOf(table("a"), table("b", keyed = false), table("c", keyed = false))),
        )
    }

    @Test
    fun `the model names are listed and the server is not read unless asked`() {
        var reads = 0
        val server = { reads++; listOf("a", "b", "c") }
        assertEquals(listOf("a", "b"), SyncDialogRules.listed(listOf("a", "b"), "x", false, server))
        assertEquals(0, reads)
    }

    @Test
    fun `without model names the list holds the URL database`() {
        assertEquals(listOf("app"), SyncDialogRules.listed(emptyList(), "app", false) { listOf("other") })
        assertEquals(emptyList<String>(), SyncDialogRules.listed(emptyList(), null, false) { listOf("other") })
    }

    @Test
    fun `show all adds the server names after the listed ones without duplicates`() {
        assertEquals(listOf("app", "b", "c"), SyncDialogRules.listed(emptyList(), "app", true) { listOf("b", "app", "c") })
        assertEquals(listOf("a", "b", "c"), SyncDialogRules.listed(listOf("a", "b"), "x", true) { listOf("b", "c") })
    }

    @Test
    fun `the server names are used only when the model has none`() {
        var reads = 0
        val server = { reads++; listOf("public") }
        assertEquals(listOf("s1"), SyncDialogRules.modelOrServer(listOf("s1")) { server() })
        assertEquals(0, reads)
        assertEquals(listOf("public"), SyncDialogRules.modelOrServer(emptyList()) { server() })
        assertEquals(1, reads)
    }

    @Test
    fun `the database of a JDBC URL`() {
        assertEquals("app", SyncDialogRules.urlDatabase("jdbc:postgresql://localhost:5432/app"))
        assertEquals("app", SyncDialogRules.urlDatabase("jdbc:postgresql://h1:5432,h2:5432/app?ssl=true"))
        assertEquals("shop", SyncDialogRules.urlDatabase("jdbc:mysql://127.0.0.1:3306/shop?useSSL=false"))
        assertNull(SyncDialogRules.urlDatabase("jdbc:mysql://127.0.0.1:3306/"))
        assertNull(SyncDialogRules.urlDatabase("jdbc:postgresql://localhost:5432"))
        assertNull(SyncDialogRules.urlDatabase("not a url"))
        assertNull(SyncDialogRules.urlDatabase(null))
    }

    @Test
    fun `the target database preset is the URL database, then the source, then the first`() {
        assertEquals("rivalex_synccopy", SyncDialogRules.presetTargetDatabase(listOf("rivalex_synccopy"), "rivalex_synccopy", "rivalex"))
        assertEquals(
            "rivalex_synccopy",
            SyncDialogRules.presetTargetDatabase(listOf("rivalex", "rivalex_synccopy"), "rivalex_synccopy", "rivalex"),
        )
        assertEquals("rivalex", SyncDialogRules.presetTargetDatabase(listOf("other", "rivalex"), null, "rivalex"))
        assertEquals("other", SyncDialogRules.presetTargetDatabase(listOf("other", "third"), "gone", "rivalex"))
    }

    @Test
    fun `the target schema preset follows the URL database in MySQL and the source schema in PostgreSQL`() {
        assertEquals(
            "rivalex_synccopy",
            SyncDialogRules.presetTargetSchema(Engine.MYSQL, listOf("rivalex", "rivalex_synccopy"), "rivalex_synccopy", "rivalex"),
        )
        assertEquals("sales", SyncDialogRules.presetTargetSchema(Engine.POSTGRESQL, listOf("public", "sales"), "app", "sales"))
        assertEquals("public", SyncDialogRules.presetTargetSchema(Engine.POSTGRESQL, listOf("sales", "public"), "app", "gone"))
    }

    @Test
    fun `the server key holds the sorted hosts and the ports with the engine default`() {
        assertEquals("localhost:5432", SyncDialogRules.serverKey(Engine.POSTGRESQL, "jdbc:postgresql://localhost:5432/app"))
        assertEquals("localhost:5432", SyncDialogRules.serverKey(Engine.POSTGRESQL, "jdbc:postgresql://LocalHost/app?x=y"))
        assertEquals("localhost:3306", SyncDialogRules.serverKey(Engine.MYSQL, "jdbc:mysql://localhost/app"))
        assertEquals("a,b:5432,5433", SyncDialogRules.serverKey(Engine.POSTGRESQL, "jdbc:postgresql://b:5433,a:5432/app"))
        assertEquals("[::1]:5432", SyncDialogRules.serverKey(Engine.POSTGRESQL, "jdbc:postgresql://[::1]/app"))
        assertNull(SyncDialogRules.serverKey(Engine.POSTGRESQL, "jdbc:postgresql:app"))
        assertNull(SyncDialogRules.serverKey(Engine.POSTGRESQL, null))
    }

    @Test
    fun `two data sources on the same server with the same database and schema are the same target`() {
        val server = SyncDialogRules.serverKey(Engine.POSTGRESQL, "jdbc:postgresql://localhost:5432/a")
        val sameServer = Endpoint("ds1", "rivalex", "public", server)
        assertEquals(
            Blocked(Problem.SAME_TARGET),
            blocked(source = sameServer, target = Endpoint("ds2", "rivalex", "public", server)),
        )
        assertNull(blocked(source = sameServer, target = Endpoint("ds2", "rivalex_synccopy", "public", server)))
        assertNull(blocked(source = sameServer, target = Endpoint("ds2", "rivalex", "sales", server)))
        val otherPort = SyncDialogRules.serverKey(Engine.POSTGRESQL, "jdbc:postgresql://localhost:5433/a")
        assertNull(blocked(source = sameServer, target = Endpoint("ds2", "rivalex", "public", otherPort)))
        assertNull(blocked(source = sameServer, target = Endpoint("ds2", "rivalex", "public", null)))
    }
}
