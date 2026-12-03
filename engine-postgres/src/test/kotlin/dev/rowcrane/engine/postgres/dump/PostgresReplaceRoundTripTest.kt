package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreResult
import dev.rowcrane.engine.postgres.PostgresServers
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Round trip of the replace mode: the tables of a modified copy replace the same tables of the original, then the
 * backup written by that replace brings the original back, in structure, rows and sequences.
 */
class PostgresReplaceRoundTripTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        private val TICKETS = TableRef("app", "tickets")
        private val NOTES = TableRef("app", "notes")
        private val ALL_TABLES = listOf("core.accounts", "app.tickets", "app.notes", "app.audit")
        private val REPLACED = listOf("app.tickets", "app.notes")
        private val KEPT = listOf("core.accounts", "app.audit")

        /**
         * The fidelity fixture without its chained views (replace mode refuses a view over a replaced table), plus a
         * kept table that points at `app.tickets` (a ticket id the modified copy keeps) and a view on that kept table.
         */
        private val ORIGINAL: String = PostgresDumpFidelityTest.FIXTURE + """
            DROP VIEW app.v_a;
            DROP VIEW app.v_b;
            DROP VIEW app.v_c;
            CREATE TABLE app.audit (
              id serial PRIMARY KEY,
              ticket_id bigint CONSTRAINT audit_ticket_fkey REFERENCES app.tickets (id),
              what text
            );
            INSERT INTO app.audit (ticket_id, what) SELECT id, 'audit ' || id FROM app.tickets WHERE id <= 300;
            CREATE VIEW app.v_audit AS SELECT id, what FROM app.audit;
        """

        /** Rows added, changed and removed in the two tables to replace; the tickets the audit rows use stay. */
        private const val MODIFICATION = """
            UPDATE app.tickets SET title = title || ' changed', qty = coalesce(qty, 0) + 1 WHERE id <= 400;
            DELETE FROM app.notes WHERE ticket_id > 20000;
            DELETE FROM app.tickets WHERE id > 20000;
            INSERT INTO app.tickets (account_id, title, qty) VALUES (1, 'new ticket', 7), (2, 'another new ticket', NULL);
            UPDATE app.notes SET body = upper(body) WHERE id % 3 = 0;
            DELETE FROM app.notes WHERE id % 10 = 0;
            INSERT INTO app.notes (ticket_id, body) SELECT id, 'note of new ticket' FROM app.tickets WHERE title LIKE '%new ticket';
        """
    }

    @TempDir
    lateinit var dir: Path

    private object Quiet : RestoreProgress {
        override fun phase(name: String) {}
        override fun statement(kind: String, objectName: String?) {}
        override fun table(name: String, index: Int, total: Int) {}
        override fun rows(count: Long) {}
        override fun read(compressedBytes: Long, totalCompressedBytes: Long) {}
    }

    private fun keys(image: String, database: String): List<String> =
        PostgresServers.connect(image, database).use { c ->
            c.createStatement().use { st ->
                st.executeQuery(
                    "SELECT conrelid::regclass || '.' || conname || ' -> ' || confrelid::regclass || ':' || convalidated " +
                        "FROM pg_constraint WHERE contype = 'f' ORDER BY 1",
                ).use { rs ->
                    val out = ArrayList<String>()
                    while (rs.next()) out.add(rs.getString(1))
                    out
                }
            }
        }

    private fun viewDefinition(image: String, database: String): String? =
        PostgresServers.connect(image, database).use { DumpTestSupport.scalar(it, "SELECT pg_get_viewdef('app.v_audit'::regclass)") }

    private fun replace(image: String, target: String, file: Path, backup: Path): RestoreResult {
        val inventory = PostgresDumpReader.inventory(file)
        return PostgresServers.connect(image, target).use {
            PostgresRestore.replaceTables(
                it, target, file, inventory, backup, "test", Quiet, DumpTestSupport.NEVER, OrphanDecider { orphans ->
                    assertTrue(orphans.isEmpty(), "the modified copy keeps every row the kept tables use: $orphans")
                    emptyMap()
                },
                Clock.systemUTC(),
            )
        }
    }

    private fun roundTrip(image: String, content: DumpContent) {
        val original = DumpTestSupport.database(image, ORIGINAL)
        val modified = DumpTestSupport.database(image, ORIGINAL + MODIFICATION)
        try {
            val file = dir.resolve("dump.sql.gz")
            PostgresDumpFidelityTest.dumpTo(
                image, modified, DumpOptions(content, setOf(TICKETS, NOTES), emptySet(), keepForeignKeysToUnselected = true), file,
            )
            val modelBefore = DumpTestSupport.model(image, original)
            val checksumsBefore = DumpTestSupport.checksums(image, original, ALL_TABLES)
            val sequencesBefore = DumpTestSupport.sequenceValues(image, original)
            val fromModified = DumpTestSupport.checksums(image, modified, ALL_TABLES)
            assertTrue(
                REPLACED.all { checksumsBefore.getValue(it) != fromModified.getValue(it) },
                "the modification must change both replaced tables",
            )

            // Leg 1: the modified tables replace the original ones, the kept tables are left alone.
            val backup = dir.resolve("backup.sql.gz")
            val viewBefore = viewDefinition(image, original)
            val result = replace(image, original, file, backup)
            assertEquals(backup, result.backup)
            assertTrue(Files.exists(result.backup!!))
            val replaced = DumpTestSupport.checksums(image, original, ALL_TABLES)
            for (table in REPLACED) assertEquals(fromModified.getValue(table), replaced.getValue(table), table)
            for (table in KEPT) assertEquals(checksumsBefore.getValue(table), replaced.getValue(table), table)
            assertEquals(viewBefore, viewDefinition(image, original), "the view on a kept table is untouched")
            val keys = keys(image, original)
            assertTrue("app.audit.audit_ticket_fkey -> app.tickets:true" in keys, keys.toString())
            assertTrue(keys.any { it.startsWith("app.tickets.") && it.endsWith(" -> core.accounts:true") }, keys.toString())

            // Leg 2: the backup of leg 1 brings the original back.
            val secondBackup = dir.resolve("backup2.sql.gz")
            val second = replace(image, original, backup, secondBackup)
            assertEquals(secondBackup, second.backup)
            assertTrue(Files.exists(second.backup!!))
            assertEquals(modelBefore, DumpTestSupport.model(image, original))
            assertEquals(checksumsBefore, DumpTestSupport.checksums(image, original, ALL_TABLES))
            assertEquals(sequencesBefore, DumpTestSupport.sequenceValues(image, original))
        } finally {
            DumpTestSupport.drop(image, original, modified)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump with structure replaces two tables and the backup brings the original back`(image: String) =
        roundTrip(image, DumpContent.STRUCTURE_AND_DATA)

    @ParameterizedTest
    @MethodSource("images")
    fun `a data-only dump replaces two tables and the backup brings the original back`(image: String) =
        roundTrip(image, DumpContent.DATA)
}
