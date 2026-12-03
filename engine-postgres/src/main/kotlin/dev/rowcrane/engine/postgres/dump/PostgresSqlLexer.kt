package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.RestoreFormatException
import java.io.ByteArrayOutputStream

/** Longest statement, with the comments and blank lines before it, in bytes of UTF-8. The lexer buffer never grows past it. */
internal const val MAX_STATEMENT_BYTES: Int = 16 * 1024 * 1024

/** What a [SqlToken] is. A [WORD] is a keyword or an unquoted identifier, folded to lower case for ASCII letters only. */
internal enum class TokenKind {
    WORD,
    QUOTED_IDENT,
    STRING,
    NUMBER,
    PUNCT,

    /** A token the dump reader never accepts in a classified position: `U&"..."`, a `$1` parameter. */
    OTHER,
}

/**
 * One token of a statement. [start] and [end] are byte offsets in the statement buffer, [line] the line (1-based) where
 * the token starts. A [TokenKind.STRING] holds the text between the quotes without decoding backslash escapes.
 */
internal class SqlToken(
    val kind: TokenKind,
    val text: String,
    val start: Int,
    val end: Int,
    val line: Long,
    /** True for an `E'...'` string: the server reads a following string on a new line as more of the same escape string. */
    val escape: Boolean = false,
)

/**
 * Splits UTF-8 SQL text into statements the way `psql` does, one byte at a time, so a reader can stream a file of any
 * size. A `;` ends a statement only outside quotes, comments and parentheses. Every syntax character is ASCII, so the
 * lexer works on bytes and never splits a multi-byte character.
 *
 * Feed bytes with [accept]. After [Event.STATEMENT] read [tokens], [statementText] and [statementLine], then call
 * [next]. A backslash outside quotes and comments is [Event.META_COMMAND]: `psql` would run a command, so the reader
 * refuses the file.
 */
internal class PostgresSqlLexer {

    enum class Event { NONE, STATEMENT, META_COMMAND }

    /** Line (1-based) of the next byte to read. The reader sets it when it consumes bytes without the lexer. */
    var line: Long = 1

    /** Tokens of the statement being read, without the final `;`. */
    val tokens: List<SqlToken> get() = tokenList

    private val tokenList = ArrayList<SqlToken>()
    private var bytes = ByteArray(4096)
    private var size = 0
    private val scratch = ByteArrayOutputStream()

    private var state = PLAIN
    private var depth = 0
    private var blockDepth = 0
    private var previous = 0
    private var escapeString = false
    private var afterBackslash = false
    private var identKind = TokenKind.QUOTED_IDENT
    private var tag = ByteArray(0)
    private var matched = 0
    private var tokenStart = 0
    private var tokenLine = 1L

    /** Line of the first byte that is not a blank since the last [next], 0 while there is none. */
    private var firstLine = 0L

    /**
     * Processes one byte (0..255).
     *
     * @throws RestoreFormatException with [FormatReason.STATEMENT_TOO_LARGE] when the statement, with the comments and
     *   blank lines before it, would be longer than [MAX_STATEMENT_BYTES].
     */
    fun accept(b: Int): Event {
        if (size == MAX_STATEMENT_BYTES) {
            val at = tokenList.firstOrNull()?.line ?: firstLine.takeIf { it > 0 } ?: line
            throw RestoreFormatException(at, FormatReason.STATEMENT_TOO_LARGE, null)
        }
        if (firstLine == 0L && !isSpace(b)) firstLine = line
        if (size == bytes.size) bytes = bytes.copyOf(size * 2)
        bytes[size++] = b.toByte()
        val event = step(b, size - 1)
        if (b == NEWLINE) line++
        return event
    }

    /** Line of the first token of the statement just ended. */
    val statementLine: Long get() = tokenList[0].line

    /** Text of the statement just ended, from its first token, without the final `;` and trailing blanks. */
    fun statementText(): String {
        val first = tokenList[0].start
        var end = size - 1
        while (end > first && isSpace(bytes[end - 1].toInt())) end--
        return String(bytes, first, end - first, Charsets.UTF_8)
    }

    /** Forgets the statement just ended. */
    fun next() {
        tokenList.clear()
        size = 0
        firstLine = 0
        depth = 0
        state = PLAIN
    }

    /**
     * Call at the end of the input. Returns null when the input ends between statements, otherwise the line where the
     * unfinished statement (or quote, or comment) starts.
     */
    fun unterminatedLine(): Long? {
        val clean = tokenList.isEmpty() && (state == PLAIN || state == LINE_COMMENT)
        if (clean) return null
        return tokenList.firstOrNull()?.line ?: tokenLine
    }

    private fun step(b: Int, at: Int): Event = when (state) {
        PLAIN -> plain(b, at)
        WORD -> word(b, at)
        NUMBER -> number(b, at)
        PARAM -> param(b, at)
        STRING -> string(b)
        STRING_QUOTE -> afterStringQuote(b, at)
        QIDENT -> quotedIdent(b)
        QIDENT_QUOTE -> afterIdentQuote(b, at)
        DOLLAR_OPEN -> dollarOpen(b, at)
        DOLLAR_BODY -> dollarBody(b, at)
        LINE_COMMENT -> {
            if (b == NEWLINE) state = PLAIN
            Event.NONE
        }
        BLOCK_COMMENT -> blockComment(b)
        else -> ampersandAfterU(b, at)
    }

    private fun plain(b: Int, at: Int): Event {
        when {
            isSpace(b) -> Unit
            isWordStart(b) -> {
                begin(at)
                scratch.write(b)
                state = WORD
            }
            isDigit(b) -> {
                begin(at)
                scratch.write(b)
                state = NUMBER
            }
            b == QUOTE -> {
                begin(at)
                escapeString = false
                state = STRING
            }
            b == DOUBLE_QUOTE -> {
                begin(at)
                identKind = TokenKind.QUOTED_IDENT
                state = QIDENT
            }
            b == DOLLAR -> {
                begin(at)
                state = DOLLAR_OPEN
            }
            b == '-'.code && lastIsAdjacent("-", at) -> {
                tokenLine = removeLast().line
                state = LINE_COMMENT
            }
            b == '*'.code && lastIsAdjacent("/", at) -> {
                tokenLine = removeLast().line
                blockDepth = 1
                previous = 0
                state = BLOCK_COMMENT
            }
            b == '&'.code && lastIsAdjacentWord("u", at) -> {
                val u = removeLast()
                tokenStart = u.start
                tokenLine = u.line
                state = AMPERSAND_AFTER_U
            }
            b == BACKSLASH -> return Event.META_COMMAND
            b == ';'.code && depth == 0 -> {
                if (tokenList.isEmpty()) {
                    size = 0
                    firstLine = 0
                    return Event.NONE
                }
                return Event.STATEMENT
            }
            else -> {
                if (b == '('.code) depth++
                if (b == ')'.code && depth > 0) depth--
                punct(b, at)
            }
        }
        return Event.NONE
    }

    private fun word(b: Int, at: Int): Event {
        if (isWordCont(b)) {
            scratch.write(b)
            return Event.NONE
        }
        if (b == QUOTE && scratch.size() == 1) {
            val letter = scratch.toByteArray()[0].toInt().toChar().lowercaseChar()
            if (letter == 'e' || letter == 'b' || letter == 'x' || letter == 'n') {
                escapeString = letter == 'e'
                scratch.reset()
                state = STRING
                return Event.NONE
            }
        }
        emit(TokenKind.WORD, lowerAscii(scratch.toString(Charsets.UTF_8)), at)
        state = PLAIN
        return plain(b, at)
    }

    private fun number(b: Int, at: Int): Event {
        if (isDigit(b) || isLetter(b) || b == '.'.code || b == '_'.code) {
            scratch.write(b)
            return Event.NONE
        }
        emit(TokenKind.NUMBER, scratch.toString(Charsets.UTF_8), at)
        state = PLAIN
        return plain(b, at)
    }

    private fun param(b: Int, at: Int): Event {
        if (isDigit(b)) {
            scratch.write(b)
            return Event.NONE
        }
        emit(TokenKind.OTHER, "$" + scratch.toString(Charsets.UTF_8), at)
        state = PLAIN
        return plain(b, at)
    }

    private fun string(b: Int): Event {
        when {
            escapeString && afterBackslash -> {
                scratch.write(b)
                afterBackslash = false
            }
            escapeString && b == BACKSLASH -> {
                scratch.write(b)
                afterBackslash = true
            }
            b == QUOTE -> state = STRING_QUOTE
            else -> scratch.write(b)
        }
        return Event.NONE
    }

    private fun afterStringQuote(b: Int, at: Int): Event {
        if (b == QUOTE) {
            scratch.write(b)
            state = STRING
            return Event.NONE
        }
        emit(TokenKind.STRING, scratch.toString(Charsets.UTF_8), at)
        state = PLAIN
        return plain(b, at)
    }

    private fun quotedIdent(b: Int): Event {
        if (b == DOUBLE_QUOTE) state = QIDENT_QUOTE else scratch.write(b)
        return Event.NONE
    }

    private fun afterIdentQuote(b: Int, at: Int): Event {
        if (b == DOUBLE_QUOTE) {
            scratch.write(b)
            state = QIDENT
            return Event.NONE
        }
        emit(identKind, scratch.toString(Charsets.UTF_8), at)
        state = PLAIN
        return plain(b, at)
    }

    private fun dollarOpen(b: Int, at: Int): Event {
        when {
            b == DOLLAR -> {
                tag = "$".toByteArray() + scratch.toByteArray() + "$".toByteArray()
                matched = 0
                state = DOLLAR_BODY
                return Event.NONE
            }
            scratch.size() == 0 && isDigit(b) -> {
                scratch.write(b)
                state = PARAM
                return Event.NONE
            }
            (scratch.size() == 0 && isWordStart(b)) || (scratch.size() > 0 && isWordCont(b)) -> {
                scratch.write(b)
                return Event.NONE
            }
        }
        // Not a dollar quote: a lone `$`, then the bytes read so far as ordinary text.
        val replay = scratch.toByteArray()
        tokenList.add(SqlToken(TokenKind.PUNCT, "$", tokenStart, tokenStart + 1, tokenLine))
        state = PLAIN
        var position = tokenStart + 1
        for (r in replay) {
            step(r.toInt() and 0xff, position)
            position++
        }
        return step(b, at)
    }

    private fun dollarBody(b: Int, at: Int): Event {
        matched = when {
            b == (tag[matched].toInt() and 0xff) -> matched + 1
            b == DOLLAR -> 1
            else -> 0
        }
        if (matched == tag.size) {
            tokenList.add(SqlToken(TokenKind.STRING, "", tokenStart, at + 1, tokenLine))
            state = PLAIN
        }
        return Event.NONE
    }

    private fun blockComment(b: Int): Event {
        if (previous == '/'.code && b == '*'.code) {
            blockDepth++
            previous = 0
        } else if (previous == '*'.code && b == '/'.code) {
            blockDepth--
            previous = 0
            if (blockDepth == 0) state = PLAIN
        } else {
            previous = b
        }
        return Event.NONE
    }

    private fun ampersandAfterU(b: Int, at: Int): Event {
        when (b) {
            QUOTE -> {
                escapeString = false
                scratch.reset()
                state = STRING
                return Event.NONE
            }
            DOUBLE_QUOTE -> {
                identKind = TokenKind.OTHER
                scratch.reset()
                state = QIDENT
                return Event.NONE
            }
        }
        tokenList.add(SqlToken(TokenKind.WORD, "u", tokenStart, tokenStart + 1, tokenLine))
        tokenList.add(SqlToken(TokenKind.PUNCT, "&", at - 1, at, line))
        state = PLAIN
        return plain(b, at)
    }

    private fun begin(at: Int) {
        tokenStart = at
        tokenLine = line
        scratch.reset()
        afterBackslash = false
    }

    private fun emit(kind: TokenKind, text: String, end: Int) {
        tokenList.add(SqlToken(kind, text, tokenStart, end, tokenLine, kind == TokenKind.STRING && escapeString))
    }

    private fun punct(b: Int, at: Int) {
        tokenList.add(SqlToken(TokenKind.PUNCT, b.toChar().toString(), at, at + 1, line))
    }

    private fun removeLast(): SqlToken = tokenList.removeAt(tokenList.size - 1)

    private fun lastIsAdjacent(text: String, at: Int): Boolean {
        val last = tokenList.lastOrNull() ?: return false
        return last.kind == TokenKind.PUNCT && last.text == text && last.end == at
    }

    private fun lastIsAdjacentWord(text: String, at: Int): Boolean {
        val last = tokenList.lastOrNull() ?: return false
        return last.kind == TokenKind.WORD && last.text == text && last.end == at
    }

    private fun lowerAscii(text: String): String {
        var changed = false
        for (ch in text) if (ch in 'A'..'Z') changed = true
        if (!changed) return text
        return buildString(text.length) { for (ch in text) append(if (ch in 'A'..'Z') ch + 32 else ch) }
    }

    private companion object {
        const val PLAIN = 0
        const val WORD = 1
        const val NUMBER = 2
        const val PARAM = 3
        const val STRING = 4
        const val STRING_QUOTE = 5
        const val QIDENT = 6
        const val QIDENT_QUOTE = 7
        const val DOLLAR_OPEN = 8
        const val DOLLAR_BODY = 9
        const val LINE_COMMENT = 10
        const val BLOCK_COMMENT = 11
        const val AMPERSAND_AFTER_U = 12

        const val NEWLINE = '\n'.code
        const val QUOTE = '\''.code
        const val DOUBLE_QUOTE = '"'.code
        const val DOLLAR = '$'.code
        const val BACKSLASH = '\\'.code

        fun isSpace(b: Int) = b == ' '.code || b == '\t'.code || b == '\n'.code || b == '\r'.code || b == 11 || b == 12
        fun isDigit(b: Int) = b >= '0'.code && b <= '9'.code
        fun isLetter(b: Int) = (b >= 'a'.code && b <= 'z'.code) || (b >= 'A'.code && b <= 'Z'.code)
        fun isWordStart(b: Int) = isLetter(b) || b == '_'.code || b >= 0x80
        fun isWordCont(b: Int) = isWordStart(b) || isDigit(b) || b == DOLLAR
    }
}
