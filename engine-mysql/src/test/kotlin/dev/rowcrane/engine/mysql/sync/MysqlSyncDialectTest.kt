package dev.rowcrane.engine.mysql.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.sync.ColumnKind
import dev.rowcrane.engine.core.sync.SyncForeignKey
import dev.rowcrane.engine.core.sync.diff
import dev.rowcrane.engine.mysql.MysqlIntrospector
import dev.rowcrane.engine.mysql.MysqlServers
import java.sql.Connection
import java.sql.SQLException
import java.sql.Timestamp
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

class MysqlSyncDialectTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        private val LINGUA = listOf(
            """
            CREATE TABLE lingua (
              id bigint AUTO_INCREMENT PRIMARY KEY,
              group_key varchar(100) NOT NULL,
              `group` varchar(100) NOT NULL,
              `key` varchar(100) NOT NULL,
              `text` json NOT NULL,
              is_vendor tinyint(1) NOT NULL DEFAULT 0,
              vendor varchar(100) NULL,
              created_at datetime NULL,
              updated_at datetime NULL,
              UNIQUE KEY lingua_a_composite (`group`, `key`, is_vendor, vendor),
              UNIQUE KEY lingua_b_group_key (group_key)
            ) ENGINE=InnoDB
            """,
        )
    }

    private val dialect = MysqlSyncDialect

    private class Fixture(val connection: Connection, val database: String, val model: SchemaModel) {
        fun def(name: String) = model.schemas.single().tables.single { it.name == name }
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    /** Creates a fresh database on the shared server of [image], runs [statements] in it and introspects it. */
    private fun <T> fixture(image: String, statements: List<String>, block: (Fixture) -> T): T =
        MysqlServers.rawConnection(image).use { c ->
            val database = "s_" + UUID.randomUUID().toString().replace("-", "")
            c.exec("CREATE DATABASE $database CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
            c.catalog = database
            statements.forEach { c.exec(it) }
            val target = Target("t-$database", database, Engine.MYSQL, SafetyMetadata(readOnly = false), database)
            val model = MysqlIntrospector(JdbcDbSession(target, c)).introspect(setOf(database))
            block(Fixture(c, database, model))
        }

    private fun Connection.rows(sql: String): List<List<Any?>> =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                val n = rs.metaData.columnCount
                buildList { while (rs.next()) add(List(n) { rs.getObject(it + 1) }) }
            }
        }

    private fun Connection.run(sql: String, values: List<Any?>): Int =
        prepareStatement(sql).use { ps ->
            values.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.executeUpdate()
        }

    @ParameterizedTest
    @MethodSource("images")
    fun `lingua table gives kinds and the natural key`(image: String) = fixture(image, LINGUA) { f ->
        val byId = dialect.syncTable(f.def("lingua"), listOf("id"), emptySet())
        assertEquals(
            listOf(
                "id", "group_key", "group", "key", "text", "is_vendor", "vendor", "created_at", "updated_at",
            ),
            byId.columns.map { it.name },
        )
        assertEquals(
            listOf(
                ColumnKind.NUMBER, ColumnKind.TEXT, ColumnKind.TEXT, ColumnKind.TEXT, ColumnKind.JSON,
                ColumnKind.BOOLEAN, ColumnKind.TEXT, ColumnKind.TEMPORAL, ColumnKind.TEMPORAL,
            ),
            byId.columns.map { it.kind },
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
    fun `a column is optional when nullable, with a default or auto increment, and keepTarget must be excluded`(image: String) = fixture(
        image,
        listOf("CREATE TABLE opt (id int AUTO_INCREMENT PRIMARY KEY, a int NOT NULL, b int NOT NULL DEFAULT 1, c int NULL) ENGINE=InnoDB"),
    ) { f ->
        val table = dialect.syncTable(f.def("opt"), listOf("id"), setOf("a", "c"), setOf("c"))
        assertEquals(listOf(true, false, true, true), table.columns.map { it.optional })
        assertEquals(listOf("c"), table.keepTarget)
        assertEquals(emptyList<String>(), dialect.syncTable(f.def("opt"), listOf("id"), setOf("a")).keepTarget)
        assertThrows(IllegalArgumentException::class.java) { dialect.syncTable(f.def("opt"), listOf("id"), setOf("a"), setOf("c")) }
    }

    @org.junit.jupiter.api.Test
    fun `the parent lookup reads the columns of the parent for the value tuples`() {
        assertEquals("SELECT `a` FROM `s`.`p` WHERE `a` IN (?, ?)", dialect.refLookup("s", "p", listOf("a"), 2))
        assertEquals(
            "SELECT `a`, `b` FROM `s`.`p` WHERE (`a`, `b`) IN ((?, ?), (?, ?))",
            dialect.refLookup("s", "p", listOf("a", "b"), 2),
        )
        assertThrows(IllegalArgumentException::class.java) { dialect.refLookup("s", "p", listOf("a"), 0) }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a foreign key and a generated column are described`(image: String) = fixture(
        image,
        listOf(
            "CREATE TABLE parent (id int PRIMARY KEY) ENGINE=InnoDB",
            "CREATE TABLE child (id int PRIMARY KEY, parent_id int, a int, b int AS (a + 1) STORED, " +
                "FOREIGN KEY (parent_id) REFERENCES parent(id)) ENGINE=InnoDB",
        ),
    ) { f ->
        val child = dialect.syncTable(f.def("child"), listOf("id"), emptySet())
        assertEquals(listOf(SyncForeignKey(listOf("parent_id"), f.database, "parent", listOf("id"))), child.foreignKeys)
        assertEquals(listOf(true, true, true, false), child.columns.map { it.writable })
        assertEquals(listOf("parent_id", "a"), child.compare)
        assertEquals(emptyList<SyncForeignKey>(), dialect.syncTable(f.def("parent"), listOf("id"), emptySet()).foreignKeys)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `ordered read of the probe strings passes the merge join order check`(image: String) {
        val strings = listOf("", "a", "a ", "aa", "B", "Z", "à", "ä", "😀", " ")
        // Keyless: under the default collation several of these strings are equal and could not share a key.
        fixture(image, listOf("CREATE TABLE s (k varchar(50) NOT NULL) ENGINE=InnoDB")) { f ->
            strings.forEach { f.connection.run("INSERT INTO s VALUES (?)", listOf(it)) }
            val table = dialect.syncTable(f.def("s"), listOf("k"), emptySet())
            val sql = dialect.orderedRead(table, forApply = false)
            assertTrue(sql.contains("CAST(`k` AS BINARY)"))
            val read = f.connection.rows(sql)
            val expected = strings.sortedWith { x, y ->
                val a = x.toByteArray(Charsets.UTF_8)
                val b = y.toByteArray(Charsets.UTF_8)
                val i = a.indices.firstOrNull { it < b.size && a[it] != b[it] }
                if (i != null) (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF) else a.size - b.size
            }
            assertEquals(expected, read.map { it[0] })

            f.connection.autoCommit = false
            val locking = dialect.orderedRead(table, forApply = true)
            assertTrue(locking.endsWith(" FOR UPDATE"))
            val result = diff(table, read.iterator(), f.connection.rows(locking).iterator())
            f.connection.rollback()
            assertEquals(0, result.changes.size)
            assertEquals(strings.size, result.unchanged)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `json with another key order and whitespace compares equal`(image: String) = fixture(
        image,
        listOf(
            "CREATE TABLE a (id int PRIMARY KEY, doc json) ENGINE=InnoDB",
            "CREATE TABLE b (id int PRIMARY KEY, doc json) ENGINE=InnoDB",
            "INSERT INTO a VALUES (1, '{\"b\":1, \"a\":[1,2]}'), (2, '{\"x\":1}')",
            "INSERT INTO b VALUES (1, '{ \"a\" : [1, 2],\"b\":1 }'), (2, '{\"x\":2}')",
        ),
    ) { f ->
        val a = dialect.syncTable(f.def("a"), listOf("id"), emptySet())
        val b = a.copy(name = "b")
        val sourceRows = f.connection.rows(dialect.orderedRead(a, false))
        val targetRows = f.connection.rows(dialect.orderedRead(b, false))
        // Layout: id, doc, then doc read again as the original.
        assertEquals(3, sourceRows.first().size)
        assertEquals(sourceRows[0][1], sourceRows[0][2])
        assertEquals(targetRows[0][1], targetRows[0][2])
        val result = diff(a, sourceRows.iterator(), targetRows.iterator())
        assertEquals(1, result.unchanged)
        assertEquals(listOf(listOf<Any?>(2)), result.changes.map { it.key })
        val update = result.changes.single() as dev.rowcrane.engine.core.sync.Update
        assertEquals("{\"x\": 1}", update.after[2])
        assertEquals("{\"x\": 2}", update.before[2])
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `literals round trip through select`(image: String) = MysqlServers.rawConnection(image).use { c ->
        roundTrip(c)
        c.exec("SET SESSION sql_mode = CONCAT(@@sql_mode, ',NO_BACKSLASH_ESCAPES')")
        assertTrue((c.rows("SELECT @@sql_mode").single()[0] as String).contains("NO_BACKSLASH_ESCAPES"))
        roundTrip(c)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `text literals compare against a column whose collation differs from the connection`(image: String) {
        fixture(image, listOf("CREATE TABLE coll (c varchar(10) NOT NULL) ENGINE=InnoDB", "INSERT INTO coll VALUES (''), ('a')")) { f ->
            val c = f.connection
            assertTrue(c.rows("SELECT @@collation_connection").single()[0] != "utf8mb4_unicode_ci")
            assertEquals(1L, c.rows("SELECT COUNT(*) FROM coll WHERE c = " + dialect.literal("a", ColumnKind.TEXT)).single()[0])
            assertEquals(1L, c.rows("SELECT COUNT(*) FROM coll WHERE c = " + dialect.literal("", ColumnKind.TEXT)).single()[0])
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a timestamp literal is stored and read back exactly in a DATETIME and a TIMESTAMP column under a Rome JVM`(image: String) {
        val saved = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Rome"))
        try {
            MysqlServers.rawConnection(image).use { c ->
                c.exec("SET time_zone = '+00:00'")
                val database = c.rows("SELECT DATABASE()").single()[0] as String
                c.exec("CREATE TABLE `$database`.tz_literal (id int PRIMARY KEY, dt datetime(6) NULL, ts timestamp(6) NULL DEFAULT NULL)")
                val summer = Timestamp.valueOf("2024-06-15 12:34:56.123456")
                val winter = Timestamp.valueOf("2024-01-15 08:00:00.000001")
                val overlap = Timestamp.valueOf("2026-10-25 02:30:00.250000")
                val values = listOf(1 to summer, 2 to winter, 3 to overlap)
                for ((id, value) in values) {
                    val dt = dialect.literal(value, ColumnKind.TEMPORAL)
                    c.exec("INSERT INTO tz_literal VALUES ($id, $dt, $dt)")
                }
                c.exec("INSERT INTO tz_literal VALUES (4, ${dialect.literal(null, ColumnKind.TEMPORAL)}, NULL)")
                val stored = c.rows("SELECT CAST(dt AS CHAR), CAST(ts AS CHAR) FROM tz_literal WHERE id <= 3 ORDER BY id")
                assertEquals(
                    listOf(
                        listOf<Any?>("2024-06-15 12:34:56.123456", "2024-06-15 12:34:56.123456"),
                        listOf<Any?>("2024-01-15 08:00:00.000001", "2024-01-15 08:00:00.000001"),
                        listOf<Any?>("2026-10-25 02:30:00.250000", "2026-10-25 02:30:00.250000"),
                    ),
                    stored,
                )
                assertNull(c.rows("SELECT dt FROM tz_literal WHERE id = 4").single()[0])
                assertEquals("NULL", dialect.literal(null, ColumnKind.TEMPORAL))
            }
        } finally {
            java.util.TimeZone.setDefault(saved)
        }
    }

    @Test
    fun `the undo script header sets the session time zone before the transaction`() {
        assertTrue(dialect.undoScriptHeader().contains("SET time_zone = '+00:00';"))
        assertTrue(dialect.undoScriptHeader().endsWith("START TRANSACTION;"))
    }

    private fun roundTrip(c: Connection) {
        fun one(sql: String): Any? = c.rows(sql).single()[0]
        val text = "it's a \\ test\nline 2 \"quoted\" nul\u0000end é😀"
        assertEquals(text, one("SELECT " + dialect.literal(text, ColumnKind.TEXT)))
        assertEquals("", one("SELECT " + dialect.literal("", ColumnKind.TEXT)))
        assertEquals(java.math.BigDecimal("-12.50"), one("SELECT " + dialect.literal(java.math.BigDecimal("-12.50"), ColumnKind.NUMBER)))
        assertEquals(42L, (one("SELECT " + dialect.literal(42L, ColumnKind.NUMBER)) as Number).toLong())
        assertEquals(1.5, (one("SELECT " + dialect.literal(1.5, ColumnKind.NUMBER)) as Number).toDouble())
        assertArrayEquals(
            byteArrayOf(0, 1, -1, 127, -128),
            one("SELECT " + dialect.literal(byteArrayOf(0, 1, -1, 127, -128), ColumnKind.BYTES)) as ByteArray,
        )
        assertArrayEquals(ByteArray(0), one("SELECT " + dialect.literal(ByteArray(0), ColumnKind.BYTES)) as ByteArray)
        val ts = Timestamp.valueOf("2024-03-05 10:11:12.345")
        c.createStatement().use { st ->
            st.executeQuery("SELECT CAST(" + dialect.literal(ts, ColumnKind.TEMPORAL) + " AS DATETIME(3))").use { rs ->
                assertTrue(rs.next())
                assertEquals(ts, rs.getTimestamp(1))
            }
        }
        val local = java.time.LocalDateTime.of(2024, 3, 5, 10, 11, 12)
        c.createStatement().use { st ->
            st.executeQuery("SELECT CAST(" + dialect.literal(local, ColumnKind.TEMPORAL) + " AS DATETIME)").use { rs ->
                assertTrue(rs.next())
                assertEquals(Timestamp.valueOf(local), rs.getTimestamp(1))
            }
        }
        assertEquals(1, (one("SELECT " + dialect.literal(true, ColumnKind.BOOLEAN)) as Number).toInt())
        assertEquals(0, (one("SELECT " + dialect.literal(false, ColumnKind.BOOLEAN)) as Number).toInt())
        val json = "{\"a\": \"it's \\\\ x\", \"b\": [1, 2]}"
        assertEquals(json, one("SELECT CAST(" + dialect.literal(json, ColumnKind.JSON) + " AS CHAR)"))
        assertNull(one("SELECT " + dialect.literal(null, ColumnKind.TEXT)))
        assertThrows(IllegalArgumentException::class.java) { dialect.literal("1); DROP TABLE x; --", ColumnKind.NUMBER) }
        assertThrows(IllegalArgumentException::class.java) { dialect.literal(byteArrayOf(1), ColumnKind.NUMBER) }
        assertThrows(IllegalArgumentException::class.java) { dialect.literal(byteArrayOf(1), ColumnKind.TEXT) }
        assertThrows(IllegalArgumentException::class.java) { dialect.literal("x", ColumnKind.BYTES) }
        assertThrows(IllegalArgumentException::class.java) { dialect.literal("true", ColumnKind.BOOLEAN) }
        assertThrows(IllegalArgumentException::class.java) { dialect.literal("2024-01-01", ColumnKind.TEMPORAL) }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `insert update delete and key lookup run on the fixture`(image: String) = fixture(image, LINGUA) { f ->
        val c = f.connection
        val table = dialect.syncTable(f.def("lingua"), listOf("id"), emptySet())
        val ts = Timestamp.valueOf("2024-03-05 10:11:12")
        val row1 = listOf(1L, "k1", "auth", "failed", "{\"en\": \"No\"}", false, null, ts, ts)
        val row2 = listOf(2L, "k2", "auth", "ok", "{\"en\": \"Yes\"}", true, "acme", ts, ts)
        assertEquals(1, c.run(dialect.insert(table, emptySet()), row1))
        assertEquals(1, c.run(dialect.insert(table, emptySet()), row2))

        assertEquals(1, c.run(dialect.update(table, listOf("group", "text", "vendor")), listOf("lang", "{\"en\": \"X\"}", "v", 1L)))
        val after = c.rows("SELECT `group`, CAST(`text` AS CHAR), vendor FROM lingua WHERE id = 1").single()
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
        assertEquals(1, c.run(dialect.delete(table), listOf(2L)))
        assertEquals(1, (c.rows("SELECT count(*) FROM lingua").single()[0] as Number).toInt())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `composite key lookup works and uses the engine own comparison`(image: String) = fixture(
        image,
        listOf(
            "CREATE TABLE pair (a varchar(20) NOT NULL, b int NOT NULL, PRIMARY KEY (a, b)) ENGINE=InnoDB",
            "INSERT INTO pair VALUES ('x', 1), ('y', 2)",
        ),
    ) { f ->
        val table = dialect.syncTable(f.def("pair"), listOf("a", "b"), emptySet())
        f.connection.prepareStatement(dialect.keyLookup(table, 2)).use { ps ->
            ps.setString(1, "X")
            ps.setInt(2, 1)
            ps.setString(3, "y")
            ps.setInt(4, 3)
            val found = ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1) to rs.getInt(2)) } }
            // The default collation is case insensitive: 'X' finds 'x'.
            assertEquals(listOf("x" to 1), found)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `lock and after insert do nothing`(image: String) = fixture(
        image,
        listOf("CREATE TABLE seq (id bigint AUTO_INCREMENT PRIMARY KEY, v varchar(10)) ENGINE=InnoDB"),
    ) { f ->
        val table = dialect.syncTable(f.def("seq"), listOf("id"), emptySet())
        dialect.lock(f.connection, listOf(table))
        f.connection.run(dialect.insert(table, emptySet()), listOf(100L, "a"))
        dialect.afterInsert(f.connection, table)
        f.connection.exec("INSERT INTO seq (v) VALUES ('b')")
        assertEquals(101L, (f.connection.rows("SELECT max(id) FROM seq").single()[0] as Number).toLong())
    }

    @Test
    fun `row count SQL quotes the schema and the table`() {
        assertEquals("SELECT COUNT(*) FROM `app`.`users`", dialect.countRows("app", "users"))
        assertEquals("SELECT COUNT(*) FROM `a``b`.`t``x`", dialect.countRows("a`b", "t`x"))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `row count SQL counts the rows of a table`(image: String) = fixture(
        image,
        listOf("CREATE TABLE three (id int PRIMARY KEY) ENGINE=InnoDB", "INSERT INTO three VALUES (1), (2), (3)"),
    ) { f ->
        val count = f.connection.rows(dialect.countRows(f.database, "three")).single()[0] as Number
        assertEquals(3L, count.toLong())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `snapshot stays stable although the session was at read committed`(image: String) = fixture(
        image,
        listOf("CREATE TABLE snap (id int PRIMARY KEY) ENGINE=InnoDB", "INSERT INTO snap VALUES (1)"),
    ) { f ->
        MysqlServers.rawConnection(image).use { reader ->
            reader.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
            dialect.beginSnapshot(reader)
            fun count() = (reader.rows("SELECT count(*) FROM ${f.database}.snap").single()[0] as Number).toInt()
            assertEquals(1, count())
            MysqlServers.rawConnection(image).use { other ->
                other.exec("INSERT INTO ${f.database}.snap VALUES (2)")
            }
            assertEquals(1, count())
            reader.rollback()
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `snapshot is read only and the apply read locks rows until the timeout`(image: String) = fixture(
        image,
        listOf("CREATE TABLE locked (id int PRIMARY KEY, v varchar(10)) ENGINE=InnoDB", "INSERT INTO locked VALUES (1, 'a')"),
    ) { f ->
        val table = dialect.syncTable(f.def("locked"), listOf("id"), emptySet())
        MysqlServers.rawConnection(image).use { snapshot ->
            dialect.beginSnapshot(snapshot)
            val e = assertThrows(SQLException::class.java) {
                snapshot.exec("INSERT INTO ${f.database}.locked VALUES (2, 'b')")
            }
            assertEquals(1792, e.errorCode)
            assertFalse(dialect.isLockTimeout(e))
            snapshot.rollback()
        }
        MysqlServers.rawConnection(image).use { holder ->
            MysqlServers.rawConnection(image).use { waiter ->
                dialect.beginApply(holder, 1000)
                dialect.lock(holder, listOf(table))
                assertEquals(1, holder.rows(dialect.orderedRead(table, forApply = true)).size)
                dialect.beginApply(waiter, 300)
                assertEquals(1L, (waiter.rows("SELECT @@session.innodb_lock_wait_timeout").single()[0] as Number).toLong())
                val e = assertThrows(SQLException::class.java) {
                    waiter.exec("UPDATE ${f.database}.locked SET v = 'z' WHERE id = 1")
                }
                assertTrue(dialect.isLockTimeout(e))
                waiter.rollback()
                holder.rollback()
            }
        }
    }
}
