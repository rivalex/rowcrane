package dev.rowcrane.engine.mysql.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.sync.ApplyResult
import dev.rowcrane.engine.core.sync.Operation
import dev.rowcrane.engine.core.sync.SyncRequest
import dev.rowcrane.engine.core.sync.SyncRun
import dev.rowcrane.engine.core.sync.SyncStopException
import dev.rowcrane.engine.core.sync.SyncStopException.Reason
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.mysql.MysqlIntrospector
import dev.rowcrane.engine.mysql.MysqlServers
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class MysqlSyncRunTest {

    companion object {
        private val oldest = MysqlServers.images.first()
        private val latest = MysqlServers.images.last()

        @JvmStatic
        fun latestImage(): List<String> = listOf(latest)

        @JvmStatic
        fun propertyCases(): List<Arguments> =
            listOf(oldest, latest).flatMap { image -> (1..20).map { Arguments.of(image, it) } }

        private val CLOCK = Clock.fixed(Instant.parse("2026-10-31T10:11:12Z"), ZoneOffset.UTC)
        private val ALL = setOf(Operation.INSERT, Operation.UPDATE, Operation.DELETE)
        private val DEFAULT = setOf(Operation.INSERT, Operation.UPDATE)
        private const val UNDO_NAME = "20261031-101112_tgt.sql.gz"

        private fun lingua(schema: String) = """
            CREATE TABLE `$schema`.lingua (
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
        """
    }

    private val dialect = MysqlSyncDialect

    private data class Row(
        val id: Long,
        val groupKey: String,
        val group: String,
        val key: String,
        val text: String,
        val isVendor: Boolean,
        val vendor: String?,
        val createdAt: LocalDateTime?,
        val updatedAt: LocalDateTime?,
    )

    /** Two fresh databases on the server of [image], one connection each, and a third session for interference. */
    private inner class Env(image: String) : AutoCloseable {
        val sourceSchema = "s_" + UUID.randomUUID().toString().replace("-", "")
        val targetSchema = "t_" + UUID.randomUUID().toString().replace("-", "")
        val source: Connection = MysqlServers.rawConnection(image)
        val target: Connection = MysqlServers.rawConnection(image)
        val other: Connection = MysqlServers.rawConnection(image)
        val undoDir: Path = Files.createTempDirectory("rowcrane-undo").resolve("undo")

        init {
            for ((c, schema) in listOf(source to sourceSchema, target to targetSchema)) {
                c.createStatement().use {
                    it.execute("CREATE DATABASE `$schema` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
                    it.execute(lingua(schema))
                }
            }
        }

        fun tables(
            connection: Connection,
            schema: String,
            key: List<String> = listOf("id"),
            excludeFromCompare: Set<String> = emptySet(),
            keepTarget: Set<String> = emptySet(),
        ): List<SyncTable> {
            val metadata = Target("t-$schema", schema, Engine.MYSQL, SafetyMetadata(readOnly = false), schema)
            val model = MysqlIntrospector(JdbcDbSession(metadata, connection)).introspect(setOf(schema))
            return model.schemas.single().tables.map { dialect.syncTable(it, key, excludeFromCompare, keepTarget) }
        }

        fun request(
            operations: Set<Operation> = DEFAULT,
            key: List<String> = listOf("id"),
            excluded: Map<String, Set<List<Any?>>> = emptyMap(),
            excludeFromCompare: Set<String> = emptySet(),
            keepTarget: Set<String> = emptySet(),
        ) = SyncRequest(
            "src", "db", sourceSchema, "tgt", "db", targetSchema, operations,
            tables(source, sourceSchema, key, excludeFromCompare, keepTarget), excluded,
        )

        fun targetTables(
            key: List<String> = listOf("id"),
            excludeFromCompare: Set<String> = emptySet(),
            keepTarget: Set<String> = emptySet(),
        ) = tables(target, targetSchema, key, excludeFromCompare, keepTarget)

        fun insert(connection: Connection, schema: String, row: Row) {
            connection.prepareStatement(
                "INSERT INTO `$schema`.lingua (id, group_key, `group`, `key`, `text`, is_vendor, vendor, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, CAST(? AS JSON), ?, ?, ?, ?)",
            ).use { ps ->
                ps.setLong(1, row.id)
                ps.setString(2, row.groupKey)
                ps.setString(3, row.group)
                ps.setString(4, row.key)
                ps.setString(5, row.text)
                ps.setBoolean(6, row.isVendor)
                ps.setString(7, row.vendor)
                ps.setObject(8, row.createdAt)
                ps.setObject(9, row.updatedAt)
                ps.executeUpdate()
            }
        }

        /** MySQL stores JSON in a normalized form: both reads give the stored text. */
        fun normalized(connection: Connection, schema: String): List<List<Any?>> = read(connection, schema)

        fun exact(connection: Connection, schema: String): List<List<Any?>> = read(connection, schema)

        private fun read(connection: Connection, schema: String): List<List<Any?>> =
            connection.createStatement().use { st ->
                st.executeQuery(
                    "SELECT id, group_key, `group`, `key`, `text`, is_vendor, vendor, created_at, updated_at " +
                        "FROM `$schema`.lingua ORDER BY id",
                ).use { rs ->
                    buildList { while (rs.next()) add(List(9) { rs.getObject(it + 1) }) }
                }
            }

        fun undoFiles(): List<Path> =
            if (Files.exists(undoDir)) Files.list(undoDir).use { it.toList() } else emptyList()

        override fun close() {
            listOf(source, target, other).forEach { runCatching { it.close() } }
        }
    }

    private fun row(id: Long, content: Int, variant: Boolean): Row {
        val c = Random(content.toLong() * 1000 + id)
        val n = c.nextInt(5)
        val x = c.nextInt(3)
        val text = if (variant) """{"b": $n, "a": "x $x", "c": [1, 2]}""" else """{ "c":[1,2],"a" : "x $x","b":$n }"""
        val vendors = listOf(null, "O'Brien", "back\\slash", "é😀", "line\nbreak", "plain")
        val stamp = LocalDateTime.of(2024, 1, 1, 0, 0).plusSeconds(c.nextLong(0, 100_000))
        return Row(
            id, "gk$id", "g${c.nextInt(3)}", "k$id", text, c.nextBoolean(),
            vendors[c.nextInt(vendors.size)], stamp.takeIf { c.nextBoolean() }, stamp.takeIf { c.nextBoolean() },
        )
    }

    private fun run(): SyncRun = SyncRun(dialect)

    private fun undoScript(path: Path): String =
        GZIPInputStream(Files.newInputStream(path)).use { String(it.readBytes(), Charsets.UTF_8) }

    @ParameterizedTest
    @MethodSource("propertyCases")
    fun `after apply the target equals the source for the enabled operations and the undo restores it`(image: String, seed: Int) {
        Env(image).use { env ->
            val r = Random(seed)
            for (id in 1L..40L) {
                val inSource = r.nextInt(10) < 7
                val inTarget = r.nextInt(10) < 7
                val sourceContent = r.nextInt(3)
                val targetContent = if (r.nextBoolean()) sourceContent else r.nextInt(3)
                if (inSource) env.insert(env.source, env.sourceSchema, row(id, sourceContent, r.nextBoolean()))
                if (inTarget) env.insert(env.target, env.targetSchema, row(id, targetContent, r.nextBoolean()))
            }
            val operations = ALL.filter { r.nextBoolean() }.toSet().ifEmpty { ALL }
            val request = env.request(operations)
            val targetTables = env.targetTables()

            val sourceRows = env.normalized(env.source, env.sourceSchema)
            val targetBefore = env.normalized(env.target, env.targetSchema)
            val exactBefore = env.exact(env.target, env.targetSchema)
            val sourceExact = env.exact(env.source, env.sourceSchema).associateBy { it[0] }
            val targetExact = exactBefore.associateBy { it[0] }
            val targetNormalized = targetBefore.associateBy { it[0] }
            // The exact text a row must have: an inserted row has the source text, an updated row takes the source
            // text of the columns that differ once normalized and keeps the target text of the others.
            val expectedExact = sortedMapOf<Long, List<Any?>>()
            targetExact.forEach { (id, row) -> expectedExact[id as Long] = row }
            for (s in sourceRows) {
                val id = s[0] as Long
                val t = targetNormalized[id]
                if (t == null) {
                    if (Operation.INSERT in operations) expectedExact[id] = sourceExact.getValue(id)
                } else if (Operation.UPDATE in operations) {
                    expectedExact[id] = List(9) { c -> if (s[c] == t[c]) targetExact.getValue(id)[c] else sourceExact.getValue(id)[c] }
                }
            }
            if (Operation.DELETE in operations) expectedExact.keys.retainAll(sourceRows.map { it[0] as Long }.toSet())
            val expected = targetBefore.associateBy { it[0] }.toMutableMap()
            for (s in sourceRows) {
                val t = expected[s[0]]
                if (t == null) {
                    if (Operation.INSERT in operations) expected[s[0]] = s
                } else if (Operation.UPDATE in operations) {
                    expected[s[0]] = s
                }
            }
            if (Operation.DELETE in operations) {
                val sourceIds = sourceRows.map { it[0] }.toSet()
                expected.keys.retainAll(sourceIds)
            }

            val preview = run().compare(env.source, env.target, request, targetTables, readOnlyTarget = false)
            assertEquals(targetBefore, env.normalized(env.target, env.targetSchema))
            val result = run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)

            val applied = assertInstanceOf(ApplyResult.Applied::class.java, result)
            assertEquals(expected.values.sortedBy { it[0] as Long }, env.normalized(env.target, env.targetSchema))
            assertEquals(expectedExact.values.toList(), env.exact(env.target, env.targetSchema))
            assertEquals(preview.tables.single().counts, applied.counts.getValue("lingua"))

            env.target.createStatement().use { st ->
                // Every statement is on one line: the literals are hex.
                undoScript(applied.undoFile).lines().filter { it.isNotBlank() }.forEach { st.execute(it.removeSuffix(";")) }
            }
            assertEquals(exactBefore, env.exact(env.target, env.targetSchema))
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a write on the target between compare and apply gives Changed and nothing is written`(image: String) {
        Env(image).use { env ->
            env.insert(env.source, env.sourceSchema, row(1, 1, true))
            env.insert(env.target, env.targetSchema, row(2, 1, true))
            val request = env.request()
            val targetTables = env.targetTables()
            val preview = run().compare(env.source, env.target, request, targetTables, false)

            // Another session writes the row the preview was going to insert.
            env.insert(env.other, env.targetSchema, row(1, 2, true))
            val before = env.exact(env.target, env.targetSchema)
            val result = run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)

            assertInstanceOf(ApplyResult.Changed::class.java, result)
            assertNotEquals(preview.fingerprint, (result as ApplyResult.Changed).preview.fingerprint)
            assertEquals(before, env.exact(env.target, env.targetSchema))
            assertEquals(emptyList<Path>(), env.undoFiles())
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `another session holding a lock gives LockTimeout and nothing is written`(image: String) {
        Env(image).use { env ->
            env.insert(env.source, env.sourceSchema, row(1, 1, true))
            val request = env.request()
            val targetTables = env.targetTables()
            val preview = run().compare(env.source, env.target, request, targetTables, false)

            env.insert(env.target, env.targetSchema, row(9, 1, true))
            env.other.autoCommit = false
            env.other.createStatement().use { it.executeQuery("SELECT * FROM `${env.targetSchema}`.lingua FOR UPDATE").close() }
            val result = try {
                SyncRun(dialect, lockTimeoutMillis = 1000)
                    .apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)
            } finally {
                env.other.rollback()
            }

            assertEquals(ApplyResult.LockTimeout, result)
            assertEquals(listOf(9L), env.exact(env.target, env.targetSchema).map { it[0] })
            assertEquals(emptyList<Path>(), env.undoFiles())
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `different ids for the same natural key stop with ID_DRIFT naming it`(image: String) {
        Env(image).use { env ->
            env.insert(env.source, env.sourceSchema, row(1, 1, true))
            env.insert(env.target, env.targetSchema, row(1, 1, true).copy(groupKey = "other"))
            val e = assertThrows(SyncStopException::class.java) {
                run().compare(env.source, env.target, env.request(), env.targetTables(), false)
            }
            assertEquals(Reason.ID_DRIFT, e.reason)
            assertEquals("group_key", e.detail)
        }
    }

    /** A table with a NOT NULL unique `name` and a nullable unique `code`, on both sides. */
    private fun items(env: Env) {
        for ((connection, schema) in listOf(env.source to env.sourceSchema, env.target to env.targetSchema)) {
            connection.createStatement().use {
                it.execute(
                    "CREATE TABLE `$schema`.item (id bigint PRIMARY KEY, name varchar(50) NOT NULL, code varchar(50) NULL, " +
                        "UNIQUE KEY item_name (name), UNIQUE KEY item_code (code)) ENGINE=InnoDB",
                )
            }
        }
    }

    private fun item(connection: Connection, schema: String, id: Long, name: String, code: String?) {
        connection.prepareStatement("INSERT INTO `$schema`.item (id, name, code) VALUES (?, ?, ?)").use { ps ->
            ps.setLong(1, id)
            ps.setString(2, name)
            ps.setString(3, code)
            ps.executeUpdate()
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `after an apply by group_key a compare by id stops with ID_DRIFT naming group_key`(image: String) {
        Env(image).use { env ->
            env.insert(env.source, env.sourceSchema, row(5, 1, true).copy(vendor = "plain"))
            env.target.createStatement().use { it.execute("ALTER TABLE `${env.targetSchema}`.lingua AUTO_INCREMENT = 101") }
            val byNatural = listOf("group_key")
            val request = env.request(key = byNatural)
            val targetTables = env.targetTables(byNatural)
            val preview = run().compare(env.source, env.target, request, targetTables, false)
            assertInstanceOf(
                ApplyResult.Applied::class.java,
                run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK),
            )

            val byId = assertThrows(SyncStopException::class.java) {
                run().compare(env.source, env.target, env.request(), env.targetTables(), false)
            }
            assertEquals(Reason.ID_DRIFT, byId.reason)
            assertEquals("group_key", byId.detail)

            // The apply stops the same way, before any write.
            val before = env.exact(env.target, env.targetSchema)
            val applyStop = assertThrows(SyncStopException::class.java) {
                run().apply(env.source, env.target, env.request(), env.targetTables(), false, "any", env.undoDir, CLOCK)
            }
            assertEquals(Reason.ID_DRIFT, applyStop.reason)
            assertEquals(before, env.exact(env.target, env.targetSchema))
            // Only the undo file of the first apply exists: the second run wrote none.
            assertEquals(1, env.undoFiles().size)
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `an insert that repeats a second unique key of the target stops with COLLISION naming it`(image: String) {
        Env(image).use { env ->
            items(env)
            item(env.source, env.sourceSchema, 1, "a", "C1")
            item(env.target, env.targetSchema, 2, "b", "C1")
            val e = assertThrows(SyncStopException::class.java) {
                run().compare(env.source, env.target, env.request(), env.targetTables(), false)
            }
            assertEquals(Reason.COLLISION, e.reason)
            assertEquals("item: code", e.detail)
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a NULL in a nullable unique key does not stop the run`(image: String) {
        Env(image).use { env ->
            items(env)
            item(env.source, env.sourceSchema, 1, "a", null)
            item(env.target, env.targetSchema, 2, "b", null)
            val request = env.request()
            val targetTables = env.targetTables()
            val preview = run().compare(env.source, env.target, request, targetTables, false)
            assertEquals(1, preview.tables.single { it.table == "item" }.counts.inserts)
            assertInstanceOf(
                ApplyResult.Applied::class.java,
                run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK),
            )
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `inserting a key that differs only by case from a target key stops with COLLISION`(image: String) {
        Env(image).use { env ->
            env.insert(env.source, env.sourceSchema, row(1, 1, true).copy(groupKey = "Auth.x", vendor = null))
            env.insert(env.target, env.targetSchema, row(1, 1, true).copy(groupKey = "auth.x", vendor = null))
            val request = env.request(key = listOf("group_key"))
            val targetTables = env.targetTables(listOf("group_key"))
            val preview = run().compare(env.source, env.target, request, targetTables, false)
            assertEquals(1, preview.tables.single().counts.inserts)
            val before = env.exact(env.target, env.targetSchema)

            val e = assertThrows(SyncStopException::class.java) {
                run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)
            }

            assertEquals(Reason.COLLISION, e.reason)
            assertEquals("lingua: 1", e.detail)
            assertEquals(before, env.exact(env.target, env.targetSchema))
            assertEquals(emptyList<Path>(), env.undoFiles())
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a key other than the primary key leaves the primary key to the target and carries the left-out columns`(image: String) {
        Env(image).use { env ->
            val stamp = LocalDateTime.of(2025, 5, 5, 5, 5, 5)
            env.insert(env.target, env.targetSchema, row(1, 1, true).copy(groupKey = "a", vendor = null))
            env.insert(env.source, env.sourceSchema, row(1, 2, true).copy(groupKey = "b", vendor = null))
            env.insert(
                env.source, env.sourceSchema,
                row(7, 3, true).copy(groupKey = "a", vendor = null, text = """{"x": 7}""", updatedAt = stamp),
            )
            val key = listOf("group_key")
            val exclude = setOf("updated_at")
            val request = env.request(key = key, excludeFromCompare = exclude)
            val targetTables = env.targetTables(key, exclude)
            val exactBefore = env.exact(env.target, env.targetSchema)

            val preview = run().compare(env.source, env.target, request, targetTables, false)
            val result = run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)
            val applied = assertInstanceOf(ApplyResult.Applied::class.java, result)

            val after = env.normalized(env.target, env.targetSchema).associateBy { it[1] }
            assertEquals(setOf("a", "b"), after.keys)
            val a = after.getValue("a")
            assertEquals(1L, (a[0] as Number).toLong())
            assertEquals("""{"x": 7}""", a[4])
            assertEquals(stamp, a[8].let { if (it is java.sql.Timestamp) it.toLocalDateTime() else it })
            assertNotEquals(1L, (after.getValue("b")[0] as Number).toLong())

            env.target.createStatement().use { st ->
                undoScript(applied.undoFile).lines().filter { it.isNotBlank() }.forEach { st.execute(it.removeSuffix(";")) }
            }
            assertEquals(exactBefore, env.exact(env.target, env.targetSchema))
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `delete is off by default and an excluded key is not written`(image: String) {
        Env(image).use { env ->
            env.insert(env.source, env.sourceSchema, row(1, 1, true))
            env.insert(env.source, env.sourceSchema, row(2, 1, true))
            env.insert(env.source, env.sourceSchema, row(3, 1, true))
            env.insert(env.target, env.targetSchema, row(3, 2, true))
            env.insert(env.target, env.targetSchema, row(4, 1, true))
            val request = env.request(excluded = mapOf("lingua" to setOf(listOf<Any?>(2L))))
            val targetTables = env.targetTables()
            val preview = run().compare(env.source, env.target, request, targetTables, false)
            assertEquals(1, preview.tables.single().counts.inserts)
            assertEquals(0, preview.tables.single().counts.deletes)

            val result = run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)

            assertInstanceOf(ApplyResult.Applied::class.java, result)
            assertEquals(listOf(1L, 3L, 4L), env.exact(env.target, env.targetSchema).map { it[0] })
            assertEquals(
                env.normalized(env.source, env.sourceSchema).single { it[0] == 3L },
                env.normalized(env.target, env.targetSchema).single { it[0] == 3L },
            )
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a read only target is refused before any read`(image: String) {
        Env(image).use { env ->
            val request = env.request()
            val targetTables = env.targetTables()
            val untouchable = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, _ ->
                throw AssertionError("The connection was used: ${method.name}")
            } as Connection
            val compare = assertThrows(SyncStopException::class.java) {
                run().compare(untouchable, untouchable, request, targetTables, readOnlyTarget = true)
            }
            val apply = assertThrows(SyncStopException::class.java) {
                run().apply(untouchable, untouchable, request, targetTables, true, "x", env.undoDir, CLOCK)
            }
            assertEquals(Reason.READ_ONLY_TARGET, compare.reason)
            assertEquals(Reason.READ_ONLY_TARGET, apply.reason)
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a column missing on the target stops with STRUCTURE naming it`(image: String) {
        Env(image).use { env ->
            env.target.createStatement().use { it.execute("ALTER TABLE `${env.targetSchema}`.lingua DROP COLUMN vendor") }
            val e = assertThrows(SyncStopException::class.java) {
                run().compare(env.source, env.target, env.request(), env.targetTables(), false)
            }
            assertEquals(Reason.STRUCTURE, e.reason)
            assertEquals("lingua.vendor", e.detail)
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `the undo file and its directory are readable only by the owner`(image: String) {
        Env(image).use { env ->
            env.insert(env.source, env.sourceSchema, row(1, 1, true))
            val request = env.request()
            val targetTables = env.targetTables()
            val preview = run().compare(env.source, env.target, request, targetTables, false)
            val result = run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)

            val applied = assertInstanceOf(ApplyResult.Applied::class.java, result)
            assertEquals(env.undoDir.resolve(UNDO_NAME), applied.undoFile)
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(applied.undoFile)))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(env.undoDir)))
            val script = undoScript(applied.undoFile)
            assertTrue(script.startsWith("SET time_zone = '+00:00';\nSTART TRANSACTION;\nDELETE FROM "))
            assertTrue(script.endsWith(";\nCOMMIT;\n"))
        }
    }

    @Test
    fun `the undo script is one transaction`() {
        assertEquals("SET time_zone = '+00:00';\nSTART TRANSACTION;", dialect.undoScriptHeader())
        assertEquals("COMMIT;", dialect.undoScriptFooter())
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a match key with the primary key columns in another order is the primary key`(image: String) {
        Env(image).use { env ->
            for ((c, schema) in listOf(env.source to env.sourceSchema, env.target to env.targetSchema)) {
                c.createStatement().use { it.execute("CREATE TABLE `$schema`.pk2 (a int, b int, c varchar(50), PRIMARY KEY (a, b))") }
            }
            env.source.createStatement().use { it.execute("INSERT INTO `${env.sourceSchema}`.pk2 VALUES (1, 2, 'x'), (3, 4, 'y')") }
            env.target.createStatement().use { it.execute("INSERT INTO `${env.targetSchema}`.pk2 VALUES (3, 4, 'old')") }
            val key = listOf("b", "a")
            fun only(tables: List<SyncTable>) = tables.filter { it.name == "pk2" }
            val sourceTables = only(env.tables(env.source, env.sourceSchema, key))
            val targetTables = only(env.tables(env.target, env.targetSchema, key))
            assertEquals(listOf("c"), sourceTables.single().compare)
            val request = SyncRequest(
                "src", "db", env.sourceSchema, "tgt", "db", env.targetSchema, DEFAULT, sourceTables, emptyMap(),
            )

            val preview = run().compare(env.source, env.target, request, targetTables, false)
            val result = run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)

            assertInstanceOf(ApplyResult.Applied::class.java, result)
            val rows = env.target.createStatement().use { st ->
                st.executeQuery("SELECT a, b, c FROM `${env.targetSchema}`.pk2 ORDER BY a").use { rs ->
                    buildList { while (rs.next()) add(listOf(rs.getInt(1), rs.getInt(2), rs.getString(3))) }
                }
            }
            assertEquals(listOf(listOf(1, 2, "x"), listOf(3, 4, "y")), rows)
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a kept nullable column keeps the target value on update and is NULL on insert`(image: String) {
        Env(image).use { env ->
            env.insert(env.target, env.targetSchema, row(1, 1, true).copy(vendor = "kept", text = """{"v": 1}"""))
            env.insert(env.source, env.sourceSchema, row(1, 1, true).copy(vendor = "from-source", text = """{"v": 2}"""))
            env.insert(env.source, env.sourceSchema, row(2, 1, true).copy(vendor = "new-from-source"))
            val keep = setOf("vendor")
            val request = env.request(excludeFromCompare = keep, keepTarget = keep)
            val targetTables = env.targetTables(excludeFromCompare = keep, keepTarget = keep)

            val preview = run().compare(env.source, env.target, request, targetTables, false)
            val result = run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)
            val applied = assertInstanceOf(ApplyResult.Applied::class.java, result)

            val after = env.exact(env.target, env.targetSchema).associateBy { it[0] }
            assertEquals("kept", after.getValue(1L)[6])
            assertEquals("""{"v": 2}""", after.getValue(1L)[4])
            assertEquals(null, after.getValue(2L)[6])
            assertEquals(1, applied.counts.getValue("lingua").updates)
            assertEquals(1, applied.counts.getValue("lingua").inserts)
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a kept NOT NULL column without default stops with STRUCTURE when there are inserts`(image: String) {
        Env(image).use { env ->
            env.source.createStatement().use { it.execute("ALTER TABLE `${env.sourceSchema}`.lingua ADD COLUMN note varchar(50) NULL") }
            env.target.createStatement().use { it.execute("ALTER TABLE `${env.targetSchema}`.lingua ADD COLUMN note varchar(50) NOT NULL") }
            env.insert(env.source, env.sourceSchema, row(1, 1, true))
            val keep = setOf("note")
            val request = env.request(excludeFromCompare = keep, keepTarget = keep)
            val targetTables = env.targetTables(excludeFromCompare = keep, keepTarget = keep)
            val expected = "lingua.note kept on the target has no default and is NOT NULL"

            val compare = assertThrows(SyncStopException::class.java) {
                run().compare(env.source, env.target, request, targetTables, false)
            }
            assertEquals(Reason.STRUCTURE, compare.reason)
            assertEquals(expected, compare.detail)

            val approved = run().compare(
                env.source, env.target, env.request(excludeFromCompare = keep), env.targetTables(excludeFromCompare = keep), false,
            )
            val apply = assertThrows(SyncStopException::class.java) {
                run().apply(env.source, env.target, request, targetTables, false, approved.fingerprint, env.undoDir, CLOCK)
            }
            assertEquals(Reason.STRUCTURE, apply.reason)
            assertEquals(expected, apply.detail)
            assertEquals(emptyList<List<Any?>>(), env.exact(env.target, env.targetSchema))
            assertEquals(emptyList<Path>(), env.undoFiles())
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a child row whose parent is missing on the target is reported and stops the apply`(image: String) {
        Env(image).use { env ->
            for ((c, schema) in listOf(env.source to env.sourceSchema, env.target to env.targetSchema)) {
                c.createStatement().use {
                    it.execute("CREATE TABLE `$schema`.parent (id int PRIMARY KEY) ENGINE=InnoDB")
                    it.execute(
                        "CREATE TABLE `$schema`.child (id int PRIMARY KEY, parent_id int, " +
                            "FOREIGN KEY (parent_id) REFERENCES `$schema`.parent(id)) ENGINE=InnoDB",
                    )
                }
            }
            env.source.createStatement().use {
                it.execute("INSERT INTO `${env.sourceSchema}`.parent VALUES (5), (6)")
                it.execute("INSERT INTO `${env.sourceSchema}`.child VALUES (1, 5), (2, 5), (3, NULL), (4, 6)")
            }
            env.target.createStatement().use { it.execute("INSERT INTO `${env.targetSchema}`.parent VALUES (6)") }
            val sourceTables = env.tables(env.source, env.sourceSchema).filter { it.name == "child" }
            val targetTables = env.tables(env.target, env.targetSchema).filter { it.name == "child" }
            val request = SyncRequest("src", "db", env.sourceSchema, "tgt", "db", env.targetSchema, DEFAULT, sourceTables, emptyMap())

            val preview = run().compare(env.source, env.target, request, targetTables, false)
            val missing = preview.tables.single().missingParents.single()
            assertEquals(listOf("parent_id"), missing.columns)
            assertEquals("parent", missing.refTable)
            assertEquals(1, missing.count)

            val e = assertThrows(SyncStopException::class.java) {
                run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)
            }
            assertEquals(Reason.MISSING_PARENT, e.reason)
            assertEquals("child -> parent", e.detail)
            val rows = env.target.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM `${env.targetSchema}`.child").use { rs -> rs.next(); rs.getInt(1) }
            }
            assertEquals(0, rows)
            assertEquals(emptyList<Path>(), env.undoFiles())

            env.target.createStatement().use { it.execute("INSERT INTO `${env.targetSchema}`.parent VALUES (5)") }
            val fixed = run().compare(env.source, env.target, request, targetTables, false)
            assertEquals(emptyList<dev.rowcrane.engine.core.sync.MissingParent>(), fixed.tables.single().missingParents)
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a table that references itself is inserted parents first, deleted children first, and the undo restores it`(image: String) {
        Env(image).use { env ->
            for ((c, schema) in listOf(env.source to env.sourceSchema, env.target to env.targetSchema)) {
                c.createStatement().use {
                    it.execute(
                        "CREATE TABLE `$schema`.node (id int PRIMARY KEY, parent_id int, name varchar(50) NOT NULL, " +
                            "FOREIGN KEY (parent_id) REFERENCES `$schema`.node(id)) ENGINE=InnoDB",
                    )
                }
            }
            // Children have lower ids than their parents, so key order alone would break the foreign key. No row
            // references itself: InnoDB checks foreign keys row by row and refuses to delete such a row, so the undo
            // could not remove it (a MySQL limit, covered on PostgreSQL).
            env.source.createStatement().use {
                it.execute(
                    "INSERT INTO `${env.sourceSchema}`.node VALUES " +
                        "(6, NULL, 'root'), (4, 6, 'mid'), (1, 4, 'leaf'), (2, 6, 'leaf2')",
                )
            }
            // A branch the source no longer has, parents with lower ids than their children; 2 moves under 6.
            env.target.createStatement().use {
                it.execute(
                    "INSERT INTO `${env.targetSchema}`.node VALUES " +
                        "(3, NULL, 'old root'), (5, 3, 'old mid'), (8, 5, 'old leaf'), (2, NULL, 'leaf2')",
                )
            }
            fun nodes(c: Connection, schema: String): List<List<Any?>> = c.createStatement().use { st ->
                st.executeQuery("SELECT id, parent_id, name FROM `$schema`.node ORDER BY id").use { rs ->
                    buildList { while (rs.next()) add(listOf(rs.getObject(1), rs.getObject(2), rs.getObject(3))) }
                }
            }
            val sourceTables = env.tables(env.source, env.sourceSchema).filter { it.name == "node" }
            val targetTables = env.tables(env.target, env.targetSchema).filter { it.name == "node" }
            val request = SyncRequest("src", "db", env.sourceSchema, "tgt", "db", env.targetSchema, ALL, sourceTables, emptyMap())
            val before = nodes(env.target, env.targetSchema)

            val preview = run().compare(env.source, env.target, request, targetTables, false)
            val result = run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)

            val applied = assertInstanceOf(ApplyResult.Applied::class.java, result)
            assertEquals(nodes(env.source, env.sourceSchema), nodes(env.target, env.targetSchema))
            assertEquals(dev.rowcrane.engine.core.sync.TableCounts(3, 1, 3), applied.counts.getValue("node"))
            env.target.createStatement().use { st ->
                undoScript(applied.undoFile).lines().filter { it.isNotBlank() }.forEach { st.execute(it.removeSuffix(";")) }
            }
            assertEquals(before, nodes(env.target, env.targetSchema))
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `a failure in the write after the undo file is written rolls back and leaves no undo file`(image: String) {
        Env(image).use { env ->
            env.insert(env.source, env.sourceSchema, row(1, 1, true).copy(text = """{"v": 2}"""))
            env.insert(env.source, env.sourceSchema, row(2, 1, true))
            env.insert(env.target, env.targetSchema, row(1, 1, true).copy(text = """{"v": 1}"""))
            env.target.createStatement().use {
                it.execute(
                    "CREATE TRIGGER `${env.targetSchema}`.stop_update BEFORE UPDATE ON `${env.targetSchema}`.lingua " +
                        "FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'stop'",
                )
            }
            val request = env.request()
            val targetTables = env.targetTables()
            val preview = run().compare(env.source, env.target, request, targetTables, false)
            val before = env.exact(env.target, env.targetSchema)

            assertThrows(java.sql.SQLException::class.java) {
                run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)
            }

            assertEquals(before, env.exact(env.target, env.targetSchema))
            assertEquals(emptyList<Path>(), env.undoFiles())
        }
    }

    @ParameterizedTest
    @MethodSource("latestImage")
    fun `the session lock wait timeout is the same after the apply`(image: String) {
        Env(image).use { env ->
            fun timeout() = env.target.createStatement().use { st ->
                st.executeQuery("SELECT @@SESSION.innodb_lock_wait_timeout").use { rs -> rs.next(); rs.getLong(1) }
            }
            env.target.createStatement().use { it.execute("SET SESSION innodb_lock_wait_timeout = 37") }
            env.insert(env.source, env.sourceSchema, row(1, 1, true))
            env.insert(env.target, env.targetSchema, row(9, 1, true))
            val request = env.request()
            val targetTables = env.targetTables()
            val preview = run().compare(env.source, env.target, request, targetTables, false)
            assertEquals(37L, timeout())

            env.other.autoCommit = false
            env.other.createStatement().use { it.executeQuery("SELECT * FROM `${env.targetSchema}`.lingua FOR UPDATE").close() }
            val locked = try {
                SyncRun(dialect, lockTimeoutMillis = 1000)
                    .apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)
            } finally {
                env.other.rollback()
            }
            assertEquals(ApplyResult.LockTimeout, locked)
            assertEquals(37L, timeout())

            val applied = run().apply(env.source, env.target, request, targetTables, false, preview.fingerprint, env.undoDir, CLOCK)
            assertInstanceOf(ApplyResult.Applied::class.java, applied)
            assertEquals(37L, timeout())
        }
    }
}
