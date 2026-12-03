package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.Version
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.Generated
import dev.rowcrane.engine.core.model.IndexDef
import dev.rowcrane.engine.core.model.IndexPart
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.TableDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class MysqlIntrospectorTest {

    companion object {
        private const val BASIC = "/fixtures/mysql/basic.sql"
        private const val MYSQL8 = "/fixtures/mysql/mysql8.sql"

        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        @JvmStatic
        fun images8(): List<String> = MysqlServers.images.filter { !it.startsWith("mysql:5.7") }

        @JvmStatic
        fun images57(): List<String> = MysqlServers.images.filter { it.startsWith("mysql:5.7") }
    }

    private fun model(image: String, vararg fixtures: String): Pair<String, SchemaModel> =
        MysqlServers.freshDatabase(image, *fixtures).use { session ->
            val database = session.target.database!!
            database to MysqlIntrospector(session).introspect(setOf(database))
        }

    private fun SchemaModel.table(name: String): TableDef = schemas.single().tables.single { it.name == name }

    private fun TableDef.column(name: String): ColumnDef = columns.single { it.name == name }

    private fun TableDef.index(name: String): IndexDef = indexes.single { it.name == name }

    @ParameterizedTest
    @MethodSource("images")
    fun `lists the database, its tables and views`(image: String) {
        val (database, model) = model(image, BASIC)
        assertEquals(listOf(database), model.schemas.map { it.name })
        assertNull(model.schemas.single().owner)
        assertNull(model.schemas.single().comment)
        assertEquals(listOf("1e5", "accounts", "counters", "orders", "sessions", "slugs"), model.schemas.single().tables.map { it.name })
        assertEquals(listOf("active_accounts"), model.schemas.single().views.map { it.name })
        assertTrue(model.schemas.single().sequences.isEmpty())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an empty scope and an unknown database give an empty model`(image: String) {
        MysqlServers.freshDatabase(image, BASIC).use { session ->
            assertTrue(MysqlIntrospector(session).introspect(emptySet()).schemas.isEmpty())
            assertTrue(MysqlIntrospector(session).introspect(setOf("no_such_database")).schemas.isEmpty())
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `table attributes`(image: String) {
        val (_, model) = model(image, BASIC)
        val accounts = model.table("accounts")
        assertEquals("InnoDB", accounts.engine)
        assertEquals("utf8mb4", accounts.charset)
        assertEquals("utf8mb4_unicode_ci", accounts.collation)
        assertEquals("Customer accounts", accounts.comment)
        assertNull(accounts.options)
        assertNull(model.table("counters").comment)
        assertEquals("row_format=DYNAMIC", model.table("orders").options)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `auto increment, types and nullability`(image: String) {
        val (_, model) = model(image, BASIC)
        val accounts = model.table("accounts")
        assertTrue(accounts.column("id").autoIncrement)
        assertTrue(accounts.column("id").notNull)
        assertFalse(accounts.column("name").autoIncrement)
        assertFalse(accounts.column("label").notNull)
        assertEquals("decimal(10,2)", accounts.column("balance").type)
        assertEquals("enum('new','active')", accounts.column("status").type)
        assertEquals("set('a','b')", accounts.column("tags").type)
        assertEquals("json", accounts.column("profile").type)
        assertEquals("Display name", accounts.column("name").comment)
        assertNull(accounts.column("email").comment)
    }

    @ParameterizedTest
    @MethodSource("images57")
    fun `column types on 5-7 carry display widths`(image: String) {
        val (_, model) = model(image, BASIC)
        assertEquals("int(10) unsigned", model.table("accounts").column("id").type)
        assertEquals("tinyint(1)", model.table("accounts").column("active").type)
    }

    @ParameterizedTest
    @MethodSource("images8")
    fun `column types on 8 carry no integer display width`(image: String) {
        val (_, model) = model(image, BASIC)
        assertEquals("int unsigned", model.table("accounts").column("id").type)
        assertEquals("tinyint(1)", model.table("accounts").column("active").type)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `defaults are SQL text`(image: String) {
        val (_, model) = model(image, BASIC)
        val accounts = model.table("accounts")
        // The function and the string literal look the same in the 5.7 catalog; the column type tells them apart.
        assertEquals("CURRENT_TIMESTAMP", accounts.column("created_at").default)
        assertEquals("CURRENT_TIMESTAMP(3)", accounts.column("seen_at").default)
        assertEquals("'CURRENT_TIMESTAMP'", accounts.column("label").default)
        assertEquals("'it''s'", accounts.column("quoted").default)
        assertEquals("'new'", accounts.column("status").default)
        assertEquals("'0.00'", accounts.column("balance").default)
        assertEquals("'1'", accounts.column("active").default)
        assertNull(accounts.column("tags").default)
        assertNull(accounts.column("profile").default)
        assertNull(accounts.column("name").default)
        assertNull(accounts.column("balance_x2").default)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `on update`(image: String) {
        val (_, model) = model(image, BASIC)
        val accounts = model.table("accounts")
        assertEquals("CURRENT_TIMESTAMP", accounts.column("created_at").onUpdate)
        assertNull(accounts.column("seen_at").onUpdate)
        assertNull(accounts.column("label").onUpdate)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `generated columns`(image: String) {
        val (_, model) = model(image, BASIC)
        val accounts = model.table("accounts")
        assertEquals(Generated("(`balance` * 2)", stored = false), accounts.column("balance_x2").generated)
        assertEquals(Generated("(`balance` * 3)", stored = true), accounts.column("balance_x3").generated)
        assertNull(accounts.column("balance").generated)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `character set and collation per column`(image: String) {
        val (_, model) = model(image, BASIC)
        val accounts = model.table("accounts")
        assertEquals("latin1", accounts.column("email").charset)
        assertEquals("latin1_bin", accounts.column("email").collation)
        // A column in the table's default collation keeps the server-reported values.
        assertEquals("utf8mb4", accounts.column("name").charset)
        assertEquals("utf8mb4_unicode_ci", accounts.column("name").collation)
        assertEquals("utf8mb4_unicode_ci", accounts.column("status").collation)
        assertNull(accounts.column("id").charset)
        assertNull(accounts.column("id").collation)
        assertNull(accounts.column("balance").collation)
        assertNull(accounts.column("created_at").charset)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `primary key and unique keys`(image: String) {
        val (_, model) = model(image, BASIC)
        val accounts = model.table("accounts")
        assertEquals(KeyConstraint("PRIMARY", listOf("id"), deferrable = false, initiallyDeferred = false), accounts.primaryKey)
        assertEquals(
            listOf(KeyConstraint("uq_accounts_email", listOf("email"), deferrable = false, initiallyDeferred = false)),
            accounts.uniques,
        )

        // MEMORY: the primary key is HASH, so the full index is kept; a BTREE unique key stays a plain key.
        val sessions = model.table("sessions")
        val sessionsPrimary = sessions.primaryKey!!
        assertEquals(listOf("id"), sessionsPrimary.columns)
        assertEquals("HASH", sessionsPrimary.index!!.method)
        assertEquals(
            listOf(KeyConstraint("uq_sessions_token", listOf("token"), deferrable = false, initiallyDeferred = false)),
            sessions.uniques,
        )
        assertEquals(listOf("ix_sessions_seen", "ix_sessions_user"), sessions.indexes.map { it.name })
        assertEquals("BTREE", sessions.index("ix_sessions_seen").method)
        assertEquals("HASH", sessions.index("ix_sessions_user").method)

        // A prefix length and a comment on the primary key, and a prefix on a unique key.
        val slugs = model.table("slugs")
        assertEquals(listOf("slug"), slugs.primaryKey!!.columns)
        assertEquals(listOf(IndexPart("slug", null, 10, false)), slugs.primaryKey!!.index!!.parts)
        assertEquals("short prefix", slugs.primaryKey!!.index!!.comment)
        assertTrue(slugs.uniques.isEmpty())
        assertEquals(listOf("uq_slugs_code"), slugs.indexes.map { it.name })
    }

    @ParameterizedTest
    @MethodSource("images8")
    fun `a descending primary key keeps its index`(image: String) {
        val (_, model) = model(image, BASIC, MYSQL8)
        val ranks = model.table("ranks")
        assertEquals(listOf("id"), ranks.primaryKey!!.columns)
        assertEquals(listOf(IndexPart("id", null, null, true)), ranks.primaryKey!!.index!!.parts)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `indexes`(image: String) {
        val (_, model) = model(image, BASIC)
        val accounts = model.table("accounts")
        assertEquals(
            listOf("ft_accounts_name", "ix_accounts_name_prefix", "ix_accounts_status_balance"),
            accounts.indexes.map { it.name },
        )

        val composite = accounts.index("ix_accounts_status_balance")
        assertEquals(
            listOf(IndexPart("status", null, null, false), IndexPart("balance", null, null, false)),
            composite.parts,
        )
        assertEquals("BTREE", composite.method)
        assertNull(composite.kind)
        assertFalse(composite.unique)
        assertTrue(composite.visible)
        assertEquals("by status", composite.comment)

        val prefix = accounts.index("ix_accounts_name_prefix")
        assertEquals(listOf(IndexPart("name", null, 10, false)), prefix.parts)
        assertNull(prefix.comment)

        val fulltext = accounts.index("ft_accounts_name")
        assertEquals("FULLTEXT", fulltext.kind)
        assertNull(fulltext.method)
        assertEquals(listOf(IndexPart("name", null, null, false)), fulltext.parts)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `foreign key actions`(image: String) {
        val (database, model) = model(image, BASIC)
        val orders = model.table("orders")
        assertEquals(listOf("fk_orders_account", "fk_orders_referrer"), orders.foreignKeys.map { it.name })
        val cascade = orders.foreignKeys.single { it.name == "fk_orders_account" }
        assertEquals(listOf("account_id"), cascade.columns)
        assertEquals(database, cascade.refSchema)
        assertEquals("accounts", cascade.refTable)
        assertEquals(listOf("id"), cascade.refColumns)
        assertEquals("CASCADE", cascade.onDelete)
        val setNull = orders.foreignKeys.single { it.name == "fk_orders_referrer" }
        assertEquals("SET NULL", setNull.onUpdate)
        assertEquals(if (image.startsWith("mysql:5.7")) "RESTRICT" else "NO ACTION", setNull.onDelete)
        assertFalse(setNull.deferrable)
        assertTrue(model.table("accounts").foreignKeys.isEmpty())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `view check option`(image: String) {
        val (database, model) = model(image, BASIC)
        val view = model.schemas.single().views.single()
        assertEquals("CASCADED", view.checkOption)
        assertEquals("DEFINER", view.security)
        assertTrue(view.query.contains("`$database`.`accounts`"), view.query)
        assertNull(view.owner)
        assertNull(view.comment)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table with a trigger is labelled unsupported`(image: String) {
        val (_, model) = model(image, BASIC)
        assertEquals(listOf("triggers"), model.table("counters").unsupported)
        assertTrue(model.table("accounts").unsupported.isEmpty())
        assertTrue(model.table("orders").unsupported.isEmpty())
    }

    @ParameterizedTest
    @MethodSource("images57")
    fun `5-7 records no check constraint`(image: String) {
        MysqlServers.freshDatabaseFromScripts(image, "CREATE TABLE p (amount decimal(10,2) CHECK (amount >= 0));").use { session ->
            val database = session.target.database!!
            val table = MysqlIntrospector(session).introspect(setOf(database)).schemas.single().tables.single()
            assertTrue(table.checks.isEmpty())
        }
    }

    @ParameterizedTest
    @MethodSource("images8")
    fun `check constraint`(image: String) {
        val (_, model) = model(image, MYSQL8)
        val checks = model.table("products").checks
        assertEquals(2, checks.size)
        val enforced = checks.single { it.name == "products_price_chk" }
        assertEquals("`price` >= 0", enforced.expression)
        assertTrue(enforced.enforced)
        val notEnforced = checks.single { it.name == "products_price_cap_chk" }
        assertEquals("`price` < 1000000", notEnforced.expression)
        assertFalse(notEnforced.enforced)
        assertTrue(model.table("products").unsupported.isEmpty())
    }

    @ParameterizedTest
    @MethodSource("images8")
    fun `index parts on 8`(image: String) {
        val (_, model) = model(image, MYSQL8)
        val products = model.table("products")

        assertEquals(listOf(IndexPart("price", null, null, true)), products.index("ix_products_price_desc").parts)
        assertTrue(products.index("ix_products_price_desc").visible)

        val functional = products.index("ix_products_email_lower").parts.single()
        assertNull(functional.column)
        assertEquals("lower(`email`)", functional.expression)
        assertNull(functional.length)

        val invisible = products.index("ix_products_hidden")
        assertFalse(invisible.visible)
        assertEquals(listOf("price", "email"), invisible.parts.map { it.column })
    }

    @ParameterizedTest
    @MethodSource("images8")
    fun `invisible column and expression default`(image: String) {
        val (_, model) = model(image, MYSQL8)
        val products = model.table("products")
        assertTrue(products.column("hidden_note").invisible)
        assertFalse(products.column("price").invisible)
        assertEquals("(uuid())", products.column("token").default)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `expressions with quotes, backslashes and newlines recreate the same model`(image: String) {
        MysqlServers.freshDatabaseFromScripts(image).use { source ->
            MysqlServers.freshDatabaseFromScripts(image).use { copy ->
                val sourceDb = source.target.database!!
                val copyDb = copy.target.database!!
                val version = source.serverVersion
                val text = """'it\'s\\y\nz'"""
                val items = arrayListOf(
                    "id int NOT NULL",
                    "a varchar(50) NOT NULL DEFAULT 'x'",
                    "g varchar(200) GENERATED ALWAYS AS (concat(`a`, $text)) VIRTUAL",
                    "lit varchar(20) DEFAULT 'it''s'",
                )
                if (MysqlCatalogRules.expressionDefaults(version)) items.add("d varchar(100) DEFAULT (concat('p', $text))")
                if (version >= Version(8, 0, 16)) items.add("CONSTRAINT c_chk CHECK (`a` <> $text)")
                if (version >= Version(8, 0, 13)) items.add("KEY fx ((concat(`a`, $text)))")
                MysqlServers.rawConnection(image).use { admin ->
                    admin.createStatement().use {
                        it.execute("CREATE TABLE `$sourceDb`.t (${items.joinToString(", ")}) DEFAULT CHARSET=utf8mb4")
                    }
                    val first = MysqlIntrospector(source).introspect(setOf(sourceDb)).table("t")
                    assertEquals("'it''s'", first.column("lit").default)
                    val sql = MysqlDdlRenderer.table(first.copy(schema = copyDb), DdlStyle.CLEAN)
                    admin.createStatement().use { it.execute(sql) }
                    val second = MysqlIntrospector(copy).introspect(setOf(copyDb)).table("t")
                    assertEquals(first.copy(schema = copyDb), second)
                }
            }
        }
    }

    // Pure mapping rules, no server.

    @Test
    fun `catalog expressions lose one level of backslash escaping`() {
        assertEquals(
            """concat(`a`,_utf8mb4'it\'s\\y')""",
            MysqlCatalogRules.unescapeCatalogExpression("""concat(`a`,_utf8mb4\'it\\\'s\\\\y\')"""),
        )
        assertEquals("""a\nb""", MysqlCatalogRules.unescapeCatalogExpression("""a\\nb"""))
        assertEquals("CURRENT_TIMESTAMP", MysqlCatalogRules.unescapeCatalogExpression("CURRENT_TIMESTAMP"))
        assertEquals("""abc\""", MysqlCatalogRules.unescapeCatalogExpression("""abc\"""))
        assertEquals(
            """concat(_utf8mb4'p',_utf8mb4'it\'s\\y\nz')""",
            MysqlCatalogRules.unescapeCatalogExpression("""concat(_utf8mb4\'p\',_utf8mb4\'it\\\'s\\\\y\\nz\')"""),
        )
        assertEquals(
            """(`a` <> _utf8mb4'it\'s\\y\nz')""",
            MysqlCatalogRules.unescapeCatalogExpression("""(`a` <> _utf8mb4\'it\\\'s\\\\y\\nz\')"""),
        )
    }

    @Test
    fun `explicit default expressions exist from 8-0-13`() {
        assertFalse(MysqlCatalogRules.expressionDefaults(Version(5, 7, 44)))
        assertFalse(MysqlCatalogRules.expressionDefaults(Version(8, 0, 12)))
        assertTrue(MysqlCatalogRules.expressionDefaults(Version(8, 0, 13)))
        assertTrue(MysqlCatalogRules.expressionDefaults(Version(8, 4, 13)))
    }

    @Test
    fun `default is null when the catalog default is null`() {
        assertNull(MysqlCatalogRules.columnDefault(null, "", "int", expressionDefaults = true))
        assertNull(MysqlCatalogRules.columnDefault(null, "", "int", expressionDefaults = false))
    }

    @Test
    fun `default on 8 treats DEFAULT_GENERATED as an expression`() {
        assertEquals("CURRENT_TIMESTAMP", MysqlCatalogRules.columnDefault("CURRENT_TIMESTAMP", "DEFAULT_GENERATED", "timestamp", true))
        assertEquals("CURRENT_TIMESTAMP(6)", MysqlCatalogRules.columnDefault("CURRENT_TIMESTAMP(6)", "DEFAULT_GENERATED", "datetime", true))
        assertEquals("(uuid())", MysqlCatalogRules.columnDefault("uuid()", "DEFAULT_GENERATED", "varchar", true))
        assertEquals(
            "(uuid())",
            MysqlCatalogRules.columnDefault("uuid()", "DEFAULT_GENERATED INVISIBLE", "varchar", true),
        )
    }

    @Test
    fun `default on 8 without DEFAULT_GENERATED is a literal`() {
        assertEquals("'CURRENT_TIMESTAMP'", MysqlCatalogRules.columnDefault("CURRENT_TIMESTAMP", "", "varchar", true))
        assertEquals("'x'", MysqlCatalogRules.columnDefault("x", "", "varchar", true))
        assertEquals("'0'", MysqlCatalogRules.columnDefault("0", "", "int", true))
    }

    @Test
    fun `default on 5-7 is a function only for timestamp and datetime columns`() {
        assertEquals("CURRENT_TIMESTAMP", MysqlCatalogRules.columnDefault("CURRENT_TIMESTAMP", "", "timestamp", false))
        assertEquals("CURRENT_TIMESTAMP(3)", MysqlCatalogRules.columnDefault("CURRENT_TIMESTAMP(3)", "", "datetime", false))
        assertEquals("'CURRENT_TIMESTAMP'", MysqlCatalogRules.columnDefault("CURRENT_TIMESTAMP", "", "varchar", false))
        assertEquals("'CURRENT_TIMESTAMP'", MysqlCatalogRules.columnDefault("CURRENT_TIMESTAMP", "", "date", false))
    }

    @Test
    fun `default literals are quoted`() {
        assertEquals("'it''s'", MysqlCatalogRules.columnDefault("it's", "", "varchar", false))
        assertEquals("'a\\\\b'", MysqlCatalogRules.columnDefault("a\\b", "", "varchar", true))
        assertEquals("''", MysqlCatalogRules.columnDefault("", "", "varchar", true))
    }

    @Test
    fun `on update comes from EXTRA`() {
        assertEquals("CURRENT_TIMESTAMP", MysqlCatalogRules.onUpdate("on update CURRENT_TIMESTAMP"))
        assertEquals("CURRENT_TIMESTAMP(3)", MysqlCatalogRules.onUpdate("DEFAULT_GENERATED on update CURRENT_TIMESTAMP(3)"))
        assertNull(MysqlCatalogRules.onUpdate("DEFAULT_GENERATED"))
        assertNull(MysqlCatalogRules.onUpdate(""))
    }

    @Test
    fun `auto increment and invisible come from EXTRA`() {
        assertTrue(MysqlCatalogRules.autoIncrement("auto_increment"))
        assertFalse(MysqlCatalogRules.autoIncrement("VIRTUAL GENERATED"))
        assertTrue(MysqlCatalogRules.invisible("INVISIBLE"))
        assertTrue(MysqlCatalogRules.invisible("DEFAULT_GENERATED INVISIBLE"))
        assertFalse(MysqlCatalogRules.invisible("auto_increment"))
    }

    @Test
    fun `generated kind comes from EXTRA`() {
        assertEquals(Generated("(`n` * 2)", stored = false), MysqlCatalogRules.generated("VIRTUAL GENERATED", "(`n` * 2)"))
        assertEquals(Generated("(`n` * 2)", stored = true), MysqlCatalogRules.generated("STORED GENERATED", "(`n` * 2)"))
        assertNull(MysqlCatalogRules.generated("auto_increment", ""))
        assertNull(MysqlCatalogRules.generated("", null))
    }

    @Test
    fun `not null comes from IS_NULLABLE`() {
        assertTrue(MysqlCatalogRules.notNull("NO"))
        assertFalse(MysqlCatalogRules.notNull("YES"))
    }

    @Test
    fun `empty strings become null`() {
        assertNull(MysqlCatalogRules.nullIfEmpty(""))
        assertNull(MysqlCatalogRules.nullIfEmpty(null))
        assertEquals("c", MysqlCatalogRules.nullIfEmpty("c"))
    }

    @Test
    fun `index kind and method`() {
        assertNull(MysqlCatalogRules.indexKind("BTREE"))
        assertNull(MysqlCatalogRules.indexKind("HASH"))
        assertEquals("FULLTEXT", MysqlCatalogRules.indexKind("FULLTEXT"))
        assertEquals("SPATIAL", MysqlCatalogRules.indexKind("SPATIAL"))
        assertEquals("BTREE", MysqlCatalogRules.indexMethod("BTREE"))
        assertEquals("HASH", MysqlCatalogRules.indexMethod("HASH"))
        assertNull(MysqlCatalogRules.indexMethod("FULLTEXT"))
        assertNull(MysqlCatalogRules.indexMethod("SPATIAL"))
    }

    private fun raw(
        name: String = "ix",
        unique: Boolean = true,
        type: String = "BTREE",
        visible: Boolean = true,
        comment: String? = "",
        parts: List<IndexPart>,
    ): RawIndex = RawIndex("s", "t", name, unique, type, visible, comment, parts.toMutableList())

    private val plain = IndexPart("a", null, null, false)

    @Test
    fun `index definition maps the raw index`() {
        val index = MysqlCatalogRules.indexDef(raw(unique = false, type = "FULLTEXT", comment = "", parts = listOf(plain)))
        assertEquals(IndexDef("ix", "", unique = false, kind = "FULLTEXT", method = null, parts = listOf(plain), visible = true, comment = null), index)
        assertEquals("c", MysqlCatalogRules.indexDef(raw(comment = "c", parts = listOf(plain))).comment)
    }

    @Test
    fun `a plain unique index is a unique key`() {
        val index = MysqlCatalogRules.indexDef(raw(parts = listOf(plain, IndexPart("b", null, null, false))))
        assertEquals(KeyConstraint("ix", listOf("a", "b"), deferrable = false, initiallyDeferred = false), MysqlCatalogRules.uniqueKey(index))
    }

    @Test
    fun `other unique indexes stay indexes`() {
        assertNull(MysqlCatalogRules.uniqueKey(MysqlCatalogRules.indexDef(raw(unique = false, parts = listOf(plain)))))
        assertNull(MysqlCatalogRules.uniqueKey(MysqlCatalogRules.indexDef(raw(parts = listOf(IndexPart("a", null, 5, false))))))
        assertNull(MysqlCatalogRules.uniqueKey(MysqlCatalogRules.indexDef(raw(parts = listOf(IndexPart("a", null, null, true))))))
        assertNull(MysqlCatalogRules.uniqueKey(MysqlCatalogRules.indexDef(raw(parts = listOf(IndexPart(null, "lower(`a`)", null, false))))))
        assertNull(MysqlCatalogRules.uniqueKey(MysqlCatalogRules.indexDef(raw(visible = false, parts = listOf(plain)))))
        assertNull(MysqlCatalogRules.uniqueKey(MysqlCatalogRules.indexDef(raw(comment = "c", parts = listOf(plain)))))
        assertNull(MysqlCatalogRules.uniqueKey(MysqlCatalogRules.indexDef(raw(type = "HASH", parts = listOf(plain)))))
    }

    @Test
    fun `a plain primary key has no index detail`() {
        val key = MysqlCatalogRules.primaryKey(raw(name = "PRIMARY", parts = listOf(plain, IndexPart("b", null, null, false))))
        assertEquals(KeyConstraint("PRIMARY", listOf("a", "b"), deferrable = false, initiallyDeferred = false), key)
        assertNull(key.index)
    }

    @Test
    fun `a primary key that columns cannot describe keeps its index`() {
        fun primary(type: String = "BTREE", comment: String? = "", parts: List<IndexPart> = listOf(plain)) =
            MysqlCatalogRules.primaryKey(raw(name = "PRIMARY", type = type, comment = comment, parts = parts))

        val prefix = primary(parts = listOf(IndexPart("a", null, 5, false), IndexPart("b", null, null, false)))
        assertEquals(listOf("a", "b"), prefix.columns)
        assertEquals(5, prefix.index!!.parts.first().length)

        val descending = primary(parts = listOf(IndexPart("a", null, null, true)))
        assertEquals(listOf("a"), descending.columns)
        assertTrue(descending.index!!.parts.single().descending)

        val commented = primary(comment = "pkc")
        assertEquals(listOf("a"), commented.columns)
        assertEquals("pkc", commented.index!!.comment)

        val hash = primary(type = "HASH")
        assertEquals(listOf("a"), hash.columns)
        assertEquals("HASH", hash.index!!.method)
    }

    @Test
    fun `check expression drops the catalog's outer parentheses`() {
        assertEquals("`amount` >= 0", MysqlCatalogRules.checkExpression("(`amount` >= 0)"))
        assertEquals("(`a` > 0) and (`b` > 0)", MysqlCatalogRules.checkExpression("((`a` > 0) and (`b` > 0))"))
        assertEquals("(`a` > 0) and (`b` > 0)", MysqlCatalogRules.checkExpression("(`a` > 0) and (`b` > 0)"))
        assertEquals("`a` <> ')'", MysqlCatalogRules.checkExpression("(`a` <> ')')"))
        assertEquals("`a` > 0", MysqlCatalogRules.checkExpression("`a` > 0"))
    }

    @Test
    fun `view check option NONE is null`() {
        assertNull(MysqlCatalogRules.checkOption("NONE"))
        assertEquals("CASCADED", MysqlCatalogRules.checkOption("CASCADED"))
        assertEquals("LOCAL", MysqlCatalogRules.checkOption("LOCAL"))
    }

    @Test
    fun `create options split into partitioned and the rest`() {
        assertTrue(MysqlCatalogRules.isPartitioned("partitioned"))
        assertTrue(MysqlCatalogRules.isPartitioned("row_format=DYNAMIC partitioned"))
        assertFalse(MysqlCatalogRules.isPartitioned("row_format=DYNAMIC"))
        assertFalse(MysqlCatalogRules.isPartitioned(""))
        assertNull(MysqlCatalogRules.tableOptions(""))
        assertNull(MysqlCatalogRules.tableOptions("partitioned"))
        assertEquals("row_format=DYNAMIC", MysqlCatalogRules.tableOptions("row_format=DYNAMIC partitioned"))
        assertEquals("row_format=DYNAMIC stats_persistent=1", MysqlCatalogRules.tableOptions("row_format=DYNAMIC stats_persistent=1"))
    }

    @Test
    fun `unsupported labels`() {
        assertEquals(emptyList<String>(), MysqlCatalogRules.unsupported("", false))
        assertEquals(listOf("partitioned table"), MysqlCatalogRules.unsupported("partitioned", false))
        assertEquals(listOf("triggers"), MysqlCatalogRules.unsupported("", true))
        assertEquals(listOf("partitioned table", "triggers"), MysqlCatalogRules.unsupported("row_format=DYNAMIC partitioned", true))
    }

    @Test
    fun `index part direction comes from the collation`() {
        assertTrue(MysqlCatalogRules.indexPart("a", "D", null, null).descending)
        assertFalse(MysqlCatalogRules.indexPart("a", "A", null, null).descending)
        assertFalse(MysqlCatalogRules.indexPart("a", null, null, null).descending)
    }

    @Test
    fun `index part expression counts only without a column`() {
        assertEquals(IndexPart(null, "lower(`a`)", null, false), MysqlCatalogRules.indexPart(null, "A", null, "lower(`a`)"))
        assertEquals(IndexPart("a", null, null, false), MysqlCatalogRules.indexPart("a", "A", null, "lower(`a`)"))
    }

    @Test
    fun `index part length comes from the sub part`() {
        assertEquals(IndexPart("a", null, 10, false), MysqlCatalogRules.indexPart("a", "A", 10, null))
        assertNull(MysqlCatalogRules.indexPart("a", "A", null, null).length)
    }

    @Test
    fun `primary key keeps the column order`() {
        val key = MysqlCatalogRules.primaryKey(
            raw(name = "PRIMARY", parts = listOf(IndexPart("b", null, null, false), IndexPart("a", null, null, false))),
        )
        assertEquals(KeyConstraint("PRIMARY", listOf("b", "a"), deferrable = false, initiallyDeferred = false), key)
    }

    @Test
    fun `index visibility`() {
        assertTrue(MysqlCatalogRules.visible("YES"))
        assertFalse(MysqlCatalogRules.visible("NO"))
        assertFalse(MysqlCatalogRules.visible(null))
    }
}
