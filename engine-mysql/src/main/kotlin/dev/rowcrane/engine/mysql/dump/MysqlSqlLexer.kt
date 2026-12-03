package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.RestoreFormatException
import java.io.StringReader

/** The kind of a token of the MySQL dump lexer. */
internal enum class MysqlTokenKind {
    /** A bare word: keyword, bare identifier, or a number that runs into letters (`12ab`). */
    WORD,

    /** A backtick quoted identifier; a doubled backtick inside stands for one. */
    BACKTICK_IDENT,

    /** A single or double quoted string, with backslash escapes and doubled quotes. */
    STRING,

    /** `X'..'` or `0x..`. */
    HEX,
    NUMBER,

    /** Any other single character. */
    PUNCT,

    /** `-- ` or `#` to the end of the line, or a block comment (never an executable comment). */
    COMMENT,
    SEMICOLON,
}

/**
 * A token as a range of the lexer's window: [start] and [end] are character offsets from the first character the
 * lexer read, [byteStart] and [byteEnd] the same positions in UTF-8 bytes, [line] the line (1-based) where it starts.
 */
internal class MysqlToken(
    val kind: MysqlTokenKind,
    val start: Long,
    val end: Long,
    val line: Long,
    val byteStart: Long,
    val byteEnd: Long,
)

/** Characters of the dump, in chunks. The lexer reads from it one character at a time with a lookahead of a few. */
internal class MysqlCharSource(private val fill: (CharArray, Int, Int) -> Int) {
    private val buf = CharArray(CHUNK)
    private var pos = 0
    private var limit = 0
    private var eof = false

    /** True when at least [count] characters are available from the current position. */
    fun ensure(count: Int): Boolean {
        if (limit - pos >= count) return true
        if (eof) return false
        System.arraycopy(buf, pos, buf, 0, limit - pos)
        limit -= pos
        pos = 0
        while (limit < count) {
            val n = fill(buf, limit, buf.size - limit)
            if (n <= 0) {
                eof = true
                break
            }
            limit += n
        }
        return limit >= count
    }

    /** The character [offset] places ahead, or -1 at the end of the input. */
    fun peek(offset: Int): Int = if (ensure(offset + 1)) buf[pos + offset].code else -1

    fun take(): Char {
        check(ensure(1))
        return buf[pos++]
    }

    companion object {
        private const val CHUNK = 32 * 1024

        fun of(text: String): MysqlCharSource {
            val reader = StringReader(text)
            return MysqlCharSource { dst, off, len -> reader.read(dst, off, len) }
        }
    }
}

/**
 * Splits the text of a Rowcrane MySQL dump into tokens. It follows the rules of the server for strings (backslash
 * escapes and doubled quotes), backtick identifiers and comments, and it refuses at once what the restore never
 * accepts: an executable comment (a block comment that opens with an exclamation mark or a plus sign) is
 * [FormatReason.EXECUTABLE_COMMENT], a backslash outside a string
 * (the command prefix of the `mysql` client) is [FormatReason.CLIENT_COMMAND].
 *
 * Every character read stays in a window until [trimBefore] or [trimAfter] drops it, so a token is read back with
 * [text] without the lexer holding more than the statement being read. A window longer than the limit given to the
 * constructor, in bytes, is [FormatReason.STATEMENT_TOO_LARGE].
 */
internal class MysqlSqlLexer(
    private val source: MysqlCharSource,
    startLine: Long = 1,
    private val maxWindowBytes: Long = MAX_WINDOW_BYTES,
) {
    constructor(text: String) : this(MysqlCharSource.of(text))

    /** The line (1-based) of the next character. */
    var line: Long = startLine
        private set

    /** The line of the last character read. */
    val lastLine: Long get() = if (lastChar == '\n'.code && line > 1) line - 1 else line

    private val window = StringBuilder()
    private var base = 0L
    private var consumed = 0L
    private var bytePos = 0L
    private var windowByteBase = 0L
    private var windowStartLine = startLine
    private var lastChar = -1

    /** The next token, or null at the end of the input. */
    fun next(): MysqlToken? {
        while (true) {
            val c = source.peek(0)
            if (c == -1) return null
            if (isSpace(c)) advance() else break
        }
        val start = consumed
        val byteStart = bytePos
        val startLine = line
        val kind = scan(startLine)
        return MysqlToken(kind, start, consumed, startLine, byteStart, bytePos)
    }

    /** The text of [token] as it is in the dump. */
    fun text(token: MysqlToken): String = slice(token.start, token.end)

    /** The character at offset [at], inside the window. */
    fun charAt(at: Long): Char = window[(at - base).toInt()]

    /** The text from character offset [from] to [to], both inside the window. */
    fun slice(from: Long, to: Long): String = window.substring((from - base).toInt(), (to - base).toInt())

    /** The name a [MysqlTokenKind.BACKTICK_IDENT] stands for: no outer backticks, a doubled backtick is one. */
    fun identifier(token: MysqlToken): String {
        check(token.kind == MysqlTokenKind.BACKTICK_IDENT)
        return slice(token.start + 1, token.end - 1).replace("``", "`")
    }

    /** Drops everything before [token]. */
    fun trimBefore(token: MysqlToken) = trim(token.start, token.byteStart)

    /** Drops everything up to and including [token]. */
    fun trimAfter(token: MysqlToken) = trim(token.end, token.byteEnd)

    private fun trim(upTo: Long, upToByte: Long) {
        val n = (upTo - base).toInt()
        for (i in 0 until n) if (window[i] == '\n') windowStartLine++
        window.delete(0, n)
        base = upTo
        windowByteBase = upToByte
    }

    private fun scan(startLine: Long): MysqlTokenKind {
        val c = source.peek(0)
        val ch = c.toChar()
        return when {
            ch == ';' -> {
                advance()
                MysqlTokenKind.SEMICOLON
            }
            ch == '\'' || ch == '"' -> {
                quoted(ch, startLine)
                MysqlTokenKind.STRING
            }
            ch == '`' -> {
                quoted('`', startLine, escapes = false)
                MysqlTokenKind.BACKTICK_IDENT
            }
            ch == '#' -> {
                lineComment()
                MysqlTokenKind.COMMENT
            }
            ch == '-' && source.peek(1) == '-'.code && isCommentGap(source.peek(2)) -> {
                lineComment()
                MysqlTokenKind.COMMENT
            }
            ch == '/' && source.peek(1) == '*'.code -> {
                blockComment(startLine)
                MysqlTokenKind.COMMENT
            }
            ch == '\\' -> throw RestoreFormatException(startLine, FormatReason.CLIENT_COMMAND, null)
            // ODBC escapes (`{oj ...}`, `{fn ...}`) could hide a qualified name; the writer never emits a brace outside a string or a name.
            ch == '{' || ch == '}' -> throw RestoreFormatException(startLine, FormatReason.UNSUPPORTED_STATEMENT, null)
            (ch == 'x' || ch == 'X') && source.peek(1) == '\''.code -> {
                hexString(startLine)
                MysqlTokenKind.HEX
            }
            ch == '0' && (source.peek(1) == 'x'.code || source.peek(1) == 'X'.code) && isHexDigit(source.peek(2)) -> {
                advance()
                advance()
                while (isHexDigit(source.peek(0))) advance()
                if (isIdentChar(source.peek(0))) wordRest() else MysqlTokenKind.HEX
            }
            ch in '0'..'9' -> number()
            isIdentChar(c) -> wordRest()
            else -> {
                advance()
                MysqlTokenKind.PUNCT
            }
        }
    }

    /** The rest of a word; a number that runs into letters is one word. */
    private fun wordRest(): MysqlTokenKind {
        while (isIdentChar(source.peek(0))) advance()
        return MysqlTokenKind.WORD
    }

    private fun number(): MysqlTokenKind {
        digits()
        if (source.peek(0) == '.'.code && isDigit(source.peek(1))) {
            advance()
            digits()
        }
        val e = source.peek(0)
        if (e == 'e'.code || e == 'E'.code) {
            val sign = source.peek(1)
            val k = if (sign == '+'.code || sign == '-'.code) 2 else 1
            if (isDigit(source.peek(k))) {
                repeat(k) { advance() }
                digits()
            }
        }
        return if (isIdentChar(source.peek(0))) wordRest() else MysqlTokenKind.NUMBER
    }

    private fun digits() {
        while (isDigit(source.peek(0))) advance()
    }

    private fun quoted(quote: Char, startLine: Long, escapes: Boolean = true) {
        advance()
        while (true) {
            val c = source.peek(0)
            if (c == -1) throw RestoreFormatException(startLine, FormatReason.UNTERMINATED_STATEMENT, null)
            if (escapes && c == '\\'.code) {
                advance()
                if (source.peek(0) == -1) throw RestoreFormatException(startLine, FormatReason.UNTERMINATED_STATEMENT, null)
                advance()
                continue
            }
            advance()
            if (c == quote.code) {
                if (source.peek(0) == quote.code) {
                    advance()
                    continue
                }
                return
            }
        }
    }

    /** `X'..'`: hexadecimal digits only, no escapes. */
    private fun hexString(startLine: Long) {
        advance()
        advance()
        while (true) {
            val c = source.peek(0)
            if (c == -1) throw RestoreFormatException(startLine, FormatReason.UNTERMINATED_STATEMENT, null)
            if (c == '\''.code) {
                advance()
                return
            }
            if (!isHexDigit(c)) throw RestoreFormatException(startLine, FormatReason.UNSUPPORTED_STATEMENT, null)
            advance()
        }
    }

    private fun lineComment() {
        while (true) {
            val c = source.peek(0)
            if (c == -1 || c == '\n'.code) return
            advance()
        }
    }

    private fun blockComment(startLine: Long) {
        val third = source.peek(2)
        if (third == '!'.code || third == '+'.code) throw RestoreFormatException(startLine, FormatReason.EXECUTABLE_COMMENT, null)
        advance()
        advance()
        while (true) {
            val c = source.peek(0)
            if (c == -1) throw RestoreFormatException(startLine, FormatReason.UNTERMINATED_STATEMENT, null)
            advance()
            if (c == '*'.code && source.peek(0) == '/'.code) {
                advance()
                return
            }
        }
    }

    private fun advance() {
        val c = source.take()
        window.append(c)
        consumed++
        bytePos += utf8Length(c)
        if (c == '\n') line++
        lastChar = c.code
        if (bytePos - windowByteBase > maxWindowBytes) {
            throw RestoreFormatException(windowStartLine, FormatReason.STATEMENT_TOO_LARGE, null)
        }
    }

    private fun utf8Length(c: Char): Int = when {
        c.code < 0x80 -> 1
        c.code < 0x800 -> 2
        // A surrogate pair is four bytes: two for each half.
        Character.isSurrogate(c) -> 2
        else -> 3
    }

    /** What follows `--` for it to start a comment: a space, a control character or the end of the input. */
    private fun isCommentGap(c: Int): Boolean = c == -1 || c <= 0x20

    private fun isSpace(c: Int): Boolean = c == ' '.code || c == '\t'.code || c == '\n'.code || c == '\r'.code || c == 0x0B || c == 0x0C

    private fun isDigit(c: Int): Boolean = c >= '0'.code && c <= '9'.code

    private fun isHexDigit(c: Int): Boolean =
        isDigit(c) || (c >= 'a'.code && c <= 'f'.code) || (c >= 'A'.code && c <= 'F'.code)

    private fun isIdentChar(c: Int): Boolean =
        isDigit(c) || (c >= 'a'.code && c <= 'z'.code) || (c >= 'A'.code && c <= 'Z'.code) || c == '_'.code || c == '$'.code || c >= 0x80

    companion object {
        /** The largest statement the restore reads. */
        const val MAX_WINDOW_BYTES: Long = 64L * 1024 * 1024
    }
}
