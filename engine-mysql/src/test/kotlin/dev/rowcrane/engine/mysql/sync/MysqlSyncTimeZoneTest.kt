package dev.rowcrane.engine.mysql.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.sync.ApplyResult
import dev.rowcrane.engine.core.sync.Operation
import dev.rowcrane.engine.core.sync.SyncRequest
import dev.rowcrane.engine.core.sync.SyncRun
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.mysql.MysqlIntrospector
import dev.rowcrane.engine.mysql.MysqlServers
import java.nio.file.Files
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.UUID
import java.util.zip.GZIPInputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * The sync writes DATETIME and TIMESTAMP exactly, and its undo script restores them exactly, whatever the JVM default
 * zone and the session time zone. The connections carry no time zone property, as in the plugin.
 */
class MysqlSyncTimeZoneTest {

    companion object {
        /** Every image, with the server's own session zone and with a session zone that is neither UTC nor the JVM zone. */
        @JvmStatic
        fun cases(): List<Arguments> = MysqlServers.images.flatMap { image ->
            listOf(Arguments.of(image, null), Arguments.of(image, "+05:00"))
        }

        private val CLOCK = Clock.fixed(Instant.parse("2026-10-31T10:11:12Z"), ZoneOffset.UTC)
    }

    private fun runWithJvmZone(zone: String, block: () -> Unit) {
        val saved = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        try {
            block()
        } finally {
            TimeZone.setDefault(saved)
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    fun `apply and the undo script write datetime and timestamp exactly under a Rome JVM`(image: String, sessionZone: String?) {
        runWithJvmZone("Europe/Rome") {
            val sourceSchema = "s_" + UUID.randomUUID().toString().replace("-", "")
            val targetSchema = "t_" + UUID.randomUUID().toString().replace("-", "")
            val source = MysqlServers.rawConnection(image)
            val target = MysqlServers.rawConnection(image)
            val undoConnection = MysqlServers.rawConnection(image)
            val reader = MysqlServers.rawConnection(image)
            try {
                for ((c, schema) in listOf(source to sourceSchema, target to targetSchema)) {
                    c.createStatement().use {
                        it.execute("CREATE DATABASE `$schema`")
                        it.execute(
                            "CREATE TABLE `$schema`.ev (id bigint PRIMARY KEY, dt datetime(6) NULL, ts timestamp(6) NULL DEFAULT NULL)",
                        )
                    }
                }
                // All values are written by the UTC session of the reader. The TIMESTAMP values are instants (UTC
                // wall clocks); the DATETIME of row 2 is a wall clock that exists twice in Rome (autumn overlap), as
                // is the UTC reading of the TIMESTAMP of source row 2.
                reader.createStatement().use { it.execute("SET time_zone = '+00:00'") }
                val original = listOf(
                    Triple(1, "2024-06-15 12:34:56.123456", "2024-06-15 10:34:56.123456"),
                    Triple(2, "2026-10-25 02:30:00.250000", "2026-12-31 22:59:59.999999"),
                    Triple(3, "2024-01-15 08:00:00.000001", "2024-01-15 07:00:00.000001"),
                )
                val synced = listOf(
                    Triple(1, "2030-07-01 12:00:00.500000", "2030-07-01 12:00:00.500000"),
                    Triple(2, "2026-10-25 02:30:00.750000", "2026-10-25 02:30:00.750000"),
                    Triple(3, "2024-02-02 02:02:02.000002", "2024-02-02 02:02:02.000002"),
                )
                reader.createStatement().use { st ->
                    for ((id, dt, ts) in original) st.execute("INSERT INTO `$targetSchema`.ev VALUES ($id, '$dt', '$ts')")
                    for ((id, dt, ts) in synced) st.execute("INSERT INTO `$sourceSchema`.ev VALUES ($id, '$dt', '$ts')")
                }
                val before = read(reader, targetSchema)
                if (sessionZone != null) {
                    for (c in listOf(source, target, undoConnection)) {
                        c.createStatement().use { it.execute("SET time_zone = '$sessionZone'") }
                    }
                }
                val sourceZone = zone(source)
                val targetZone = zone(target)

                val request = SyncRequest(
                    "src", "db", sourceSchema, "tgt", "db", targetSchema,
                    setOf(Operation.INSERT, Operation.UPDATE), tables(source, sourceSchema), emptyMap(),
                )
                val targetTables = tables(target, targetSchema)
                val run = SyncRun(MysqlSyncDialect)
                val preview = run.compare(source, target, request, targetTables, false)
                assertEquals(sourceZone, zone(source))
                assertEquals(targetZone, zone(target))

                val undoDir = Files.createTempDirectory("rowcrane-undo").resolve("undo")
                val result = run.apply(source, target, request, targetTables, false, preview.fingerprint, undoDir, CLOCK)
                val applied = assertInstanceOf(ApplyResult.Applied::class.java, result)
                assertEquals(sourceZone, zone(source))
                assertEquals(targetZone, zone(target))
                assertEquals(synced.map { listOf(it.first.toString(), it.second, it.third) }, read(reader, targetSchema))

                // The undo script is run by a client whose session zone is not pinned by the sync.
                val script = GZIPInputStream(Files.newInputStream(applied.undoFile)).use { String(it.readBytes(), Charsets.UTF_8) }
                undoConnection.createStatement().use { st ->
                    script.lines().filter { it.isNotBlank() }.forEach { st.execute(it.removeSuffix(";")) }
                }
                assertEquals(before, read(reader, targetSchema))
            } finally {
                listOf(source, target, undoConnection, reader).forEach { runCatching { it.close() } }
            }
        }
    }

    private fun zone(connection: Connection): String =
        connection.createStatement().use { st ->
            st.executeQuery("SELECT @@SESSION.time_zone").use { rs -> rs.next(); rs.getString(1) }
        }

    /** The stored values as text in a UTC session, which is exact for both types. */
    private fun read(connection: Connection, schema: String): List<List<String>> {
        connection.createStatement().use { it.execute("SET time_zone = '+00:00'") }
        return connection.createStatement().use { st ->
            st.executeQuery("SELECT CAST(id AS CHAR), CAST(dt AS CHAR), CAST(ts AS CHAR) FROM `$schema`.ev ORDER BY id").use { rs ->
                buildList { while (rs.next()) add(List(3) { rs.getString(it + 1) }) }
            }
        }
    }

    private fun tables(connection: Connection, schema: String): List<SyncTable> {
        val metadata = Target("t-$schema", schema, Engine.MYSQL, SafetyMetadata(readOnly = false), schema)
        val model = MysqlIntrospector(JdbcDbSession(metadata, connection)).introspect(setOf(schema))
        return model.schemas.single().tables.map { MysqlSyncDialect.syncTable(it, listOf("id"), emptySet(), emptySet()) }
    }
}
