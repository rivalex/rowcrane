package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.RowSink
import dev.rowcrane.engine.core.SqlValues
import dev.rowcrane.engine.core.model.ColumnRef
import dev.rowcrane.engine.core.model.SchemaDef
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.TableDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class PostgresIntrospectorTest {

    companion object {
        private const val PRELUDE = "/fixtures/postgres/basic-prelude.sql"
        private const val BASIC = "/fixtures/postgres/basic.sql"
        private const val PG18 = "/fixtures/postgres/pg18.sql"

        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        @JvmStatic
        fun images18(): List<String> = PostgresServers.images.filter { it.startsWith("postgres:18") }
    }

    private fun basicModel(image: String): SchemaModel =
        PostgresServers.freshDatabase(image, PRELUDE, BASIC).use { PostgresIntrospector(it).introspect() }

    private fun SchemaModel.schema(name: String): SchemaDef = schemas.single { it.name == name }

    private fun SchemaModel.table(schema: String, name: String): TableDef =
        schema(schema).tables.single { it.name == name }

    @ParameterizedTest
    @MethodSource("images")
    fun `lists user schemas and tables`(image: String) {
        val model = basicModel(image)
        assertEquals(listOf("Audit", "app", "public"), model.schemas.map { it.name })
        assertEquals(
            listOf("accounts", "events", "measurements", "order_items", "orders", "scratch"),
            model.schema("app").tables.map { it.name },
        )
        assertEquals(listOf("Log Entries"), model.schema("Audit").tables.map { it.name })
        assertEquals(listOf("EntryId", "Message"), model.table("Audit", "Log Entries").columns.map { it.name })
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a schema scope limits the model`(image: String) {
        PostgresServers.freshDatabase(image, PRELUDE, BASIC).use { session ->
            val model = PostgresIntrospector(session).introspect(setOf("Audit"))
            assertEquals(listOf("Audit"), model.schemas.map { it.name })
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `identity options are read from the identity sequence`(image: String) {
        val model = basicModel(image)
        val always = model.table("app", "accounts").columns.single { it.name == "id" }.identity
        assertNotNull(always)
        assertTrue(always!!.always)
        assertEquals("bigint", always.sequence.type)
        assertEquals(100, always.sequence.start)
        assertEquals(5, always.sequence.increment)
        assertEquals(10, always.sequence.min)
        assertEquals(100000, always.sequence.max)
        assertEquals(3, always.sequence.cache)
        assertTrue(always.sequence.cycle)
        assertNull(model.table("app", "accounts").columns.single { it.name == "id" }.default)

        val byDefault = model.table("app", "events").columns.single { it.name == "id" }.identity
        assertNotNull(byDefault)
        assertFalse(byDefault!!.always)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `serial sequence is owned and identity sequences are not listed`(image: String) {
        val model = basicModel(image)
        val orderNo = model.table("app", "orders").columns.single { it.name == "order_no" }
        assertNull(orderNo.identity)
        assertTrue(orderNo.default!!.startsWith("nextval("))
        assertEquals(listOf("orders_order_no_seq", "ticket_seq"), model.schema("app").sequences.map { it.name })
        val owned = model.schema("app").sequences.single { it.name == "orders_order_no_seq" }
        assertEquals(ColumnRef("app", "orders", "order_no"), owned.ownedBy)
        val standalone = model.schema("app").sequences.single { it.name == "ticket_seq" }
        assertNull(standalone.ownedBy)
        assertEquals(5, standalone.options.start)
        assertEquals(2, standalone.options.increment)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `stored generated column keeps its expression and defaults are read`(image: String) {
        val model = basicModel(image)
        val total = model.table("app", "orders").columns.single { it.name == "total" }
        assertTrue(total.generated!!.stored)
        assertEquals("(price * (qty)::numeric)", total.generated!!.expression)
        assertNull(total.default)
        val accounts = model.table("app", "accounts").columns.associateBy { it.name }
        assertEquals("0", accounts.getValue("score").default)
        assertEquals("now()", accounts.getValue("created_at").default)
        assertTrue(accounts.getValue("tag").default!!.startsWith("lower("))
        assertTrue(accounts.getValue("status").default!!.contains("'ok'"))
        assertTrue(accounts.getValue("email").notNull)
        assertFalse(accounts.getValue("score").notNull)
        assertTrue(accounts.getValue("status").type.contains("mood"))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `collation is reported only for the column that overrides it`(image: String) {
        val model = basicModel(image)
        val collated = model.schemas.flatMap { it.tables }.flatMap { t -> t.columns.map { t.name to it } }
            .filter { it.second.collation != null }
        assertEquals(listOf("accounts" to "code"), collated.map { it.first to it.second.name })
        assertEquals("C", collated.single().second.collation)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `keys checks and foreign keys are read`(image: String) {
        val model = basicModel(image)
        val accounts = model.table("app", "accounts")
        assertEquals(listOf("id"), accounts.primaryKey!!.columns)
        assertEquals(listOf("email"), accounts.uniques.single().columns)
        assertEquals("score >= 0 AND score <= 1000", accounts.checks.single().expression)
        assertEquals(listOf("order_no", "line_no"), model.table("app", "order_items").primaryKey!!.columns)

        val deferred = model.table("app", "orders").foreignKeys.single()
        assertEquals("CASCADE", deferred.onDelete)
        assertEquals("NO ACTION", deferred.onUpdate)
        assertTrue(deferred.deferrable)
        assertTrue(deferred.initiallyDeferred)
        assertEquals("app", deferred.refSchema)
        assertEquals("accounts", deferred.refTable)
        assertEquals(listOf("id"), deferred.refColumns)

        val plain = model.table("app", "order_items").foreignKeys.single()
        assertEquals("RESTRICT", plain.onUpdate)
        assertEquals("SET NULL", plain.onDelete)
        assertFalse(plain.deferrable)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `NOT NULL is never reported as a constraint`(image: String) {
        val model = basicModel(image)
        val tables = model.schemas.flatMap { it.tables }
        assertTrue(tables.flatMap { it.checks }.none { it.expression.contains("NOT NULL", ignoreCase = true) })
        assertEquals(1, model.table("app", "accounts").checks.size)
        assertEquals(1, model.table("app", "accounts").uniques.size)
        assertTrue(tables.all { t -> t.primaryKey == null || t.primaryKey!!.columns.isNotEmpty() })
        assertEquals(0, model.table("app", "scratch").checks.size + model.table("app", "scratch").uniques.size)
        assertNull(model.table("app", "scratch").primaryKey)
        assertTrue(model.table("app", "scratch").foreignKeys.isEmpty())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `indexes exclude those backing constraints`(image: String) {
        val model = basicModel(image)
        val partial = model.table("app", "orders").indexes.single()
        assertEquals("orders_open_idx", partial.name)
        assertTrue(partial.definition.contains("WHERE"))
        val accounts = model.table("app", "accounts").indexes
        assertEquals(listOf("accounts_email_hash_idx", "accounts_lower_email_idx", "x USING btree (y"), accounts.map { it.name }.sorted())
        val expression = accounts.single { it.name == "accounts_lower_email_idx" }
        assertTrue(expression.definition.contains("lower(email)"))
        assertTrue(model.table("app", "events").indexes.isEmpty())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `comments views and persistence are read`(image: String) {
        val model = basicModel(image)
        assertEquals("Application schema", model.schema("app").comment)
        assertEquals("Registered accounts", model.table("app", "accounts").comment)
        assertEquals("Login address", model.table("app", "accounts").columns.single { it.name == "email" }.comment)
        assertEquals("Ticket numbers", model.schema("app").sequences.single { it.name == "ticket_seq" }.comment)
        val view = model.schema("app").views.single()
        assertEquals("open_orders", view.name)
        assertEquals("Orders still open", view.comment)
        assertTrue(view.query.contains("FROM"))
        assertEquals("Audit trail", model.table("Audit", "Log Entries").comment)
        assertEquals("Free text", model.table("Audit", "Log Entries").columns.single { it.name == "Message" }.comment)
        assertTrue(model.table("app", "scratch").unlogged)
        assertFalse(model.table("app", "accounts").unlogged)
        assertNotNull(model.table("app", "accounts").owner)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a partitioned table is listed with an unsupported label`(image: String) {
        val model = basicModel(image)
        assertEquals(listOf("partitioned table"), model.table("app", "measurements").unsupported)
        assertTrue(model.table("app", "accounts").unsupported.isEmpty())
    }

    @ParameterizedTest
    @MethodSource("images18")
    fun `virtual generated column is not stored`(image: String) {
        PostgresServers.freshDatabase(image, PRELUDE, BASIC, PG18).use { session ->
            val model = PostgresIntrospector(session).introspect()
            val total = model.table("v18", "items").columns.single { it.name == "total" }
            assertFalse(total.generated!!.stored)
        }
    }

    /**
     * Reproduces the remote connection pipeline: the driver hands arrays over as `Object[]`
     * (what `RemoteResultSet.getObject` returns), and the session normalizes every value before the sink.
     */
    private class RemotePipelineSession(private val delegate: DbSession) : DbSession by delegate {
        override fun query(sql: String, params: List<Any?>, sink: RowSink) {
            delegate.query(sql, params) { row ->
                val raw = row.map { if (it is List<*>) it.toTypedArray<Any?>() else it }
                sink.accept(raw.map { SqlValues.normalize(it) })
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images18")
    fun `the model through the remote array pipeline equals the direct one`(image: String) {
        val direct = basicModel(image)
        val remote = PostgresServers.freshDatabase(image, PRELUDE, BASIC).use {
            PostgresIntrospector(RemotePipelineSession(it)).introspect()
        }
        assertEquals(direct, remote)
    }
}
