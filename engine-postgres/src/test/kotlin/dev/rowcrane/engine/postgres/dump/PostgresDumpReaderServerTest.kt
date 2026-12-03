package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.postgres.PostgresIdentifiers
import dev.rowcrane.engine.postgres.PostgresServers
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.Stream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * The reader on the dumps the writer produces for the shared fixture, on every image: what the inventory lists is what
 * the source database holds, and `read` visits every statement of the inventory.
 */
class PostgresDumpReaderServerTest {

    companion object {
        @JvmStatic
        fun cases(): Stream<Arguments> = PostgresServers.images.stream().flatMap { image ->
            DumpContent.entries.stream().map { Arguments.of(image, it) }
        }

        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        private val sources = ConcurrentHashMap<String, String>()

        /** One source database per image, never dropped (the containers end with the test JVM). */
        private fun source(image: String): String = sources.computeIfAbsent(image) {
            val database = PostgresServers.emptyDatabase(image)
            PostgresServers.connect(image, database).use { it.createStatement().use { st -> st.execute(PostgresDumpFidelityTest.FIXTURE) } }
            database
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an inventory cancelled after the first MiB of a 5 MiB dump throws RestoreCancelledException`(image: String, @TempDir dir: Path) {
        val database = DumpTestSupport.database(
            image,
            "CREATE TABLE big (id int, a text); " +
                "INSERT INTO big SELECT g, md5(random()::text) || md5(random()::text) || md5(random()::text) || md5(random()::text) " +
                "FROM generate_series(1, 100000) g;",
        )
        try {
            val file = dir.resolve("big.sql.gz")
            PostgresDumpFidelityTest.dumpTo(image, database, DumpTestSupport.ALL, file)
            assertTrue(Files.size(file) >= 5L * 1024 * 1024, "the fixture is " + Files.size(file) + " bytes")
            // The first check (at the first MiB) says no, the next one says yes.
            val polls = AtomicInteger()
            val token = object : CancelToken {
                override val cancelled: Boolean get() = polls.incrementAndGet() > 1
            }
            assertThrows(RestoreCancelledException::class.java) { PostgresDumpReader.inventory(file, token) }
            assertEquals(2, polls.get())
        } finally {
            DumpTestSupport.drop(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    fun `the inventory of a dump lists what the source database holds`(image: String, content: DumpContent, @TempDir dir: Path) {
        val database = source(image)
        val file = dir.resolve("d.sql.gz")
        PostgresDumpFidelityTest.dumpTo(image, database, DumpOptions(content, null, emptySet()), file)
        val inventory = PostgresDumpReader.inventory(file)

        val model = DumpTestSupport.model(image, database)
        val tables = model.schemas.flatMap { s -> s.tables.map { TableRef(s.name, it.name) } }
        val views = model.schemas.flatMap { s -> s.views.map { TableRef(s.name, it.name) } }
        val sequences = model.schemas.flatMap { s -> s.sequences.map { TableRef(s.name, it.name) } }
        val withStructure = content != DumpContent.DATA
        val withData = content != DumpContent.STRUCTURE

        assertEquals(content, inventory.header.content)
        assertEquals(if (withStructure) tables.toSet() else emptySet(), inventory.tables.toSet())
        assertEquals(if (withStructure) views.toSet() else emptySet(), inventory.views.toSet())
        assertEquals(if (withStructure) sequences.toSet() else emptySet(), inventory.sequences.toSet())
        assertEquals(tables.size.takeIf { withStructure } ?: 0, inventory.tables.size)
        if (withStructure) {
            assertEquals(setOf("core", "app"), inventory.schemas.toSet())
            assertTrue(inventory.extensions.any { it.name == "citext" }, inventory.extensions.toString())
            assertEquals(
                model.schemas.flatMap { s -> s.tables.flatMap { t -> t.foreignKeys.map { Triple(it.name, TableRef(s.name, t.name), TableRef(it.refSchema, it.refTable)) } } }.toSet(),
                inventory.foreignKeys.map { Triple(it.name, it.table, it.referenced) }.toSet(),
            )
        }

        if (withData) {
            val quoted = tables.associateWith { PostgresIdentifiers.qualified(it) }
            val counts = DumpTestSupport.counts(image, database, quoted.values.toList())
            val expected = tables.associateWith { counts.getValue(quoted.getValue(it)) }
            assertEquals(expected, inventory.copies.associate { it.table to it.rows.toString() })
            assertTrue(inventory.copies.all { it.rows > 0 }, inventory.copies.toString())
        } else {
            assertTrue(inventory.copies.isEmpty())
        }

        val visited = ArrayList<DumpStatement>()
        val copyRows = HashMap<TableRef, Long>()
        PostgresDumpReader.read(
            file,
            inventory,
            { visited.add(it) },
            { statement, stream ->
                visited.add(statement)
                var rows = 0L
                val chunk = ByteArray(16 * 1024)
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    for (i in 0 until n) if (chunk[i] == '\n'.code.toByte()) rows++
                }
                copyRows[statement.table!!] = rows
            },
            { _, _ -> },
        )
        assertEquals(inventory.statements, visited.size)
        assertEquals(inventory.copies.associate { it.table to it.rows }, copyRows)
        assertEquals(inventory.copies.map { it.line }, visited.filter { it.kind == StatementKind.COPY }.map { it.line })
    }
}
