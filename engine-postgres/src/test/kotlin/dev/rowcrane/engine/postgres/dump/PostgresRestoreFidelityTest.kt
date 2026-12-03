package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.FileStamp
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.postgres.PostgresIdentifiers
import dev.rowcrane.engine.postgres.PostgresServers
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The same Rowcrane dump restored by Rowcrane (`intoEmptyDatabase`) and by `psql -v ON_ERROR_STOP=1` must give the
 * same structure, rows and sequence values, on every image. The file is read, never written.
 */
class PostgresRestoreFidelityTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        private val NO_RESTORE_PROGRESS = object : RestoreProgress {
            override fun phase(name: String) {}
            override fun statement(kind: String, objectName: String?) {}
            override fun table(name: String, index: Int, total: Int) {}
            override fun rows(count: Long) {}
            override fun read(compressedBytes: Long, totalCompressedBytes: Long) {}
        }

        private val NEVER = object : CancelToken {
            override val cancelled: Boolean = false
        }

        private val NO_ORPHANS = OrphanDecider { emptyMap() }

        /** The `PostgresDumpFidelityTest.FIXTURE` database, one per image. */
        private val sources = ConcurrentHashMap<String, String>()

        private fun source(image: String): String = sources.computeIfAbsent(image) {
            val database = PostgresServers.emptyDatabase(image)
            PostgresServers.connect(image, database).use { it.createStatement().use { st -> st.execute(PostgresDumpFidelityTest.FIXTURE) } }
            database
        }
    }

    /** Dumps the fixture with [options], restores the file with Rowcrane and with psql, and compares the two. */
    private fun assertSameRestore(image: String, dir: Path, options: DumpOptions) {
        val file = dir.resolve("dump.sql.gz")
        PostgresDumpFidelityTest.dumpTo(image, source(image), options, file)
        val inventory = PostgresDumpReader.inventory(file)
        val sql = PostgresDumpFidelityTest.gunzip(file)
        val stampBefore = FileStamp.of(file)
        val bytesBefore = Files.readAllBytes(file)

        val fromPsql = DumpTestSupport.restore(image, sql)
        val fromRowcrane = PostgresServers.emptyDatabase(image)
        try {
            PostgresServers.connect(image, fromRowcrane).use {
                PostgresRestore.intoEmptyDatabase(it, file, inventory, NO_RESTORE_PROGRESS, NEVER, NO_ORPHANS, Clock.systemUTC())
            }

            assertEquals(DumpTestSupport.model(image, fromPsql), DumpTestSupport.model(image, fromRowcrane))
            val tables = inventory.tables.map { PostgresIdentifiers.qualified(it) }
            assertTrue(tables.isNotEmpty())
            assertEquals(DumpTestSupport.checksums(image, fromPsql, tables), DumpTestSupport.checksums(image, fromRowcrane, tables))
            assertEquals(DumpTestSupport.sequenceValues(image, fromPsql), DumpTestSupport.sequenceValues(image, fromRowcrane))

            // The rows of each COPY block of the inventory are the rows of the restored table; a table without a block is empty.
            val counts = DumpTestSupport.counts(image, fromRowcrane, tables)
            val expected = tables.associateWith { "0" }.toMutableMap()
            for (copy in inventory.copies) expected[PostgresIdentifiers.qualified(copy.table)] = copy.rows.toString()
            assertEquals(expected, counts)
            assertEquals(DumpTestSupport.counts(image, fromPsql, tables), counts)

            assertEquals(stampBefore, FileStamp.of(file))
            assertTrue(bytesBefore.contentEquals(Files.readAllBytes(file)), "the dump file was modified")
        } finally {
            DumpTestSupport.drop(image, fromPsql, fromRowcrane)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the fixture dump restored by Rowcrane equals the same file restored by psql with ON_ERROR_STOP`(image: String, @TempDir dir: Path) {
        assertSameRestore(image, dir, DumpTestSupport.ALL)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table selection of two tables restores the same by Rowcrane and by psql`(image: String, @TempDir dir: Path) {
        val selection = setOf(TableRef("core", "accounts"), TableRef("app", "tickets"))
        assertSameRestore(image, dir, DumpOptions(DumpContent.STRUCTURE_AND_DATA, selection, emptySet()))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump with one table without its data restores the same by Rowcrane and by psql`(image: String, @TempDir dir: Path) {
        assertSameRestore(image, dir, DumpOptions(DumpContent.STRUCTURE_AND_DATA, null, setOf(TableRef("app", "notes"))))
    }
}
