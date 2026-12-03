package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.Environment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class DumpFileNameTest {
    private val at = ZonedDateTime.of(2026, 3, 4, 5, 6, 7, 0, ZoneId.of("UTC"))

    private fun expand(template: String, connection: String = "conn", database: String = "db", env: Environment = Environment.DEV) =
        DumpFileName.expand(template, connection, database, env, at)

    @Test
    fun `the default template expands with zero padded date parts`() {
        assertEquals("db_conn_20260304-0506.sql.gz", expand(DumpFileName.DEFAULT_TEMPLATE))
        assertNull(DumpFileName.check(DumpFileName.DEFAULT_TEMPLATE))
    }

    @Test
    fun `every token expands to its own value`() {
        assertEquals("conn", expand("{connection}"))
        assertEquals("db", expand("{database}"))
        assertEquals("production", expand("{env}", env = Environment.PRODUCTION))
        assertEquals("2026", expand("{yyyy}"))
        assertEquals("03", expand("{mm}"))
        assertEquals("04", expand("{dd}"))
        assertEquals("05", expand("{HH}"))
        assertEquals("06", expand("{MM}"))
        assertEquals("07", expand("{ss}"))
    }

    @Test
    fun `every token is accepted by the check`() {
        listOf("connection", "database", "env", "yyyy", "mm", "dd", "HH", "MM", "ss").forEach {
            assertNull(DumpFileName.check("{$it}.sql.gz"), it)
        }
    }

    @Test
    fun `every forbidden character of a token value becomes an underscore`() {
        val forbidden = "/\\:*?\"<>|\u0000\u0007\n\r\t\u007f"
        forbidden.forEach { c ->
            assertEquals("a_b", expand("{database}", database = "a${c}b"), "char code ${c.code}")
        }
    }

    @Test
    fun `a parent folder in a database name stays one file name`() {
        val name = expand("{database}.sql.gz", database = "../etc/passwd")
        assertFalse(name.contains('/'))
        assertFalse(name.startsWith("."))
        assertEquals("_._etc_passwd.sql.gz", name)
    }

    @Test
    fun `a leading dot of a token value is replaced`() {
        assertEquals("_hidden.sql.gz", expand("{database}.sql.gz", database = ".hidden"))
        assertEquals("a.b.sql.gz", expand("{database}.sql.gz", database = "a.b"))
    }

    @Test
    fun `the connection and the environment are sanitized too`() {
        assertEquals("_x_y", expand("{connection}", connection = ".x/y"))
    }

    @Test
    fun `a blank template is refused`() {
        assertEquals(TemplateProblem.BLANK, DumpFileName.check(""))
        assertEquals(TemplateProblem.BLANK, DumpFileName.check("   "))
    }

    @Test
    fun `a path separator in the template is refused`() {
        assertEquals(TemplateProblem.PATH_SEPARATOR, DumpFileName.check("a/{database}.sql.gz"))
        assertEquals(TemplateProblem.PATH_SEPARATOR, DumpFileName.check("a\\{database}.sql.gz"))
    }

    @Test
    fun `an unknown or unbalanced token is refused`() {
        assertEquals(TemplateProblem.UNKNOWN_TOKEN, DumpFileName.check("{nope}.sql.gz"))
        assertEquals(TemplateProblem.UNKNOWN_TOKEN, DumpFileName.check("{DATABASE}.sql.gz"))
        assertEquals(TemplateProblem.UNKNOWN_TOKEN, DumpFileName.check("{database.sql.gz"))
        assertEquals(TemplateProblem.UNKNOWN_TOKEN, DumpFileName.check("database}.sql.gz"))
    }

    @Test
    fun `a name that does not end in sql gz is refused`() {
        assertEquals(TemplateProblem.NOT_SQL_GZ, DumpFileName.check("{database}.sql"))
        assertEquals(TemplateProblem.NOT_SQL_GZ, DumpFileName.check("{database}"))
        assertEquals(TemplateProblem.NOT_SQL_GZ, DumpFileName.check("{database}.sql.gz.bak"))
    }

    @Test
    fun `a format character of a token value becomes an underscore`() {
        assertEquals("a_b", expand("{database}", database = "a\u202Eb"))
        assertEquals("a_b", expand("{database}", database = "a\u200Bb"))
        assertEquals("a_b", expand("{database}", database = "a\uFEFFb"))
        assertEquals("a_b", expand("{database}", database = "a\uDB40\uDC01b"))
    }

    @Test
    fun `a trailing dot or space of a token value becomes an underscore`() {
        assertEquals("db_", expand("{database}", database = "db."))
        assertEquals("db_", expand("{database}", database = "db "))
        assertEquals("a.b", expand("{database}", database = "a.b"))
        assertEquals("a b", expand("{database}", database = "a b"))
    }

    @Test
    fun `a stem that is a device name gets an underscore`() {
        assertEquals("CON_.sql.gz", expand("{database}.sql.gz", database = "CON"))
        assertEquals("con_.sql.gz", expand("{database}.sql.gz", database = "con"))
        assertEquals("Nul_.sql.gz", expand("{database}.sql.gz", database = "Nul"))
        assertEquals("COM1_.sql.gz", expand("{database}.sql.gz", database = "COM1"))
        assertEquals("lpt9_.sql.gz", expand("lpt9.sql.gz"))
        assertEquals("CON_.sql.gz", expand("CON.sql.gz"))
        assertEquals("PRN_.sql.gz", expand("PRN.sql.gz"))
        assertEquals("AUX_.sql.gz", expand("AUX.sql.gz"))
    }

    @Test
    fun `a stem that only starts like a device name is kept`() {
        assertEquals("nul_x.sql.gz", expand("{database}.sql.gz", database = "nul_x"))
        assertEquals("COM0.sql.gz", expand("COM0.sql.gz"))
        assertEquals("COM10.sql.gz", expand("COM10.sql.gz"))
        assertEquals("console.sql.gz", expand("console.sql.gz"))
    }

    @Test
    fun `a literal part with a forbidden or format character is refused`() {
        assertEquals(TemplateProblem.INVALID_CHARACTER, DumpFileName.check("a:{database}.sql.gz"))
        assertEquals(TemplateProblem.INVALID_CHARACTER, DumpFileName.check("a*b.sql.gz"))
        assertEquals(TemplateProblem.INVALID_CHARACTER, DumpFileName.check("a\"b.sql.gz"))
        assertEquals(TemplateProblem.INVALID_CHARACTER, DumpFileName.check("a<b>|?.sql.gz"))
        assertEquals(TemplateProblem.INVALID_CHARACTER, DumpFileName.check("a\u0007b.sql.gz"))
        assertEquals(TemplateProblem.INVALID_CHARACTER, DumpFileName.check("a\u202Eb.sql.gz"))
        assertEquals(TemplateProblem.INVALID_CHARACTER, DumpFileName.check("a\u200Bb.sql.gz"))
        assertNull(DumpFileName.check("a-b_{database}.sql.gz"))
    }

    @Test
    fun `a template that would start with a dot is refused`() {
        assertEquals(TemplateProblem.INVALID_CHARACTER, DumpFileName.check(".{database}.sql.gz"))
        assertEquals(TemplateProblem.INVALID_CHARACTER, DumpFileName.check(".sql.gz"))
        assertNull(DumpFileName.check("{database}.sql.gz"))
    }

    @Test
    fun `a device name before the first dot gets an underscore after it`() {
        assertEquals("CON_.2026.sql.gz", expand("CON.2026.sql.gz"))
        assertEquals("nul_.a.b.sql.gz", expand("{database}.a.b.sql.gz", database = "nul"))
        assertEquals("CON2.2026.sql.gz", expand("CON2.2026.sql.gz"))
    }

    @Test
    fun `a superscript digit after COM or LPT makes a device name`() {
        assertEquals("com\u00B2_.sql.gz", expand("com\u00B2.sql.gz"))
        assertEquals("COM\u00B9_.sql.gz", expand("COM\u00B9.sql.gz"))
        assertEquals("LPT\u00B3_.x.sql.gz", expand("LPT\u00B3.x.sql.gz"))
        assertEquals("CON\u00B2.sql.gz", expand("CON\u00B2.sql.gz"))
    }

    @Test
    fun `an empty token value expands to an underscore`() {
        assertEquals("_.sql.gz", expand("{database}.sql.gz", database = ""))
        assertEquals("_", expand("{connection}", connection = ""))
    }
}
