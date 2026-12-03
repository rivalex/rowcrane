package dev.rowcrane.engine.mysql.dump

import java.security.SecureRandom
import java.util.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The pure rules of the restore checks: scratch names, database names, grant patterns, packet size, name matching (no server). */
class MysqlRestoreChecksTest {

    private val hex = Regex("[0-9a-f]{10}")

    @Test
    fun `scratch names are a prefix and ten lower-case hex digits, the same digits for both`() {
        repeat(50) {
            val names = MysqlRestoreChecks.scratchNames(SecureRandom())
            assertTrue(names.stage.startsWith("rowcrane_stage_"), names.stage)
            assertTrue(names.old.startsWith("rowcrane_old_"), names.old)
            assertTrue(hex.matches(names.stage.removePrefix("rowcrane_stage_")), names.stage)
            assertEquals(names.stage.removePrefix("rowcrane_stage_"), names.old.removePrefix("rowcrane_old_"))
        }
    }

    @Test
    fun `scratch names keep leading zeros and use only the low forty bits`() {
        val names = MysqlRestoreChecks.scratchNames(object : Random() {
            override fun nextLong(): Long = -0x100_0000_0000L + 0xabc
        })
        assertEquals("rowcrane_stage_0000000abc", names.stage)
    }

    @Test
    fun `two draws differ`() {
        val random = SecureRandom()
        assertNotEquals(MysqlRestoreChecks.scratchNames(random), MysqlRestoreChecks.scratchNames(random))
    }

    @Test
    fun `database names the server cannot create are invalid`() {
        for (bad in listOf("", "a".repeat(65), "shop ", "a/b", "a\\b", "a.b", "shop😀")) {
            assertTrue(MysqlRestoreChecks.invalidDatabaseName(bad), "'$bad'")
        }
        for (good in listOf("shop", "a".repeat(64), "Café db", "with space", "中文", "a-b_c`d")) {
            assertFalse(MysqlRestoreChecks.invalidDatabaseName(good), "'$good'")
        }
    }

    @Test
    fun `a grant pattern covers a name like the server reads it`() {
        val p = MysqlRestoreChecks::schemaPatternMatches
        assertTrue(p("rowcrane_stage_0123456789", "rowcrane_stage_0123456789", false))
        assertTrue(p("%", "rowcrane_stage_0123456789", false))
        assertTrue(p("rowcrane\\_%", "rowcrane_stage_0123456789", false))
        assertFalse(p("rowcrane\\_%", "rowcranexstage", false))
        assertTrue(p("rowcrane_%", "rowcranexstage", false))
        assertFalse(p("shop", "rowcrane_stage_0123456789", false))
        assertFalse(p("ROWCRANE\\_%", "rowcrane_stage_0123456789", false))
        assertTrue(p("ROWCRANE\\_%", "rowcrane_stage_0123456789", true))
        assertTrue(p("a\\%b", "a%b", false))
        assertFalse(p("a\\%b", "axb", false))
        assertFalse(p("a.c", "abc", false))
    }

    @Test
    fun `a statement fits when it plus one KiB is not above the packet size`() {
        val limit = 4L * 1024 * 1024
        assertFalse(MysqlRestoreChecks.statementTooLarge(limit - 1024, limit))
        assertTrue(MysqlRestoreChecks.statementTooLarge(limit - 1023, limit))
        assertTrue(MysqlRestoreChecks.statementTooLarge(limit, limit))
        assertFalse(MysqlRestoreChecks.statementTooLarge(0, limit))
    }

    @Test
    fun `the matcher is exact when the server keeps case and without case otherwise`() {
        val exact = MysqlNames.forSetting(0)
        assertTrue(exact("users", "users"))
        assertFalse(exact("Users", "users"))
        for (setting in listOf(1, 2)) {
            val loose = MysqlNames.forSetting(setting)
            assertTrue(loose("Users", "users"), "setting $setting")
            assertTrue(loose("USERS", "uSeRs"), "setting $setting")
            assertFalse(loose("users", "user"), "setting $setting")
        }
    }

    @Test
    fun `replace needs 8_0_13 or newer, whatever follows the version number`() {
        for (refused in listOf("5.7.44", "8.0.12", "8.0.0", "8.0.12-log", "7.9.99", "garbage", "")) {
            assertFalse(MysqlRestoreChecks.replaceSupported(refused), refused)
        }
        for (allowed in listOf("8.0.13", "8.0.46", "8.4.13", "8.4.0", "8.0.13-log", "8.0.35-1.el8", "9.0.0", "10.0.0")) {
            assertTrue(MysqlRestoreChecks.replaceSupported(allowed), allowed)
        }
    }

    @Test
    fun `a collation utf8_x is available when the server lists utf8mb3_x, and not otherwise`() {
        val available = setOf("utf8mb3_general_ci", "utf8mb4_general_ci")
        assertTrue(MysqlRestoreChecks.collationAvailable("utf8_general_ci", available))
        assertTrue(MysqlRestoreChecks.collationAvailable("UTF8_GENERAL_CI", available))
        assertTrue(MysqlRestoreChecks.collationAvailable("utf8mb3_general_ci", available))
        assertTrue(MysqlRestoreChecks.collationAvailable("utf8_general_ci", setOf("utf8_general_ci")))
        assertFalse(MysqlRestoreChecks.collationAvailable("utf8_unicode_ci", available))
        assertFalse(MysqlRestoreChecks.collationAvailable("utf8mb4_unicode_ci", available))
        // The alias goes one way only, and only for the utf8 prefix.
        assertFalse(MysqlRestoreChecks.collationAvailable("utf8mb3_general_ci", setOf("utf8_general_ci")))
        assertFalse(MysqlRestoreChecks.collationAvailable("latin1_general_ci", setOf("utf8mb3_general_ci")))
    }

    @Test
    fun `the plugin constants of the check wait and the connection encoding`() {
        assertEquals(5, MysqlRestore.CHECK_LOCK_WAIT_SECONDS)
        assertEquals(mapOf("characterEncoding" to "UTF-8"), MysqlRestore.CONNECTION_PROPERTIES)
    }

    @Test
    fun `server versions compare by major, minor and patch`() {
        val v = MysqlRestoreChecks.ServerVersion("8.0.46", 8, 0, 46)
        assertTrue(v.atLeast(8, 0))
        assertTrue(v.atLeast(8, 0, 13))
        assertFalse(v.atLeast(8, 1))
        assertFalse(MysqlRestoreChecks.ServerVersion("5.7.44", 5, 7, 44).atLeast(8, 0))
        assertTrue(MysqlRestoreChecks.ServerVersion("10.0.0", 10, 0, 0).atLeast(8, 4))
    }
}
