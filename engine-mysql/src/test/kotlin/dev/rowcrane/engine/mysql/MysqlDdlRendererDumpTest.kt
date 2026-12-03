package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.ForeignKey
import dev.rowcrane.engine.core.model.IndexDef
import dev.rowcrane.engine.core.model.IndexPart
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.TableDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MysqlDdlRendererDumpTest {

    private fun column(name: String, type: String = "int", autoIncrement: Boolean = false) =
        ColumnDef(name, type, notNull = true, default = null, identity = null, generated = null, collation = null, comment = null, autoIncrement = autoIncrement)

    private fun index(name: String, vararg columns: String, unique: Boolean = false, kind: String? = null) = IndexDef(
        name = name, definition = "", unique = unique, kind = kind, method = if (kind == null) "BTREE" else null,
        parts = columns.map { IndexPart(it, null, null, false) },
    )

    private fun table(
        columns: List<ColumnDef>,
        primaryKey: KeyConstraint? = null,
        uniques: List<KeyConstraint> = emptyList(),
        indexes: List<IndexDef> = emptyList(),
        name: String = "orders",
    ) = TableDef(
        schema = "shop", name = name, owner = null, comment = null, unlogged = false, columns = columns,
        primaryKey = primaryKey, uniques = uniques, checks = emptyList(), foreignKeys = emptyList(), indexes = indexes,
        unsupported = listOf("triggers"), engine = "InnoDB", charset = "utf8mb4", collation = "utf8mb4_general_ci",
    )

    private val primary = KeyConstraint("PRIMARY", listOf("id"), false, false)

    @Test
    fun `create table is unqualified, keeps the primary key and leaves indexes out`() {
        val t = table(
            listOf(column("id", autoIncrement = true), column("code")),
            primary,
            uniques = listOf(KeyConstraint("code_unique", listOf("code"), false, false)),
            indexes = listOf(index("by_code", "code")),
        )
        val sql = MysqlDdlRenderer.dumpTable(t, autoIncrement = null)
        assertEquals(
            "CREATE TABLE orders (\n    id int NOT NULL AUTO_INCREMENT,\n    code int NOT NULL,\n    PRIMARY KEY (id)\n) " +
                "ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;\n",
            sql.create,
        )
        assertEquals(
            "ALTER TABLE orders\n    ADD UNIQUE KEY code_unique (code),\n    ADD KEY by_code (code);\n",
            sql.addIndexes,
        )
    }

    @Test
    fun `each FULLTEXT index after the first gets an ALTER TABLE of its own, in index order`() {
        val t = table(
            listOf(column("id"), column("a", "varchar(50)"), column("b", "varchar(50)")),
            primary,
            uniques = listOf(KeyConstraint("u_a", listOf("a"), false, false)),
            indexes = listOf(
                index("ft_a", "a", kind = "FULLTEXT"),
                index("by_a", "a"),
                index("ft_ab", "a", "b", kind = "FULLTEXT"),
                index("ft_b", "b", kind = "FULLTEXT"),
            ),
        )
        assertEquals(
            "ALTER TABLE orders\n    ADD UNIQUE KEY u_a (a),\n    ADD FULLTEXT KEY ft_a (a),\n    ADD KEY by_a (a);\n" +
                "ALTER TABLE orders\n    ADD FULLTEXT KEY ft_ab (a, b);\n" +
                "ALTER TABLE orders\n    ADD FULLTEXT KEY ft_b (b);\n",
            MysqlDdlRenderer.dumpTable(t, null).addIndexes,
        )
    }

    @Test
    fun `a single FULLTEXT index stays in the one ALTER TABLE`() {
        val t = table(listOf(column("id"), column("a", "varchar(50)")), primary, indexes = listOf(index("ft_a", "a", kind = "FULLTEXT")))
        assertEquals("ALTER TABLE orders\n    ADD FULLTEXT KEY ft_a (a);\n", MysqlDdlRenderer.dumpTable(t, null).addIndexes)
    }

    @Test
    fun `the counter is a table option only when given`() {
        val t = table(listOf(column("id", autoIncrement = true)), primary)
        assertTrue(MysqlDdlRenderer.dumpTable(t, 42).create.contains("COLLATE=utf8mb4_general_ci AUTO_INCREMENT=42;"))
        assertFalse(MysqlDdlRenderer.dumpTable(t, null).create.contains("AUTO_INCREMENT="))
    }

    @Test
    fun `a table without secondary indexes has no alter and writes no comment line`() {
        val sql = MysqlDdlRenderer.dumpTable(table(listOf(column("id")), primary), null)
        assertNull(sql.addIndexes)
        assertFalse(sql.create.contains("--"))
    }

    @Test
    fun `an auto increment column outside the primary key keeps its index in create table`() {
        val t = table(
            listOf(column("a"), column("seq", autoIncrement = true)),
            KeyConstraint("PRIMARY", listOf("a"), false, false),
            uniques = listOf(KeyConstraint("seq_unique", listOf("seq"), false, false)),
            indexes = listOf(index("by_a", "a")),
        )
        val sql = MysqlDdlRenderer.dumpTable(t, null)
        assertTrue(sql.create.contains("UNIQUE KEY seq_unique (seq)"))
        assertEquals("ALTER TABLE orders\n    ADD KEY by_a (a);\n", sql.addIndexes)
    }

    @Test
    fun `an auto increment column with no unique key keeps its plain index inline, and a unique key wins over it`() {
        val columns = listOf(column("a"), column("seq", autoIncrement = true))
        val pk = KeyConstraint("PRIMARY", listOf("a"), false, false)

        val plain = MysqlDdlRenderer.dumpTable(table(columns, pk, indexes = listOf(index("by_seq", "seq"), index("by_a", "a"))), null)
        assertTrue(plain.create.contains("    KEY by_seq (seq)"))
        assertFalse(plain.create.contains("by_a"))
        assertEquals("ALTER TABLE orders\n    ADD KEY by_a (a);\n", plain.addIndexes)

        val both = MysqlDdlRenderer.dumpTable(
            table(
                columns, pk,
                uniques = listOf(KeyConstraint("seq_unique", listOf("seq"), false, false)),
                indexes = listOf(index("by_seq", "seq")),
            ),
            null,
        )
        assertTrue(both.create.contains("    UNIQUE KEY seq_unique (seq)"))
        assertFalse(both.create.contains("by_seq"))
        assertEquals("ALTER TABLE orders\n    ADD KEY by_seq (seq);\n", both.addIndexes)
    }

    @Test
    fun `names that need quoting are quoted with doubled backticks`() {
        val sql = MysqlDdlRenderer.dumpTable(table(listOf(column("id")), KeyConstraint("PRIMARY", listOf("id"), false, false), name = "we`ird\nname"), null)
        assertTrue(sql.create.startsWith("CREATE TABLE `we``ird\nname` ("))
    }

    @Test
    fun `a foreign key is unqualified`() {
        val fk = ForeignKey("fk_items", listOf("order_id"), "shop", "orders", listOf("id"), "CASCADE", "RESTRICT", deferrable = false, initiallyDeferred = false)
        assertEquals(
            "ALTER TABLE items\n    ADD CONSTRAINT fk_items FOREIGN KEY (order_id) REFERENCES orders (id) ON UPDATE CASCADE ON DELETE RESTRICT;\n",
            MysqlDdlRenderer.dumpForeignKey(table(listOf(column("order_id")), name = "items"), fk),
        )
    }
}
