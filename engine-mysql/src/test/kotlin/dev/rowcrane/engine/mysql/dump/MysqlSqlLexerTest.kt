package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.RestoreFormatException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class MysqlSqlLexerTest {

    private fun lex(text: String): List<Pair<MysqlTokenKind, String>> {
        val lexer = MysqlSqlLexer(text)
        val out = ArrayList<Pair<MysqlTokenKind, String>>()
        while (true) {
            val token = lexer.next() ?: return out
            out.add(token.kind to lexer.text(token))
        }
    }

    private fun refused(text: String, reason: FormatReason, line: Long) {
        val e = assertThrows(RestoreFormatException::class.java) { lex(text) }
        assertEquals(reason, e.reason, text)
        assertEquals(line, e.line, text)
    }

    @Test
    fun `a statement splits into words, backtick names, punctuation and a semicolon`() {
        assertEquals(
            listOf(
                MysqlTokenKind.WORD to "ALTER", MysqlTokenKind.WORD to "TABLE", MysqlTokenKind.BACKTICK_IDENT to "`a``b`",
                MysqlTokenKind.WORD to "AUTO_INCREMENT", MysqlTokenKind.PUNCT to "=", MysqlTokenKind.NUMBER to "42",
                MysqlTokenKind.SEMICOLON to ";",
            ),
            lex("ALTER TABLE `a``b` AUTO_INCREMENT=42;"),
        )
    }

    @Test
    fun `a doubled backtick is one character of the name`() {
        val lexer = MysqlSqlLexer("`a``b`")
        assertEquals("a`b", lexer.identifier(lexer.next()!!))
    }

    @Test
    fun `strings take backslash escapes and doubled quotes of both quote characters`() {
        assertEquals(
            listOf(
                MysqlTokenKind.STRING to "'it''s'", MysqlTokenKind.STRING to "'a\\'b'", MysqlTokenKind.STRING to "\"x\"\"y\"",
                MysqlTokenKind.STRING to "\"p\\\"q\"", MysqlTokenKind.STRING to "'\\\\'",
            ),
            lex("'it''s' 'a\\'b' \"x\"\"y\" \"p\\\"q\" '\\\\'"),
        )
    }

    @Test
    fun `the value that closes a string early in gbk stays one string`() {
        // The writer sends the value as `'中\' 中\\! touch x #'`: the quote is escaped, then the backslash.
        val value = "'中\\' 中\\\\! touch x #'"
        assertEquals(listOf(MysqlTokenKind.STRING to value, MysqlTokenKind.SEMICOLON to ";"), lex("$value;"))
    }

    @Test
    fun `a semicolon, a comment end and comment starts inside a string are string text`() {
        val value = "'a; b */ -- c # d /*! e */'"
        assertEquals(listOf(MysqlTokenKind.STRING to value, MysqlTokenKind.SEMICOLON to ";"), lex("$value;"))
    }

    @Test
    fun `hexadecimal literals and numbers`() {
        assertEquals(
            listOf(
                MysqlTokenKind.HEX to "X'00ff'", MysqlTokenKind.HEX to "x''", MysqlTokenKind.HEX to "0x1F", MysqlTokenKind.NUMBER to "12",
                MysqlTokenKind.NUMBER to "1.5e-3", MysqlTokenKind.NUMBER to "2E10", MysqlTokenKind.PUNCT to "-", MysqlTokenKind.NUMBER to "7",
            ),
            lex("X'00ff' x'' 0x1F 12 1.5e-3 2E10 -7"),
        )
    }

    @Test
    fun `a number that runs into letters is one word, as the server reads it`() {
        assertEquals(
            listOf(MysqlTokenKind.WORD to "12ab", MysqlTokenKind.WORD to "1e", MysqlTokenKind.WORD to "0xZZ", MysqlTokenKind.WORD to "x1"),
            lex("12ab 1e 0xZZ x1"),
        )
    }

    @Test
    fun `a name with a database qualifier is name, dot, name`() {
        assertEquals(
            listOf(MysqlTokenKind.BACKTICK_IDENT to "`db`", MysqlTokenKind.PUNCT to ".", MysqlTokenKind.BACKTICK_IDENT to "`t`"),
            lex("`db`.`t`"),
        )
        assertEquals(
            listOf(MysqlTokenKind.WORD to "db", MysqlTokenKind.PUNCT to ".", MysqlTokenKind.WORD to "t"),
            lex("db.t"),
        )
    }

    @Test
    fun `comments are tokens and double dash needs a space after it`() {
        assertEquals(
            listOf(
                MysqlTokenKind.COMMENT to "-- one", MysqlTokenKind.COMMENT to "# two", MysqlTokenKind.COMMENT to "/* three\nlines */",
                MysqlTokenKind.PUNCT to "-", MysqlTokenKind.PUNCT to "-", MysqlTokenKind.NUMBER to "1",
            ),
            lex("-- one\n# two\n/* three\nlines */\n--1"),
        )
    }

    @Test
    fun `an executable comment is refused at its line`() {
        refused("SELECT 1;\n/*!50001 DROP DATABASE x */;", FormatReason.EXECUTABLE_COMMENT, 2)
        refused("/*+ NO_RANGE_OPTIMIZATION(t) */", FormatReason.EXECUTABLE_COMMENT, 1)
        refused("a\nb\n/*! x */", FormatReason.EXECUTABLE_COMMENT, 3)
    }

    @Test
    fun `a backslash outside a string is a client command`() {
        refused("\\! touch /tmp/x\n", FormatReason.CLIENT_COMMAND, 1)
        refused("SELECT 1;\n  \\. /etc/passwd", FormatReason.CLIENT_COMMAND, 2)
        refused("SELECT 1 \\G", FormatReason.CLIENT_COMMAND, 1)
        // Inside a string, a comment or a backtick name a backslash is text.
        lex("'\\!' -- \\! x\n`a\\b`")
    }

    @Test
    fun `a brace outside a string or a backtick name is refused at its line`() {
        refused("SELECT 1;\nSELECT {fn concat('a','b')}", FormatReason.UNSUPPORTED_STATEMENT, 2)
        refused("a\nb }", FormatReason.UNSUPPORTED_STATEMENT, 2)
        assertEquals(
            listOf(MysqlTokenKind.STRING to "'{x}'", MysqlTokenKind.BACKTICK_IDENT to "`{b}`", MysqlTokenKind.COMMENT to "# {"),
            lex("'{x}' `{b}` # {"),
        )
    }

    @Test
    fun `an unterminated string, name or comment is refused at its start`() {
        refused("SELECT 1;\n'abc", FormatReason.UNTERMINATED_STATEMENT, 2)
        refused("`abc", FormatReason.UNTERMINATED_STATEMENT, 1)
        refused("x\n/* abc", FormatReason.UNTERMINATED_STATEMENT, 2)
        refused("'abc\\", FormatReason.UNTERMINATED_STATEMENT, 1)
        refused("X'00", FormatReason.UNTERMINATED_STATEMENT, 1)
        refused("X'0g'", FormatReason.UNSUPPORTED_STATEMENT, 1)
    }

    @Test
    fun `offsets, lines and utf8 byte positions are kept`() {
        val lexer = MysqlSqlLexer("a\n'é' 😀;")
        val a = lexer.next()!!
        val string = lexer.next()!!
        val smile = lexer.next()!!
        val end = lexer.next()!!
        assertEquals(listOf(1L, 2L, 2L, 2L), listOf(a.line, string.line, smile.line, end.line))
        assertEquals(listOf(0L, 1L), listOf(a.byteStart, a.byteEnd))
        // `'é'` is four bytes (two quotes, two for the accent); the emoji is four bytes and two characters.
        assertEquals(listOf(2L, 6L), listOf(string.byteStart, string.byteEnd))
        assertEquals(listOf(7L, 11L), listOf(smile.byteStart, smile.byteEnd))
        assertEquals(listOf(5L, 8L), listOf(string.end, smile.end))
        assertEquals(MysqlTokenKind.SEMICOLON, end.kind)
        assertEquals(2L, lexer.lastLine)
        assertNull(lexer.next())
    }

    @Test
    fun `trimming keeps the next token readable and counts the lines it drops`() {
        val lexer = MysqlSqlLexer("a;\n\nb 'x\ny';")
        lexer.next()!!
        val semicolon = lexer.next()!!
        lexer.trimAfter(semicolon)
        val b = lexer.next()!!
        assertEquals(3L, b.line)
        lexer.trimBefore(b)
        assertEquals("b", lexer.text(b))
        val string = lexer.next()!!
        assertEquals("'x\ny'", lexer.text(string))
    }

    @Test
    fun `a window larger than the limit is refused at the line where the window starts`() {
        val lexer = MysqlSqlLexer(MysqlCharSource.of("x;\nINSERT INTO t VALUES ('" + "y".repeat(100) + "');"), 1, 50)
        lexer.next()!!
        lexer.trimAfter(lexer.next()!!)
        val e = assertThrows(RestoreFormatException::class.java) {
            while (lexer.next() != null) Unit
        }
        assertEquals(FormatReason.STATEMENT_TOO_LARGE, e.reason)
        assertEquals(1L, e.line)
    }
}
