package dev.rowcrane.engine.postgres.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.sync.ColumnKind
import dev.rowcrane.engine.core.sync.SyncForeignKey
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.core.sync.diff
import dev.rowcrane.engine.postgres.PostgresIntrospector
import dev.rowcrane.engine.postgres.PostgresServers
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Timestamp
import java.sql.Types
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class PostgresSyncDialectTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        private val LINGUA = listOf(
            """
            CREATE TABLE lingua (
              id bigserial PRIMARY KEY,
              group_key varchar(255) NOT NULL,
              "group" varchar(255) NOT NULL,
              "key" varchar(255) NOT NULL,
              "text" json NOT NULL,
              is_vendor boolean NOT NULL DEFAULT false,
              vendor varchar(255),
              created_at timestamp without time zone,
              updated_at timestamp without time zone,
              CONSTRAINT lingua_a_composite UNIQUE ("group", "key", is_vendor, vendor),
              CONSTRAINT lingua_b_group_key UNIQUE (group_key)
            )
            """,
        )
    }

    private val dialect = PostgresSyncDialect

    private class Fixture(val connection: Connection, val schema: String, val model: SchemaModel) {
        fun def(name: String) = model.schemas.single().tables.single { it.name == name }
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    /** Creates a fresh schema on the shared server of [image], runs [statements] in it and introspects it. */
    private fun <T> fixture(image: String, statements: List<String>, block: (Fixture) -> T): T =
        PostgresServers.rawConnection(image).use { c ->
            val schema = "s_" + UUID.randomUUID().toString().replace("-", "")
            c.exec("CREATE SCHEMA $schema")
            c.exec("SET search_path TO $schema")
            statements.forEach { c.exec(it) }
            val target = Target("t-$schema", schema, Engine.POSTGRESQL, SafetyMetadata(readOnly = false))
            val model = PostgresIntrospector(JdbcDbSession(target, c)).introspect(setOf(schema))
            block(Fixture(c, schema, model))
        }

    private fun Connection.rows(sql: String): List<List<Any?>> =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                val n = rs.metaData.columnCount
                buildList { while (rs.next()) add(List(n) { rs.getObject(it + 1) }) }
            }
        }

    private fun bind(ps: PreparedStatement, index: Int, value: Any?, kind: ColumnKind) {
        when {
            value == null -> ps.setObject(index, null)
            kind == ColumnKind.JSON -> ps.setObject(index, value, Types.OTHER)
            else -> ps.setObject(index, value)
        }
    }

    private fun Connection.run(sql: String, kinds: List<ColumnKind>, values: List<Any?>): Int =
        prepareStatement(sql).use { ps ->
            values.forEachIndexed { i, v -> bind(ps, i + 1, v, kinds[i]) }
            ps.executeUpdate()
        }

    @ParameterizedTest
    @MethodSource("images")
    fun `lingua table gives kinds and the natural key`(image: String) = fixture(image, LINGUA) { f ->
        val byId = dialect.syncTable(f.def("lingua"), listOf("id"), emptySet())
        assertEquals(
            listOf(
                ColumnKind.NUMBER, ColumnKind.TEXT, ColumnKind.TEXT, ColumnKind.TEXT, ColumnKind.JSON,
                ColumnKind.BOOLEAN, ColumnKind.TEXT, ColumnKind.TEMPORAL, ColumnKind.TEMPORAL,
            ),
            byId.columns.map { it.kind },
        )
        assertEquals(
            listOf("id", "group_key", "group", "key", "text", "is_vendor", "vendor", "created_at", "updated_at"),
            byId.columns.map { it.name },
        )
        assertTrue(byId.columns.all { it.writable && !it.identityAlways })
        assertEquals(listOf("group_key"), byId.naturalKey)
        assertEquals(listOf(listOf("group", "key", "is_vendor", "vendor"), listOf("group_key")), byId.uniqueKeys)
        assertEquals(emptyList<SyncForeignKey>(), byId.foreignKeys)
        assertEquals(listOf("group_key", "group", "key", "text", "is_vendor", "vendor", "created_at", "updated_at"), byId.compare)

        val byNatural = dialect.syncTable(f.def("lingua"), listOf("group_key"), setOf("updated_at"))
        assertNull(byNatural.naturalKey)
        assertFalse("updated_at" in byNatural.compare)
        assertFalse("group_key" in byNatural.compare)
        assertFalse("id" in byNatural.compare)
        assertEquals(listOf("id"), byNatural.primaryKey)
        assertEquals(listOf(listOf("group", "key", "is_vendor", "vendor")), byNatural.uniqueKeys)
        assertEquals(listOf("id"), byId.primaryKey)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `unique indexes count only on plain columns without a predicate`(image: String) = fixture(
        image,
        listOf(
            "CREATE TABLE ui (id int PRIMARY KEY, code text, \"Mixed Case\" text, name text, other text)",
            "CREATE UNIQUE INDEX ui_code ON ui (code)",
            "CREATE UNIQUE INDEX ui_mixed ON ui (\"Mixed Case\")",
            "CREATE UNIQUE INDEX ui_partial ON ui (other) WHERE other IS NOT NULL",
            "CREATE UNIQUE INDEX ui_expr ON ui (lower(name))",
        ),
    ) { f ->
        val table = dialect.syncTable(f.def("ui"), listOf("id"), emptySet())
        assertEquals(setOf(listOf("code"), listOf("Mixed Case")), table.uniqueKeys.toSet())
        assertEquals(2, table.uniqueKeys.size)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a column is optional when nullable, with a default or identity, and keepTarget must be excluded`(image: String) = fixture(
        image,
        listOf("CREATE TABLE opt (id int GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, a int NOT NULL, b int NOT NULL DEFAULT 1, c int)"),
    ) { f ->
        val table = dialect.syncTable(f.def("opt"), listOf("id"), setOf("a", "c"), setOf("c"))
        assertEquals(listOf(true, false, true, true), table.columns.map { it.optional })
        assertEquals(listOf("c"), table.keepTarget)
        assertEquals(emptyList<String>(), dialect.syncTable(f.def("opt"), listOf("id"), setOf("a")).keepTarget)
        assertThrows(IllegalArgumentException::class.java) { dialect.syncTable(f.def("opt"), listOf("id"), setOf("a"), setOf("c")) }
    }

    @org.junit.jupiter.api.Test
    fun `the parent lookup reads the columns of the parent for the value tuples`() {
        assertEquals("SELECT \"a\" FROM \"s\".\"p\" WHERE \"a\" IN (?, ?)", dialect.refLookup("s", "p", listOf("a"), 2))
        assertEquals(
            "SELECT \"a\", \"b\" FROM \"s\".\"p\" WHERE (\"a\", \"b\") IN ((?, ?), (?, ?))",
            dialect.refLookup("s", "p", listOf("a", "b"), 2),
        )
        assertThrows(IllegalArgumentException::class.java) { dialect.refLookup("s", "p", listOf("a"), 0) }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a foreign key and a generated column are described`(image: String) = fixture(
        image,
        listOf(
            "CREATE TABLE parent (id int PRIMARY KEY)",
            "CREATE TABLE child (id int PRIMARY KEY, parent_id int REFERENCES parent(id), a int, b int GENERATED ALWAYS AS (a + 1) STORED)",
        ),
    ) { f ->
        val child = dialect.syncTable(f.def("child"), listOf("id"), emptySet())
        assertEquals(listOf(SyncForeignKey(listOf("parent_id"), f.schema, "parent", listOf("id"))), child.foreignKeys)
        assertEquals(listOf(true, true, true, false), child.columns.map { it.writable })
        assertEquals(listOf("parent_id", "a"), child.compare)
        assertEquals(emptyList<SyncForeignKey>(), dialect.syncTable(f.def("parent"), listOf("id"), emptySet()).foreignKeys)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `ordered read of the probe strings passes the merge join order check`(image: String) {
        val strings = listOf("", "a", "a ", "aa", "B", "Z", "à", "ä", "😀", " ")
        fixture(image, listOf("CREATE TABLE s (k text PRIMARY KEY)")) { f ->
            strings.forEach { f.connection.run("INSERT INTO s VALUES (?)", listOf(ColumnKind.TEXT), listOf(it)) }
            val table = dialect.syncTable(f.def("s"), listOf("k"), emptySet())
            val sql = dialect.orderedRead(table, forApply = false)
            assertTrue(sql.contains("COLLATE \"C\""))
            val read = f.connection.rows(sql)
            val expected = strings.sortedWith { x, y ->
                val a = x.toByteArray(Charsets.UTF_8)
                val b = y.toByteArray(Charsets.UTF_8)
                val i = a.indices.firstOrNull { it < b.size && a[it] != b[it] }
                if (i != null) (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF) else a.size - b.size
            }
            assertEquals(expected, read.map { it[0] })
            val result = diff(table, read.iterator(), f.connection.rows(sql).iterator())
            assertEquals(0, result.changes.size)
            assertEquals(strings.size, result.unchanged)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `json with another key order and whitespace compares equal`(image: String) = fixture(
        image,
        listOf(
            "CREATE TABLE a (id int PRIMARY KEY, doc json)",
            "CREATE TABLE b (id int PRIMARY KEY, doc json)",
            "INSERT INTO a VALUES (1, '{\"b\":1, \"a\":[1,2]}'), (2, '{\"x\":1}')",
            "INSERT INTO b VALUES (1, '{ \"a\" : [1, 2],\"b\":1 }'), (2, '{\"x\":2}')",
        ),
    ) { f ->
        val a = dialect.syncTable(f.def("a"), listOf("id"), emptySet())
        val b = a.copy(name = "b")
        val sourceRows = f.connection.rows(dialect.orderedRead(a, false))
        val targetRows = f.connection.rows(dialect.orderedRead(b, true))
        // Layout: id, normalized doc, then the original text of doc.
        assertEquals(3, sourceRows.first().size)
        assertEquals("{\"b\":1, \"a\":[1,2]}", sourceRows[0][2])
        assertEquals("{ \"a\" : [1, 2],\"b\":1 }", targetRows[0][2])
        assertEquals(sourceRows[0][1], targetRows[0][1])
        val result = diff(a, sourceRows.iterator(), targetRows.iterator())
        assertEquals(1, result.unchanged)
        assertEquals(listOf(listOf<Any?>(2)), result.changes.map { it.key })
        val update = result.changes.single() as dev.rowcrane.engine.core.sync.Update
        assertEquals("{\"x\":1}", update.after[2])
        assertEquals("{\"x\":2}", update.before[2])
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `literals round trip through select`(image: String) {
        PostgresServers.rawConnection(image).use { c ->
            fun one(sql: String): Any? = c.rows(sql).single()[0]
            val text = "it's a \\ test\nline 2 \"quoted\""
            assertEquals(text, one("SELECT " + dialect.literal(text, ColumnKind.TEXT)))
            assertEquals(java.math.BigDecimal("-12.50"), one("SELECT " + dialect.literal(java.math.BigDecimal("-12.50"), ColumnKind.NUMBER)))
            assertEquals(42L, (one("SELECT " + dialect.literal(42L, ColumnKind.NUMBER)) as Number).toLong())
            assertEquals(1.5, (one("SELECT " + dialect.literal(1.5, ColumnKind.NUMBER)) as Number).toDouble())
            assertArrayEquals(
                byteArrayOf(0, 1, -1, 127, -128),
                one("SELECT " + dialect.literal(byteArrayOf(0, 1, -1, 127, -128), ColumnKind.BYTES)) as ByteArray,
            )
            assertArrayEquals(ByteArray(0), one("SELECT " + dialect.literal(ByteArray(0), ColumnKind.BYTES)) as ByteArray)
            val ts = Timestamp.valueOf("2024-03-05 10:11:12.345")
            assertEquals(ts, one("SELECT CAST(" + dialect.literal(ts, ColumnKind.TEMPORAL) + " AS timestamp)"))
            val local = java.time.LocalDateTime.of(2024, 3, 5, 10, 11, 12)
            assertEquals(Timestamp.valueOf(local), one("SELECT CAST(" + dialect.literal(local, ColumnKind.TEMPORAL) + " AS timestamp)"))
            assertEquals(true, one("SELECT " + dialect.literal(true, ColumnKind.BOOLEAN)))
            assertEquals(false, one("SELECT " + dialect.literal(false, ColumnKind.BOOLEAN)))
            val json = "{\"a\": \"it's\", \"b\": [1, 2]}"
            assertEquals(json, one("SELECT CAST(" + dialect.literal(json, ColumnKind.JSON) + " AS text)"))
            assertNull(one("SELECT " + dialect.literal(null, ColumnKind.TEXT)))
            assertThrows(IllegalArgumentException::class.java) { dialect.literal("1); DROP TABLE x; --", ColumnKind.NUMBER) }
            assertThrows(IllegalArgumentException::class.java) { dialect.literal(byteArrayOf(1), ColumnKind.NUMBER) }
            assertThrows(IllegalArgumentException::class.java) { dialect.literal(byteArrayOf(1), ColumnKind.TEXT) }
            assertThrows(IllegalArgumentException::class.java) { dialect.literal("x", ColumnKind.BYTES) }
            assertThrows(IllegalArgumentException::class.java) { dialect.literal("true", ColumnKind.BOOLEAN) }
            assertThrows(IllegalArgumentException::class.java) { dialect.literal("2024-01-01", ColumnKind.TEMPORAL) }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `insert update delete and key lookup run on the fixture`(image: String) = fixture(image, LINGUA) { f ->
        val c = f.connection
        val table = dialect.syncTable(f.def("lingua"), listOf("id"), emptySet())
        val kinds = table.columns.map { it.kind }
        val ts = Timestamp.valueOf("2024-03-05 10:11:12")
        val row1 = listOf(1L, "k1", "auth", "failed", "{\"en\": \"No\"}", false, null, ts, ts)
        val row2 = listOf(2L, "k2", "auth", "ok", "{\"en\": \"Yes\"}", true, "acme", ts, ts)
        assertEquals(1, c.run(dialect.insert(table, emptySet()), kinds, row1))
        assertEquals(1, c.run(dialect.insert(table, emptySet()), kinds, row2))

        val updateColumns = listOf("group", "text", "vendor")
        val updateKinds = listOf(ColumnKind.TEXT, ColumnKind.JSON, ColumnKind.TEXT, ColumnKind.NUMBER)
        assertEquals(1, c.run(dialect.update(table, updateColumns), updateKinds, listOf("lang", "{\"en\": \"X\"}", "v", 1L)))
        val after = c.rows("SELECT \"group\", \"text\"::text, vendor FROM lingua WHERE id = 1").single()
        assertEquals(listOf<Any?>("lang", "{\"en\": \"X\"}", "v"), after)

        c.prepareStatement(dialect.keyLookup(table, 2)).use { ps ->
            ps.setLong(1, 1L)
            ps.setLong(2, 7L)
            ps.executeQuery().use { rs ->
                assertTrue(rs.next())
                assertEquals(1L, rs.getLong(1))
                assertFalse(rs.next())
            }
        }
        assertEquals(1, c.run(dialect.delete(table), listOf(ColumnKind.NUMBER), listOf(2L)))
        assertEquals(1, c.rows("SELECT count(*) FROM lingua").single()[0].toString().toInt())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `composite key lookup works and text key compares exactly`(image: String) = fixture(
        image,
        listOf(
            "CREATE TABLE pair (a text, b int, PRIMARY KEY (a, b))",
            "INSERT INTO pair VALUES ('x', 1), ('y', 2), ('X', 1)",
        ),
    ) { f ->
        val table = dialect.syncTable(f.def("pair"), listOf("a", "b"), emptySet())
        f.connection.prepareStatement(dialect.keyLookup(table, 2)).use { ps ->
            ps.setString(1, "x")
            ps.setInt(2, 1)
            ps.setString(3, "y")
            ps.setInt(4, 3)
            val found = ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1) to rs.getInt(2)) } }
            assertEquals(listOf("x" to 1), found)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an always identity column is written with overriding system value`(image: String) = fixture(
        image,
        listOf("CREATE TABLE ident (id int GENERATED ALWAYS AS IDENTITY PRIMARY KEY, v text)"),
    ) { f ->
        val table = dialect.syncTable(f.def("ident"), listOf("id"), emptySet())
        assertTrue(table.columns.first { it.name == "id" }.identityAlways)
        assertTrue(dialect.insert(table, emptySet()).contains("OVERRIDING SYSTEM VALUE"))
        assertEquals(1, f.connection.run(dialect.insert(table, emptySet()), listOf(ColumnKind.NUMBER, ColumnKind.TEXT), listOf(50, "x")))
        assertEquals(50, f.connection.rows("SELECT id FROM ident").single()[0])
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `after insert moves the sequence above an explicit id and leaves it when below`(image: String) = fixture(
        image,
        listOf("CREATE TABLE seq (id bigserial PRIMARY KEY, v text)"),
    ) { f ->
        val c = f.connection
        val table = dialect.syncTable(f.def("seq"), listOf("id"), emptySet())
        val insertKinds = listOf(ColumnKind.NUMBER, ColumnKind.TEXT)
        fun nextval(): Long = c.rows("SELECT nextval(pg_get_serial_sequence('seq', 'id'))").single()[0] as Long

        // A sequence never called hands out its start value: an explicit 1 must move it.
        c.run(dialect.insert(table, emptySet()), insertKinds, listOf(1L, "a"))
        dialect.afterInsert(c, table)
        assertEquals(2L, nextval())

        c.run(dialect.insert(table, emptySet()), insertKinds, listOf(100L, "b"))
        dialect.afterInsert(c, table)
        assertEquals(101L, nextval())

        c.run(dialect.insert(table, emptySet()), insertKinds, listOf(5L, "c"))
        dialect.afterInsert(c, table)
        assertEquals(102L, nextval())
    }

    @Test
    fun `row count SQL quotes the schema and the table`() {
        assertEquals("SELECT COUNT(*) FROM \"app\".\"users\"", dialect.countRows("app", "users"))
        assertEquals("SELECT COUNT(*) FROM \"a\"\"b\".\"t\"\"x\"", dialect.countRows("a\"b", "t\"x"))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `row count SQL counts the rows of a table`(image: String) = fixture(
        image,
        listOf("CREATE TABLE three (id int PRIMARY KEY)", "INSERT INTO three VALUES (1), (2), (3)"),
    ) { f ->
        val count = f.connection.rows(dialect.countRows(f.schema, "three")).single()[0] as Number
        assertEquals(3L, count.toLong())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `snapshot is read only and the apply lock times out for another writer`(image: String) = fixture(
        image,
        listOf("CREATE TABLE locked (id int PRIMARY KEY, v text)", "INSERT INTO locked VALUES (1, 'a')"),
    ) { f ->
        val table = dialect.syncTable(f.def("locked"), listOf("id"), emptySet())
        PostgresServers.rawConnection(image).use { snapshot ->
            dialect.beginSnapshot(snapshot)
            val e = assertThrows(SQLException::class.java) {
                snapshot.exec("INSERT INTO ${f.schema}.locked VALUES (2, 'b')")
            }
            assertEquals("25006", e.sqlState)
            assertFalse(dialect.isLockTimeout(e))
            snapshot.rollback()
        }
        PostgresServers.rawConnection(image).use { holder ->
            PostgresServers.rawConnection(image).use { waiter ->
                dialect.beginApply(holder, 1000)
                dialect.lock(holder, listOf(table))
                dialect.beginApply(waiter, 300)
                val e = assertThrows(SQLException::class.java) { dialect.lock(waiter, listOf(table)) }
                assertTrue(dialect.isLockTimeout(e))
                waiter.rollback()
                holder.rollback()
            }
        }
    }
}
