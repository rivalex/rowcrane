package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class RestoreMessagesTest {
    private val table = TableRef("public", "orders")

    @Test
    fun `a blocker has a key per kind and its names joined`() {
        BlockerKind.entries.forEach { kind ->
            val text = RestoreMessages.blocker(RestoreBlocker(kind, listOf("a", "b")))
            assertEquals("restore.blocker." + kind.name.lowercase().replace('_', '.'), text.key)
            assertEquals(listOf("a, b"), text.args)
        }
        assertEquals("restore.blocker.database.exists", RestoreMessages.blocker(RestoreBlocker(BlockerKind.DATABASE_EXISTS, emptyList())).key)
        assertEquals(listOf(""), RestoreMessages.blocker(RestoreBlocker(BlockerKind.DATABASE_EXISTS, emptyList())).args)
    }

    @Test
    fun `every blocker key is different`() {
        val keys = BlockerKind.entries.map { RestoreMessages.blocker(RestoreBlocker(it, emptyList())).key }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `a format failure has the line and the reason`() {
        val text = RestoreMessages.failure(RestoreFormatException(12, FormatReason.TRUNCATED, "SELECT secret"))
        assertEquals(MessageText("restore.failure.format", listOf("12", "TRUNCATED")), text)
    }

    @Test
    fun `a blocked failure lists the kinds and names`() {
        val text = RestoreMessages.failure(
            RestoreBlockedException(listOf(RestoreBlocker(BlockerKind.VIEW_EXISTS, listOf("v1", "v2")), RestoreBlocker(BlockerKind.NAME_TAKEN, emptyList()))),
        )
        assertEquals(MessageText("restore.failure.blocked", listOf("VIEW_EXISTS (v1, v2); NAME_TAKEN")), text)
    }

    @Test
    fun `cancelled, aborted and uncertain commit have no arguments`() {
        assertEquals(MessageText("restore.failure.cancelled", emptyList()), RestoreMessages.failure(RestoreCancelledException()))
        assertEquals(MessageText("restore.failure.aborted", emptyList()), RestoreMessages.failure(RestoreAbortedException()))
        assertEquals(MessageText("restore.failure.commit.uncertain", emptyList()), RestoreMessages.failure(RestoreCommitUncertainException()))
    }

    @Test
    fun `the blockers of the staged restore have their own keys and the names joined`() {
        val kinds = listOf(
            BlockerKind.COLLATION_UNAVAILABLE to "restore.blocker.collation.unavailable",
            BlockerKind.STATEMENT_TOO_LARGE to "restore.blocker.statement.too.large",
            BlockerKind.STAGING_NOT_POSSIBLE to "restore.blocker.staging.not.possible",
            BlockerKind.REPLACE_NOT_SUPPORTED to "restore.blocker.replace.not.supported",
            BlockerKind.TRIGGER_PRESENT to "restore.blocker.trigger.present",
            BlockerKind.ROUTINE_OR_EVENT_PRESENT to "restore.blocker.routine.or.event.present",
        )
        kinds.forEach { (kind, key) ->
            assertEquals(MessageText(key, listOf("x, y, z")), RestoreMessages.blocker(RestoreBlocker(kind, listOf("x", "y", "z"))))
        }
    }

    @Test
    fun `every format reason has a different key made from its name`() {
        val texts = FormatReason.entries.map { RestoreMessages.formatReason(it) }
        assertEquals(FormatReason.entries.size, texts.map { it.key }.toSet().size)
        assertEquals(MessageText("restore.format.reason.qualified.name", emptyList()), RestoreMessages.formatReason(FormatReason.QUALIFIED_NAME))
        assertEquals(MessageText("restore.format.reason.executable.comment", emptyList()), RestoreMessages.formatReason(FormatReason.EXECUTABLE_COMMENT))
        assertEquals(MessageText("restore.format.reason.client.command", emptyList()), RestoreMessages.formatReason(FormatReason.CLIENT_COMMAND))
        assertEquals(MessageText("restore.format.reason.not.gzip", emptyList()), RestoreMessages.formatReason(FormatReason.NOT_GZIP))
    }

    @Test
    fun `an uncertain swap names the tables and the scratch databases`() {
        val e = RestoreSwapUncertainException(listOf(table, TableRef(null, "users")), listOf("rc_a", "rc_b"))
        assertEquals(MessageText("restore.error.swap_uncertain", listOf("public.orders, users", "rc_a, rc_b")), RestoreMessages.failure(e))
        assertEquals(listOf(RestoreMessages.failure(e)), RestoreMessages.failureLines(e))
        assertEquals(Severity.ERROR, RestoreMessages.severity(e))
        assertTrue(e.message!!.contains("public.orders, users") && e.message!!.contains("rc_a, rc_b"))
    }

    @Test
    fun `a lock timeout lists the tables`() {
        val text = RestoreMessages.failure(RestoreLockTimeoutException(listOf(table, TableRef(null, "users"))))
        assertEquals(MessageText("restore.failure.lock.timeout", listOf("public.orders, users")), text)
    }

    @Test
    fun `a statement failure may carry the server message`() {
        val text = RestoreMessages.failure(RestoreStatementException(7, "CREATE TABLE", "orders", "42P07", "already exists", null, null))
        assertEquals(
            MessageText("restore.failure.statement", listOf("7", "CREATE TABLE", "orders", "42P07", "", "", "already exists")),
            text,
        )
    }

    @Test
    fun `a statement failure with a condition and a constraint has no server message`() {
        val text = RestoreMessages.failure(RestoreStatementException(9, "ALTER TABLE", null, "23503", null, "foreign key violation", "fk_a"))
        assertEquals(
            listOf("9", "ALTER TABLE", "", "23503", "foreign key violation", "fk_a", ""),
            text.args,
        )
    }

    @Test
    fun `a data failure has only the fields of the exception`() {
        val e = RestoreDataException(table, 5, 130, "email", "23505", "unique violation", "orders_email_key")
        assertEquals(
            MessageText(
                "restore.failure.data",
                listOf("public.orders", "5", "130", "email", "23505", "unique violation", "orders_email_key"),
            ),
            RestoreMessages.failure(e),
        )
    }

    @Test
    fun `a data failure whose fields hold no value has no text outside its fields`() {
        val e = RestoreDataException(table, null, null, null, null, null, null)
        val text = RestoreMessages.failure(e)
        assertEquals(listOf("public.orders", "", "", "", "", "", ""), text.args)
        assertTrue(text.args.none { e.message!!.contains(it) && it.length > "public.orders".length })
        assertFalse(text.args.any { it.contains("Restore stopped") || it.contains("data error") })
    }

    @Test
    fun `a backup mismatch has the table and both counts`() {
        val text = RestoreMessages.failure(RestoreBackupMismatchException(table, 10, 9))
        assertEquals(MessageText("restore.failure.backup.mismatch", listOf("public.orders", "10", "9")), text)
    }

    private fun outcome(choice: OrphanChoice) =
        OrphanOutcome(OrphanForeignKey("fk", table, TableRef("public", "b"), 3), choice, 0)

    @Test
    fun `a result without a backup has only the summary`() {
        val lines = RestoreMessages.success(RestoreResult("shop", 40, 3, 1200, emptyList(), null, 2500), 5)
        assertEquals(listOf(MessageText("restore.success.summary", listOf("shop", "5", "3", "1200", "2.5"))), lines)
    }

    @Test
    fun `the summary counts the tables that received rows`() {
        val result = RestoreResult("shop", 40, 6, 5, emptyList(), null, 0, tablesWithData = 1)
        assertEquals(listOf(MessageText("restore.success.summary", listOf("shop", "12", "1", "5", "0.0"))), RestoreMessages.success(result, 12))
    }

    @Test
    fun `a result with a backup is a replace summary and carries the path on its own line`() {
        val result = RestoreResult("shop", 40, 3, 1200, emptyList(), Path.of("/home/u/.rowcrane/backups/b.sql.gz"), 100)
        assertEquals(
            listOf(
                MessageText("restore.success.summary.replace", listOf("shop", "3", "3", "1200", "0.1")),
                MessageText("restore.success.backup.line", listOf("/home/u/.rowcrane/backups/b.sql.gz")),
            ),
            RestoreMessages.success(result, 3),
        )
    }

    @Test
    fun `a result has one line per orphan choice count`() {
        val orphans = listOf(
            outcome(OrphanChoice.SKIP_FOREIGN_KEY), outcome(OrphanChoice.SKIP_FOREIGN_KEY), outcome(OrphanChoice.SKIP_FOREIGN_KEY),
            outcome(OrphanChoice.NOT_VALID), outcome(OrphanChoice.DELETE_ROWS), outcome(OrphanChoice.DELETE_ROWS),
        )
        val lines = RestoreMessages.success(RestoreResult("shop", 40, 3, 1200, orphans, null, 1000), 3)
        assertEquals(
            listOf(
                MessageText("restore.success.summary", listOf("shop", "3", "3", "1200", "1.0")),
                MessageText("restore.success.orphans.skipped", listOf("3")),
                MessageText("restore.success.orphans.not.valid", listOf("1")),
                MessageText("restore.success.orphans.deleted", listOf("2")),
            ),
            lines,
        )
    }

    @Test
    fun `the orphans argument replaces the orphans of the result`() {
        val result = RestoreResult("shop", 40, 3, 1200, listOf(outcome(OrphanChoice.NOT_VALID)), null, 1000)
        val lines = RestoreMessages.success(result, 3, listOf(outcome(OrphanChoice.DELETE_ROWS)))
        assertEquals(listOf("restore.success.summary", "restore.success.orphans.deleted"), lines.map { it.key })
    }

    @Test
    fun `a format failure without a line has a no line key and only the reason`() {
        assertEquals(
            MessageText("restore.failure.format.no.line", listOf("NOT_GZIP")),
            RestoreMessages.failure(RestoreFormatException(0, FormatReason.NOT_GZIP, null)),
        )
    }

    @Test
    fun `a statement failure without a line has a no line key and no line argument`() {
        val text = RestoreMessages.failure(RestoreStatementException(0, "CREATE TABLE", "orders", "42P07", null, "duplicate", null))
        assertEquals(
            MessageText("restore.failure.statement.no.line", listOf("CREATE TABLE", "orders", "42P07", "duplicate", "", "")),
            text,
        )
    }

    @Test
    fun `a blocked failure has a header and one blocker line per blocker`() {
        val blockers = listOf(RestoreBlocker(BlockerKind.VIEW_EXISTS, listOf("v1", "v2")), RestoreBlocker(BlockerKind.NAME_TAKEN, listOf("n")))
        val lines = RestoreMessages.failureLines(RestoreBlockedException(blockers))
        assertEquals(
            listOf(
                MessageText("restore.failure.blocked.header", emptyList()),
                RestoreMessages.blocker(blockers[0]),
                RestoreMessages.blocker(blockers[1]),
            ),
            lines,
        )
    }

    @Test
    fun `any other failure is one line`() {
        val e = RestoreCancelledException()
        assertEquals(listOf(RestoreMessages.failure(e)), RestoreMessages.failureLines(e))
    }

    @Test
    fun `cancelled, aborted and blocked are warnings, the rest are errors`() {
        assertEquals(Severity.WARNING, RestoreMessages.severity(RestoreCancelledException()))
        assertEquals(Severity.WARNING, RestoreMessages.severity(RestoreAbortedException()))
        assertEquals(Severity.WARNING, RestoreMessages.severity(RestoreBlockedException(emptyList())))
        assertEquals(Severity.ERROR, RestoreMessages.severity(RestoreCommitUncertainException()))
        assertEquals(Severity.ERROR, RestoreMessages.severity(RestoreLockTimeoutException(listOf(table))))
        assertEquals(Severity.ERROR, RestoreMessages.severity(RestoreFormatException(1, FormatReason.TRUNCATED, null)))
        assertEquals(Severity.ERROR, RestoreMessages.severity(IllegalStateException("x")))
    }

    @Test
    fun `the state of a new database after a failure`() {
        assertEquals(MessageText("restore.new.database.dropped", listOf("shop_copy")), RestoreMessages.newDatabaseDropped("shop_copy"))
        assertEquals(MessageText("restore.new.database.left", listOf("shop_copy")), RestoreMessages.newDatabaseLeft("shop_copy"))
    }

    @Test
    fun `the notice about a new database depends on whether the restore created it and whether the drop failed`() {
        assertEquals(RestoreMessages.newDatabaseLeft("a"), RestoreMessages.newDatabaseNotice("a", created = true, leftOver = "a"))
        assertEquals(RestoreMessages.newDatabaseLeft("a"), RestoreMessages.newDatabaseNotice("a", created = false, leftOver = "a"))
        assertEquals(RestoreMessages.newDatabaseDropped("a"), RestoreMessages.newDatabaseNotice("a", created = true, leftOver = null))
        assertEquals(null, RestoreMessages.newDatabaseNotice("a", created = false, leftOver = null))
    }

    @Test
    fun `a phase has a bundle key made from its raw name`() {
        assertEquals("restore.phase.data", RestoreMessages.phase("data"))
        assertEquals("restore.phase.whatever", RestoreMessages.phase("whatever"))
    }

    @Test
    fun `a success is information, and a warning with a close error`() {
        assertEquals(Severity.INFO, RestoreMessages.successSeverity(false, false))
        assertEquals(Severity.WARNING, RestoreMessages.successSeverity(true, false))
    }

    @Test
    fun `a success with warnings is a warning`() {
        assertEquals(Severity.WARNING, RestoreMessages.successSeverity(false, true))
        assertEquals(Severity.WARNING, RestoreMessages.successSeverity(true, true))
    }

    @Test
    fun `a result has one line per warning with its name, after the other lines`() {
        val result = RestoreResult(
            "shop", 40, 3, 1200, emptyList(), Path.of("/b/b.sql.gz"), 1000,
            listOf(
                RestoreWarning(RestoreWarningKind.VIEW_NOT_CREATED, "v_orders"),
                RestoreWarning(RestoreWarningKind.SCRATCH_DATABASE_LEFT, "shop_scratch"),
            ),
        )
        assertEquals(
            listOf(
                MessageText("restore.success.summary.replace", listOf("shop", "3", "3", "1200", "1.0")),
                MessageText("restore.success.backup.line", listOf("/b/b.sql.gz")),
                MessageText("restore.warning.view_not_created", listOf("v_orders")),
                MessageText("restore.warning.scratch_database_left", listOf("shop_scratch")),
            ),
            RestoreMessages.success(result, 3),
        )
    }

    @Test
    fun `a result without warnings has no warning line`() {
        val lines = RestoreMessages.success(RestoreResult("shop", 40, 3, 1200, emptyList(), null, 1000), 3)
        assertEquals(emptyList<MessageText>(), lines.filter { it.key.startsWith("restore.warning.") })
    }

    @Test
    fun `the missing database blocker has its own key and the name`() {
        assertEquals(
            MessageText("restore.blocker.database.missing", listOf("shop")),
            RestoreMessages.blocker(RestoreBlocker(BlockerKind.DATABASE_MISSING, listOf("shop"))),
        )
    }

    @Test
    fun `the backup of the engine is named whatever the chosen file`() {
        assertEquals("/b/engine", RestoreMessages.backupToName("/b/engine", "/b/chosen", false, true))
        assertEquals("/b/engine", RestoreMessages.backupToName("/b/engine", null, false, false))
    }

    @Test
    fun `the chosen file is named only when it is new and exists now`() {
        assertEquals("/b/chosen", RestoreMessages.backupToName(null, "/b/chosen", false, true))
        assertNull(RestoreMessages.backupToName(null, "/b/chosen", true, true))
        assertNull(RestoreMessages.backupToName(null, "/b/chosen", false, false))
        assertNull(RestoreMessages.backupToName(null, "/b/chosen", true, false))
        assertNull(RestoreMessages.backupToName(null, null, false, true))
    }
}
