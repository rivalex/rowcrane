package dev.rowcrane.engine.postgres.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.sync.ApplyResult
import dev.rowcrane.engine.core.sync.Operation
import dev.rowcrane.engine.core.sync.SyncRequest
import dev.rowcrane.engine.core.sync.SyncRun
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.postgres.PostgresIntrospector
import dev.rowcrane.engine.postgres.PostgresServers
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
import org.junit.jupiter.params.provider.MethodSource

/** The undo script restores timestamps exactly whatever the JVM default zone and the session time zone. */
class PostgresSyncTimeZoneTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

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
    @MethodSource("images")
    fun `the undo script restores timestamp and timestamptz whatever the JVM zone and the session time zone`(image: String) {
        runWithJvmZone("Europe/Rome") {
            val sourceSchema = "s_" + UUID.randomUUID().toString().replace("-", "")
            val targetSchema = "t_" + UUID.randomUUID().toString().replace("-", "")
            val source = PostgresServers.rawConnection(image)
            val target = PostgresServers.rawConnection(image)
            val undoConnection = PostgresServers.rawConnection(image)
            val reader = PostgresServers.rawConnection(image)
            try {
                for ((c, schema) in listOf(source to sourceSchema, target to targetSchema)) {
                    c.createStatement().use {
                        it.execute("CREATE SCHEMA $schema")
                        it.execute("CREATE TABLE $schema.ev (id bigint PRIMARY KEY, ts timestamp(6), tz timestamptz(6))")
                    }
                }
                // Row 2 holds a wall-clock value that exists twice (autumn overlap) in Rome.
                val original = listOf(
                    Triple(1, "2024-06-15 12:34:56.123456", "2024-06-15 12:34:56.123456+00"),
                    Triple(2, "2026-10-25 02:30:00.250000", "2026-10-25 00:30:00.250000+00"),
                )
                for ((id, ts, tz) in original) {
                    target.createStatement().use {
                        it.execute("INSERT INTO $targetSchema.ev VALUES ($id, '$ts', '$tz')")
                    }
                    source.createStatement().use {
                        it.execute("INSERT INTO $sourceSchema.ev VALUES ($id, '2030-01-01 00:00:00', '2030-01-01 00:00:00+00')")
                    }
                }
                val before = read(reader, targetSchema)

                val request = SyncRequest(
                    "src", "db", sourceSchema, "tgt", "db", targetSchema,
                    setOf(Operation.INSERT, Operation.UPDATE), tables(source, sourceSchema), emptyMap(),
                )
                val targetTables = tables(target, targetSchema)
                val run = SyncRun(PostgresSyncDialect)
                val preview = run.compare(source, target, request, targetTables, false)
                val undoDir = Files.createTempDirectory("rowcrane-undo").resolve("undo")
                val result = run.apply(source, target, request, targetTables, false, preview.fingerprint, undoDir, CLOCK)
                val applied = assertInstanceOf(ApplyResult.Applied::class.java, result)
                assertEquals(
                    List(2) { listOf("2030-01-01 00:00:00", "2030-01-01 00:00:00+00") },
                    read(reader, targetSchema).map { it.drop(1) },
                )

                undoConnection.createStatement().use { it.execute("SET TIME ZONE 'UTC'") }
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

    /** The stored values as text in a UTC session, which is exact for both types. */
    private fun read(connection: Connection, schema: String): List<List<String>> {
        connection.createStatement().use { it.execute("SET TIME ZONE 'UTC'") }
        return connection.createStatement().use { st ->
            st.executeQuery("SELECT id::text, ts::text, tz::text FROM $schema.ev ORDER BY id").use { rs ->
                buildList { while (rs.next()) add(List(3) { rs.getString(it + 1) }) }
            }
        }
    }

    private fun tables(connection: Connection, schema: String): List<SyncTable> {
        val metadata = Target("t-$schema", schema, Engine.POSTGRESQL, SafetyMetadata(readOnly = false))
        val model = PostgresIntrospector(JdbcDbSession(metadata, connection)).introspect(setOf(schema))
        return model.schemas.single().tables.map { PostgresSyncDialect.syncTable(it, listOf("id"), emptySet(), emptySet()) }
    }
}
