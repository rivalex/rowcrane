package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Environment
import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime

class RestoreUiRulesTest {
    private fun confirmation(env: Environment, mode: RestoreMode) = RestoreUiRules.confirmation(env, mode)

    @Test
    fun `a new database needs a yes only where safeguards apply`() {
        listOf(Environment.LOCAL, Environment.DEV, Environment.STAGING).forEach {
            assertEquals(RestoreConfirmation.NONE, confirmation(it, RestoreMode.NEW_DATABASE), it.name)
        }
        listOf(Environment.PRODUCTION, Environment.UNKNOWN).forEach {
            assertEquals(RestoreConfirmation.CONFIRM, confirmation(it, RestoreMode.NEW_DATABASE), it.name)
        }
    }

    @Test
    fun `an empty database or replace mode needs a yes, and the typed name where safeguards apply`() {
        listOf(RestoreMode.EMPTY_DATABASE, RestoreMode.REPLACE_TABLES).forEach { mode ->
            listOf(Environment.LOCAL, Environment.DEV, Environment.STAGING).forEach {
                assertEquals(RestoreConfirmation.CONFIRM, confirmation(it, mode), "${it.name} $mode")
            }
            listOf(Environment.PRODUCTION, Environment.UNKNOWN).forEach {
                assertEquals(RestoreConfirmation.TYPED_NAME, confirmation(it, mode), "${it.name} $mode")
            }
        }
    }

    @Test
    fun `the orphan note says what the engine holds while the dialog is open`() {
        assertEquals("dialog.orphan.locked", RestoreUiRules.orphanNoteKey(Engine.POSTGRESQL))
        assertEquals("dialog.orphan.before_move", RestoreUiRules.orphanNoteKey(Engine.MYSQL))
    }

    @Test
    fun `the typed name must match exactly`() {
        assertTrue(RestoreUiRules.typedMatches("shop", "shop"))
        assertFalse(RestoreUiRules.typedMatches("Shop", "shop"))
        assertFalse(RestoreUiRules.typedMatches("shop ", "shop"))
        assertFalse(RestoreUiRules.typedMatches("", "shop"))
        assertFalse(RestoreUiRules.typedMatches(null, "shop"))
    }

    @Test
    fun `a read-only data source is refused`() {
        assertTrue(RestoreUiRules.refusedReadOnly(true))
        assertFalse(RestoreUiRules.refusedReadOnly(false))
    }

    private val current = CheckedChoice(RestoreMode.REPLACE_TABLES, "ds1", "shop")
    private val blocker = RestoreBlocker(BlockerKind.VIEW_EXISTS, listOf("v"))

    @Test
    fun `OK is enabled only for the matching check without blockers`() {
        assertTrue(RestoreUiRules.canConfirm(current, current, emptyList()))
        assertTrue(RestoreUiRules.canConfirm(current.copy(), current, emptyList()))
    }

    @Test
    fun `OK is disabled with no check`() {
        assertFalse(RestoreUiRules.canConfirm(null, current, emptyList()))
    }

    @Test
    fun `OK is disabled when the check was made for another choice`() {
        assertFalse(RestoreUiRules.canConfirm(current.copy(mode = RestoreMode.EMPTY_DATABASE), current, emptyList()))
        assertFalse(RestoreUiRules.canConfirm(current.copy(database = "other"), current, emptyList()))
        assertFalse(RestoreUiRules.canConfirm(current.copy(dataSourceId = "ds2"), current, emptyList()))
    }

    @Test
    fun `OK is disabled when the check has blockers or has not finished`() {
        assertFalse(RestoreUiRules.canConfirm(current, current, listOf(blocker)))
        assertFalse(RestoreUiRules.canConfirm(current, current, null))
    }

    @Test
    fun `the backup name has the database, the connection and the time with seconds`() {
        val at = ZonedDateTime.of(2026, 3, 4, 5, 6, 7, 0, ZoneId.of("UTC"))
        assertEquals("shop_conn_backup_20260304-050607.sql.gz", RestoreUiRules.backupFileName("shop", "conn", at))
    }

    @Test
    fun `the backup name sanitizes its tokens`() {
        val at = ZonedDateTime.of(2026, 12, 31, 23, 59, 59, 0, ZoneId.of("UTC"))
        assertEquals(
            "_._x_y_a_b_backup_20261231-235959.sql.gz",
            RestoreUiRules.backupFileName("../x/y", "a:b", at),
        )
    }

    @Test
    fun `the orphan dialog times out after five minutes`() {
        assertEquals(Duration.ofMinutes(5), RestoreUiRules.ORPHAN_DIALOG_TIMEOUT)
    }

    private fun key(allowed: Set<OrphanChoice>? = null) =
        if (allowed == null) {
            OrphanForeignKey("fk", TableRef("public", "a"), TableRef("public", "b"), 3)
        } else {
            OrphanForeignKey("fk", TableRef("public", "a"), TableRef("public", "b"), 3, allowed)
        }

    @Test
    fun `orphan choices with delete rows come in the fixed order`() {
        assertEquals(
            listOf(OrphanChoice.SKIP_FOREIGN_KEY, OrphanChoice.NOT_VALID, OrphanChoice.DELETE_ROWS, OrphanChoice.ABORT),
            RestoreUiRules.orphanChoices(key()),
        )
    }

    @Test
    fun `orphan choices without delete rows leave it out`() {
        assertEquals(
            listOf(OrphanChoice.SKIP_FOREIGN_KEY, OrphanChoice.NOT_VALID, OrphanChoice.ABORT),
            RestoreUiRules.orphanChoices(key(setOf(OrphanChoice.ABORT, OrphanChoice.NOT_VALID, OrphanChoice.SKIP_FOREIGN_KEY))),
        )
    }

    @Test
    fun `every mode has its own confirmation key`() {
        assertEquals("dialog.restore.confirm.new", RestoreUiRules.confirmationKey(RestoreMode.NEW_DATABASE))
        assertEquals("dialog.restore.confirm.empty", RestoreUiRules.confirmationKey(RestoreMode.EMPTY_DATABASE))
        assertEquals("dialog.restore.confirm.replace", RestoreUiRules.confirmationKey(RestoreMode.REPLACE_TABLES))
    }

    @Test
    fun `the default new name is the copy of the dump database`() {
        assertEquals("rivalex_copy", RestoreUiRules.defaultNewName("rivalex", listOf("rivalex", "postgres")))
    }

    @Test
    fun `the default new name counts up until it is free`() {
        assertEquals("rivalex_copy_2", RestoreUiRules.defaultNewName("rivalex", listOf("rivalex", "rivalex_copy")))
        assertEquals(
            "rivalex_copy_3",
            RestoreUiRules.defaultNewName("rivalex", listOf("rivalex_copy", "rivalex_copy_2")),
        )
    }

    @Test
    fun `the default new name is cut to 63 bytes`() {
        val long = "x".repeat(60)
        val first = RestoreUiRules.defaultNewName(long, emptyList())
        assertEquals("x".repeat(58) + "_copy", first)
        val second = RestoreUiRules.defaultNewName(long, listOf(first))
        assertEquals("x".repeat(56) + "_copy_2", second)
        assertEquals(63, second.toByteArray(Charsets.UTF_8).size)
    }

    @Test
    fun `the default new name counts bytes, not characters`() {
        val name = RestoreUiRules.defaultNewName("\u00e8".repeat(40), emptyList())
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 63)
        assertTrue(name.endsWith("_copy"))
        assertEquals("\u00e8".repeat(29) + "_copy", name)
    }

    @Test
    fun `the default target is the own database when listed, else the first`() {
        assertEquals("shop", RestoreUiRules.defaultTargetDatabase(listOf("a", "shop", "b"), "shop"))
        assertEquals("a", RestoreUiRules.defaultTargetDatabase(listOf("a", "b"), "shop"))
        assertEquals("shop", RestoreUiRules.defaultTargetDatabase(emptyList(), "shop"))
    }

    @Test
    fun `rows text for exact, estimated and unknown counts`() {
        assertEquals(MessageText("dialog.restore.rows", listOf("1")), RestoreUiRules.rowsText(1, true))
        assertEquals(MessageText("dialog.restore.rows", listOf("0")), RestoreUiRules.rowsText(0, true))
        assertEquals(MessageText("dialog.restore.rows", listOf("32")), RestoreUiRules.rowsText(32, true))
        assertEquals(MessageText("dialog.restore.rows.about", listOf("1")), RestoreUiRules.rowsText(1, false))
        assertEquals(MessageText("dialog.restore.rows.about", listOf("0")), RestoreUiRules.rowsText(0, false))
        assertEquals(MessageText("dialog.restore.rows.about", listOf("1200")), RestoreUiRules.rowsText(1200, false))
        assertEquals(MessageText("dialog.restore.rows.unknown", emptyList()), RestoreUiRules.rowsText(-1, false))
        assertEquals(MessageText("dialog.restore.rows.unknown", emptyList()), RestoreUiRules.rowsText(-1, true))
    }

    @Test
    fun `a foreign key action depends on who adds the key again`() {
        assertEquals("dialog.restore.key.dump", RestoreUiRules.foreignKeyAction(addedAgain = true, bothReplaced = true))
        assertEquals("dialog.restore.key.dump", RestoreUiRules.foreignKeyAction(addedAgain = false, bothReplaced = true))
        assertEquals("dialog.restore.key.again", RestoreUiRules.foreignKeyAction(addedAgain = true, bothReplaced = false))
        assertEquals("dialog.restore.key.dropped", RestoreUiRules.foreignKeyAction(addedAgain = false, bothReplaced = false))
    }

    @Test
    fun `a foreign key action reads both ends in the replaced tables`() {
        val a = TableRef("public", "a")
        val b = TableRef("public", "b")
        val c = TableRef("public", "c")
        fun key(addedAgain: Boolean) = ReplaceForeignKey("fk", a, b, addedAgain)
        assertEquals("dialog.restore.key.dump", RestoreUiRules.foreignKeyAction(key(false), setOf(a, b)))
        assertEquals("dialog.restore.key.dump", RestoreUiRules.foreignKeyAction(key(true), setOf(a, b, c)))
        assertEquals("dialog.restore.key.again", RestoreUiRules.foreignKeyAction(key(true), setOf(a)))
        assertEquals("dialog.restore.key.again", RestoreUiRules.foreignKeyAction(key(true), setOf(b)))
        assertEquals("dialog.restore.key.dropped", RestoreUiRules.foreignKeyAction(key(false), setOf(b)))
        assertEquals("dialog.restore.key.dropped", RestoreUiRules.foreignKeyAction(key(false), emptySet()))
    }
}
