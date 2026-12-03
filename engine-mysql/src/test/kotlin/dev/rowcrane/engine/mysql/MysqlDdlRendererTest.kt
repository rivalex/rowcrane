package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.model.CheckConstraint
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.ForeignKey
import dev.rowcrane.engine.core.model.Generated
import dev.rowcrane.engine.core.model.IndexDef
import dev.rowcrane.engine.core.model.IndexPart
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.SchemaDef
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.model.ViewDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class MysqlDdlRendererTest {

    companion object {
        private const val BASIC = "/fixtures/mysql/basic.sql"
        private const val MYSQL8 = "/fixtures/mysql/mysql8.sql"

        /** The database name the golden files show; the tests run on a random name and replace it. */
        private const val GOLDEN_DATABASE = "app"

        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        @JvmStatic
        fun images84(): List<String> = MysqlServers.images.filter { it.startsWith("mysql:8.4") }

        private fun fixturesFor(image: String): Array<String> =
            if (image.startsWith("mysql:5.7")) arrayOf(BASIC) else arrayOf(BASIC, MYSQL8)
    }

    private fun golden(name: String, style: DdlStyle): String {
        val path = "/golden/mysql/$name.${style.name.lowercase()}.sql"
        return checkNotNull(MysqlDdlRendererTest::class.java.getResourceAsStream(path)) {
            "Golden file not found: $path"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun introspect(image: String, vararg fixtures: String): Pair<String, SchemaModel> =
        MysqlServers.freshDatabase(image, *fixtures).use { session ->
            val database = session.target.database!!
            database to MysqlIntrospector(session).introspect(setOf(database))
        }

    @ParameterizedTest
    @MethodSource("images84")
    fun `every object renders exactly its golden file`(image: String) {
        var checked = 0
        for (fixture in listOf(BASIC, MYSQL8)) {
            val (database, model) = introspect(image, fixture)
            for (style in DdlStyle.entries) {
                for (table in model.schemas.single().tables) {
                    val rendered = MysqlDdlRenderer.table(table, style).replace(database, GOLDEN_DATABASE)
                    assertEquals(golden(table.name, style), rendered)
                    checked++
                }
                for (view in model.schemas.single().views) {
                    val rendered = MysqlDdlRenderer.view(view, style).replace(database, GOLDEN_DATABASE)
                    assertEquals(golden(view.name, style), rendered)
                    checked++
                }
            }
        }
        // 8 tables and 1 view, in both styles.
        assertEquals(18, checked)
    }

    /**
     * Introspects the fixtures, renders the whole model, runs the script on a fresh database and introspects again.
     * The view definitions name the database they were read from, so the model is first renamed to the
     * name of the fresh database; that is the only normalisation. Nothing else is dropped from the comparison except
     * the tables with unsupported features (partitions, triggers), which are rendered but not compared.
     */
    @ParameterizedTest
    @MethodSource("images")
    fun `rendering the fixtures and running them gives the same model`(image: String) {
        for (style in DdlStyle.entries) {
            val (database, original) = introspect(image, *fixturesFor(image))
            val excluded = original.schemas.flatMap { s -> s.tables.filter { it.unsupported.isNotEmpty() }.map { it.name } }.toSet()
            assertEquals(setOf("counters"), excluded)

            var script = ""
            var target = ""
            val restored = MysqlServers.freshDatabaseFrom(image) { name ->
                target = name
                script = MysqlDdlRenderer.schema(renamed(original, database, name), style)
                assertFalse(script.contains(database), script)
                listOf(script)
            }.use { MysqlIntrospector(it).introspect(setOf(target)) }

            val expected = withoutTables(renamed(original, database, target), excluded)
            val actual = withoutTables(restored, excluded)
            // Not vacuous: the compared model holds the tables and the view of the fixtures.
            val compared = expected.schemas.single()
            assertTrue(compared.tables.map { it.name }.containsAll(listOf("accounts", "orders")), "tables")
            assertEquals(listOf("active_accounts"), compared.views.map { it.name })
            assertTrue(compared.tables.single { it.name == "accounts" }.indexes.size >= 3)
            assertEquals(expected, actual, "style $style, script:\n$script")
        }
    }

    private fun withoutTables(model: SchemaModel, excluded: Set<String>): SchemaModel =
        SchemaModel(model.schemas.map { s -> s.copy(tables = s.tables.filter { it.name !in excluded }) })

    /** The model with the database [from] renamed to [to] everywhere, including the qualifier in view definitions. */
    private fun renamed(model: SchemaModel, from: String, to: String): SchemaModel = SchemaModel(
        model.schemas.map { s ->
            s.copy(
                name = to,
                tables = s.tables.map { t ->
                    t.copy(
                        schema = to,
                        foreignKeys = t.foreignKeys.map { fk -> if (fk.refSchema == from) fk.copy(refSchema = to) else fk },
                    )
                },
                views = s.views.map { v -> v.copy(schema = to, query = v.query.replace("`$from`", "`$to`")) },
            )
        },
    )

    @Test
    fun `renaming the database leaves no trace of the old name`() {
        val (database, model) = introspect("mysql:8.4", BASIC)
        val renamed = renamed(model, database, "other")
        assertFalse(renamed.toString().contains(database))
        assertTrue(renamed.toString().contains("`other`.`accounts`"))
    }

    private fun column(
        name: String,
        type: String = "varchar(10)",
        notNull: Boolean = false,
        default: String? = null,
        charset: String? = null,
        collation: String? = null,
    ) = ColumnDef(name, type, notNull, default, null, null, collation, null, charset)

    private fun table(
        columns: List<ColumnDef>,
        name: String = "t",
        indexes: List<IndexDef> = emptyList(),
        unsupported: List<String> = emptyList(),
        engine: String? = "InnoDB",
        charset: String? = "utf8mb4",
        collation: String? = "utf8mb4_unicode_ci",
        options: String? = null,
        comment: String? = null,
        foreignKeys: List<ForeignKey> = emptyList(),
    ) = TableDef(
        "app", name, null, comment, false, columns, null, emptyList(), emptyList(), foreignKeys, indexes, unsupported,
        engine, charset, collation, options,
    )

    private fun index(
        vararg parts: IndexPart,
        name: String = "ix",
        unique: Boolean = false,
        kind: String? = null,
        method: String? = "BTREE",
        visible: Boolean = true,
        comment: String? = null,
    ) = IndexDef(name, "", unique, kind, method, parts.toList(), visible, comment)

    private fun col(name: String, length: Int? = null, descending: Boolean = false) =
        IndexPart(name, null, length, descending)

    private fun clean(t: TableDef) = MysqlDdlRenderer.table(t, DdlStyle.CLEAN)

    private fun full(t: TableDef) = MysqlDdlRenderer.table(t, DdlStyle.FULL)

    @Test
    fun `identifiers are quoted only where needed in the clean style`() {
        val t = table(listOf(column("order"), column("plain"), column("odd name")), name = "key")
        assertTrue("CREATE TABLE app.`key` (" in clean(t), clean(t))
        assertTrue("    `order` varchar(10)," in clean(t))
        assertTrue("    plain varchar(10)," in clean(t))
        assertTrue("    `odd name` varchar(10)" in clean(t))
        assertTrue("CREATE TABLE `app`.`key` (" in full(t), full(t))
        assertTrue("    `plain` varchar(10) NULL DEFAULT NULL," in full(t), full(t))
    }

    @Test
    fun `a column character set equal to the table's is omitted in the clean style only`() {
        val same = column("a", charset = "utf8mb4", collation = "utf8mb4_unicode_ci")
        val other = column("b", charset = "latin1", collation = "latin1_bin")
        val t = table(listOf(same, other))
        assertTrue("    a varchar(10)," in clean(t), clean(t))
        assertTrue("    b varchar(10) CHARACTER SET latin1 COLLATE latin1_bin" in clean(t), clean(t))
        assertTrue("`a` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL," in full(t), full(t))
    }

    @Test
    fun `null and default null are written by the full style only, except NULL on a timestamp`() {
        val t = table(listOf(column("a", "int"), column("b", "timestamp"), column("c", "int", notNull = true)))
        assertTrue("    a int,\n    b timestamp NULL,\n    c int NOT NULL\n" in clean(t), clean(t))
        assertTrue("`a` int NULL DEFAULT NULL,\n    `b` timestamp NULL DEFAULT NULL,\n    `c` int NOT NULL\n" in full(t), full(t))
    }

    @Test
    fun `clause order inside a column`() {
        val c = ColumnDef(
            "n", "varchar(10)", true, "'x'", null, null, "latin1_bin", "A \\ 'quoted' comment",
            charset = "latin1", autoIncrement = true, onUpdate = "CURRENT_TIMESTAMP", invisible = true,
        )
        assertTrue(
            "    n varchar(10) CHARACTER SET latin1 COLLATE latin1_bin NOT NULL DEFAULT 'x' ON UPDATE CURRENT_TIMESTAMP " +
                "INVISIBLE AUTO_INCREMENT COMMENT 'A \\\\ ''quoted'' comment'\n" in clean(table(listOf(c))),
            clean(table(listOf(c))),
        )
    }

    @Test
    fun `a generated column is wrapped once and has no default`() {
        val wrapped = ColumnDef("g", "int", false, null, null, Generated("(`a` * 2)", stored = false), null, null)
        val bare = ColumnDef("h", "int", true, null, null, Generated("`a` * 2", stored = true), null, null)
        val tricky = ColumnDef("i", "int", false, null, null, Generated("(`a(`) + (1)", stored = true), null, null)
        val text = clean(table(listOf(wrapped, bare, tricky)))
        assertTrue("    g int GENERATED ALWAYS AS (`a` * 2) VIRTUAL," in text, text)
        assertTrue("    h int GENERATED ALWAYS AS (`a` * 2) STORED NOT NULL," in text, text)
        assertTrue("    i int GENERATED ALWAYS AS ((`a(`) + (1)) STORED\n" in text, text)
        assertFalse("DEFAULT NULL" in full(table(listOf(wrapped))), full(table(listOf(wrapped))))
    }

    @Test
    fun `table options, keys and checks`() {
        val t = table(
            listOf(column("a", "int", notNull = true), column("b", "int")),
            options = "row_format=DYNAMIC",
            comment = "It's",
        ).copy(
            primaryKey = KeyConstraint("PRIMARY", listOf("a"), false, false),
            uniques = listOf(KeyConstraint("uq_b", listOf("b", "a"), false, false)),
            checks = listOf(CheckConstraint("chk", "`a` > 0")),
        )
        assertEquals(
            "CREATE TABLE app.t (\n    a int NOT NULL,\n    b int,\n    PRIMARY KEY (a),\n    UNIQUE KEY uq_b (b, a),\n" +
                "    CONSTRAINT chk CHECK (`a` > 0)\n" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci row_format=DYNAMIC COMMENT='It''s';\n",
            clean(t),
        )
        val bare = table(listOf(column("a", "int")), engine = null, charset = null, collation = null)
        assertTrue(clean(bare).endsWith("\n);\n"), clean(bare))
    }

    @Test
    fun `check enforcement`() {
        val t = table(listOf(column("a", "int"))).copy(
            checks = listOf(
                CheckConstraint("chk_on", "`a` > 0"),
                CheckConstraint("chk_off", "`a` < 9", enforced = false),
            ),
        )
        val clean = clean(t)
        assertTrue("    CONSTRAINT chk_on CHECK (`a` > 0),\n" in clean, clean)
        assertTrue("    CONSTRAINT chk_off CHECK (`a` < 9) NOT ENFORCED\n" in clean, clean)
        val full = full(t)
        assertTrue("CHECK (`a` > 0) ENFORCED," in full, full)
        assertTrue("CHECK (`a` < 9) NOT ENFORCED\n" in full, full)
    }

    @Test
    fun `index parts, methods, comments and visibility`() {
        val t = table(
            listOf(column("a"), column("b")),
            indexes = listOf(
                index(col("a"), col("b", descending = true), name = "i1"),
                index(col("a", length = 4), name = "i2", method = "HASH", comment = "c", visible = false),
                index(IndexPart(null, "lower(`a`)", null, false), IndexPart(null, "upper(`b`)", null, true), name = "i3"),
                index(col("a"), name = "i4", unique = true, method = "HASH"),
                index(col("a"), name = "i5", unique = true, visible = false, comment = "u"),
                index(col("a"), name = "i6", kind = "FULLTEXT", method = null),
                index(col("a"), name = "i7", kind = "SPATIAL", method = null),
            ),
        )
        val text = clean(t)
        assertTrue("    KEY i1 (a, b DESC)," in text, text)
        assertTrue("    KEY i2 (a(4)) USING HASH COMMENT 'c' INVISIBLE," in text, text)
        assertTrue("    KEY i3 ((lower(`a`)), (upper(`b`)) DESC)," in text, text)
        assertTrue("    UNIQUE KEY i4 (a) USING HASH," in text, text)
        assertTrue("    UNIQUE KEY i5 (a) COMMENT 'u' INVISIBLE," in text, text)
        assertTrue("    FULLTEXT KEY i6 (a)," in text, text)
        assertTrue("    SPATIAL KEY i7 (a)\n" in text, text)

        val fullText = full(t)
        assertTrue("    KEY `i1` (`a` ASC, `b` DESC) USING BTREE," in fullText, fullText)
        assertTrue("    KEY `i2` (`a`(4)) USING HASH COMMENT 'c' INVISIBLE," in fullText, fullText)
        assertTrue("    KEY `i3` ((lower(`a`)) ASC, (upper(`b`)) DESC) USING BTREE," in fullText, fullText)
        assertTrue("    UNIQUE KEY `i4` (`a`) USING HASH," in fullText, fullText)
        assertTrue("    FULLTEXT KEY `i6` (`a`)," in fullText, fullText)
        assertTrue("    SPATIAL KEY `i7` (`a`)\n" in fullText, fullText)
    }

    @Test
    fun `the default index method is HASH on a MEMORY table only`() {
        val columns = listOf(column("a", "int", notNull = true))
        val hash = index(col("a"), name = "ih", method = "HASH")
        val btree = index(col("a"), name = "ib", method = "BTREE")
        val uniqueBtree = index(col("a"), name = "ub", method = "BTREE", unique = true)

        val innodb = clean(table(columns, indexes = listOf(hash)))
        assertTrue("    KEY ih (a) USING HASH\n" in innodb, innodb)

        val memoryHash = clean(table(columns, engine = "MEMORY", indexes = listOf(hash)))
        assertTrue("    KEY ih (a)\n" in memoryHash, memoryHash)

        val memoryBtree = clean(table(columns, engine = "memory", indexes = listOf(btree, uniqueBtree)))
        assertTrue("    KEY ib (a) USING BTREE," in memoryBtree, memoryBtree)
        assertTrue("    UNIQUE KEY ub (a) USING BTREE\n" in memoryBtree, memoryBtree)

        val innodbBtree = clean(table(columns, indexes = listOf(btree)))
        assertTrue("    KEY ib (a)\n" in innodbBtree, innodbBtree)
    }

    @Test
    fun `keys without index detail and keys with it`() {
        val columns = listOf(column("a", "int", notNull = true), column("b", "int", notNull = true))
        val plainKeys = table(columns).copy(
            primaryKey = KeyConstraint("PRIMARY", listOf("a"), false, false),
            uniques = listOf(KeyConstraint("uq", listOf("a", "b"), false, false)),
        )
        val cleanText = clean(plainKeys)
        assertTrue("    PRIMARY KEY (a),\n    UNIQUE KEY uq (a, b)\n" in cleanText, cleanText)
        val fullText = full(plainKeys)
        assertTrue("    PRIMARY KEY (`a` ASC) USING BTREE,\n" in fullText, fullText)
        assertTrue("    UNIQUE KEY `uq` (`a` ASC, `b` ASC) USING BTREE\n" in fullText, fullText)

        val memory = plainKeys.copy(engine = "MEMORY")
        assertTrue("    PRIMARY KEY (a) USING BTREE,\n    UNIQUE KEY uq (a, b) USING BTREE\n" in clean(memory), clean(memory))

        val detailed = table(columns).copy(
            primaryKey = KeyConstraint(
                "PRIMARY", listOf("a"), false, false,
                index(col("a", length = 4), name = "PRIMARY", unique = true, comment = "pkc"),
            ),
        )
        assertTrue("    PRIMARY KEY (a(4)) COMMENT 'pkc'\n" in clean(detailed), clean(detailed))
        assertTrue("    PRIMARY KEY (`a`(4) ASC) USING BTREE COMMENT 'pkc'\n" in full(detailed), full(detailed))

        val descending = table(columns).copy(
            primaryKey = KeyConstraint(
                "PRIMARY", listOf("a"), false, false,
                index(col("a", descending = true), name = "PRIMARY", unique = true),
            ),
        )
        assertTrue("    PRIMARY KEY (a DESC)\n" in clean(descending), clean(descending))
        assertTrue("    PRIMARY KEY (`a` DESC) USING BTREE\n" in full(descending), full(descending))

        val hashed = table(columns).copy(
            primaryKey = KeyConstraint(
                "PRIMARY", listOf("a"), false, false,
                index(col("a"), name = "PRIMARY", unique = true, method = "HASH"),
            ),
        )
        assertTrue("    PRIMARY KEY (a) USING HASH\n" in clean(hashed), clean(hashed))
        assertTrue("    PRIMARY KEY (a)\n" in clean(hashed.copy(engine = "MEMORY")), clean(hashed.copy(engine = "MEMORY")))
        assertTrue("    PRIMARY KEY (`a`) USING HASH\n" in full(hashed.copy(engine = "MEMORY")), full(hashed.copy(engine = "MEMORY")))
    }

    @Test
    fun `an index without key parts is rejected`() {
        val t = table(listOf(column("a")), indexes = listOf(IndexDef("ix", "CREATE INDEX ix ON t (a)")))
        assertThrows(IllegalArgumentException::class.java) { clean(t) }
    }

    @Test
    fun `foreign keys are rendered after the table with their actions in both styles`() {
        val fk = ForeignKey("fk", listOf("a", "b"), "app", "p", listOf("x", "y"), "SET NULL", "NO ACTION", false, false)
        val t = table(listOf(column("a"), column("b")), foreignKeys = listOf(fk))
        assertEquals(
            "ALTER TABLE app.t\n    ADD CONSTRAINT fk FOREIGN KEY (a, b) REFERENCES app.p (x, y) " +
                "ON UPDATE SET NULL ON DELETE NO ACTION;\n",
            clean(t).substringAfter(";\n"),
        )
        assertTrue(
            "ALTER TABLE `app`.`t`\n    ADD CONSTRAINT `fk` FOREIGN KEY (`a`, `b`) REFERENCES `app`.`p` (`x`, `y`) " +
                "ON UPDATE SET NULL ON DELETE NO ACTION;\n" in full(t),
        )
    }

    @Test
    fun `unsupported labels are rendered as leading comment lines`() {
        val text = clean(table(listOf(column("a")), unsupported = listOf("partitioned table", "triggers")))
        assertTrue(text.startsWith("-- not rendered: partitioned table\n-- not rendered: triggers\nCREATE TABLE app.t ("), text)
    }

    @Test
    fun `views`() {
        val plain = ViewDef("app", "v", null, null, "select 1 AS `x`;", null, "DEFINER")
        assertEquals("CREATE VIEW app.v AS\nselect 1 AS `x`;\n", MysqlDdlRenderer.view(plain, DdlStyle.CLEAN))
        assertEquals(
            "CREATE SQL SECURITY DEFINER VIEW `app`.`v` AS\nselect 1 AS `x`;\n",
            MysqlDdlRenderer.view(plain, DdlStyle.FULL),
        )
        val checked = plain.copy(checkOption = "LOCAL", security = "INVOKER")
        assertEquals(
            "CREATE SQL SECURITY INVOKER VIEW app.v AS\nselect 1 AS `x`\nWITH LOCAL CHECK OPTION;\n",
            MysqlDdlRenderer.view(checked, DdlStyle.CLEAN),
        )
        assertEquals(
            "CREATE VIEW app.v AS\nselect 1 AS `x`\nWITH CASCADED CHECK OPTION;\n",
            MysqlDdlRenderer.view(plain.copy(checkOption = "CASCADED", security = null), DdlStyle.CLEAN),
        )
    }

    @Test
    fun `a script holds tables, then foreign keys, then views`() {
        val fk = ForeignKey("fk", listOf("a"), "app", "p", listOf("a"), "NO ACTION", "NO ACTION", false, false)
        val model = SchemaModel(
            listOf(
                SchemaDef(
                    "app", null, null,
                    tables = listOf(table(listOf(column("a")), name = "c", foreignKeys = listOf(fk)), table(listOf(column("a")), name = "p")),
                    views = listOf(ViewDef("app", "v", null, null, "select 1", null, "DEFINER")),
                    sequences = emptyList(),
                ),
            ),
        )
        val script = MysqlDdlRenderer.schema(model, DdlStyle.CLEAN)
        val firstTable = script.indexOf("CREATE TABLE app.c")
        val secondTable = script.indexOf("CREATE TABLE app.p")
        val foreignKey = script.indexOf("ALTER TABLE app.c")
        val view = script.indexOf("CREATE VIEW app.v")
        assertTrue(firstTable in 0 until secondTable && secondTable < foreignKey && foreignKey < view, script)
        assertTrue(script.endsWith(";\n"))
        assertEquals("", MysqlDdlRenderer.schema(SchemaModel(emptyList()), DdlStyle.CLEAN))
    }
}
