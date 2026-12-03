package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.DumpInput
import dev.rowcrane.engine.core.dump.FileStamp
import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreFormatException
import dev.rowcrane.engine.core.dump.RestoreInventory
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.util.zip.ZipException

/** The kind of a statement of a Rowcrane MySQL dump. */
public enum class MysqlStatementKind {
    SET,
    CREATE_TABLE,
    INSERT,

    /** One `ALTER TABLE ... ADD` of indexes (the primary key included). */
    ADD_INDEXES,
    ADD_FOREIGN_KEY,

    /** `ALTER TABLE ... AUTO_INCREMENT=<n>`, written by a data-only dump. */
    AUTO_INCREMENT,
    CREATE_VIEW,
}

/**
 * A statement of the dump.
 *
 * @property text the statement without its final `;`, from its first token.
 * @property line line of the file where the statement starts.
 * @property table the table (or view) the statement is about; null for [MysqlStatementKind.SET].
 * @property columns the column list of an [MysqlStatementKind.INSERT], null for any other statement.
 * @property firstRow for an [MysqlStatementKind.INSERT], the number of rows of the table before this statement.
 * @property rows for an [MysqlStatementKind.INSERT], the number of rows it holds.
 * @property foreignKey for an [MysqlStatementKind.ADD_FOREIGN_KEY], the key the statement adds, null for any other.
 */
public data class MysqlStatement(
    public val kind: MysqlStatementKind,
    public val line: Long,
    public val table: String?,
    public val text: String,
    public val columns: List<String>?,
    public val firstRow: Long?,
    public val rows: Int?,
    public val foreignKey: MysqlForeignKeyInfo? = null,
)

/** A foreign key added by the dump. [outside] is true when the dump does not create [referenced] before the key. */
public data class MysqlForeignKeyInfo(
    public val name: String,
    public val table: TableRef,
    public val columns: List<String>,
    public val referenced: TableRef,
    public val referencedColumns: List<String>,
    public val outside: Boolean,
)

/** The largest statement of the dump: its size in bytes of UTF-8 text, and its table when it has one. */
public data class MysqlLargestStatement(public val bytes: Long, public val table: TableRef?)

/**
 * What a whole read of a MySQL dump found. [statements] counts every statement.
 *
 * @property foreignKeys every foreign key the dump adds, in file order.
 * @property collations every `COLLATE` and `DEFAULT COLLATE` of the `CREATE TABLE` statements, and the default
 *   collation of every `CHARSET` that has no `COLLATE` of its own (for `utf8mb4` the one every version has).
 * @property rowsPerTable the number of rows of every table that has `INSERT` statements, and 0 for a table that only
 *   has an `AUTO_INCREMENT` statement (an empty table of a data-only dump).
 */
public data class MysqlDumpInventory(
    override val header: DumpHeader,
    override val stamp: FileStamp,
    override val tables: List<TableRef>,
    override val views: List<TableRef>,
    public val foreignKeys: List<MysqlForeignKeyInfo>,
    public val collations: Set<String>,
    public val largestStatement: MysqlLargestStatement,
    public val rowsPerTable: Map<TableRef, Long>,
    override val statements: Int,
) : RestoreInventory

/**
 * Reads a Rowcrane MySQL dump (gzip, plain SQL, UTF-8) and accepts only what the Rowcrane writer produces. Anything
 * else is refused with a [RestoreFormatException]: a statement of another shape, a name with a database qualifier, an
 * executable comment, a client command of the `mysql` program, an `INSERT` or `ALTER TABLE` into a table the dump does
 * not create, or a statement the header's content does not allow. The file is streamed: the only text kept in memory is
 * the statement being read.
 *
 * The writer ends a dump with two closing `SET` lines and the header counts its tables and views, so a file cut at a
 * boundary of the gzip stream is told apart by [FormatReason.TRUNCATED].
 */
public object MysqlDumpReader {

    /**
     * Reads the whole file once and checks every statement. [cancel] is checked at least once per MiB of compressed
     * input.
     *
     * @throws dev.rowcrane.engine.core.dump.RestoreCancelledException when [cancel] is cancelled while the file is read.
     */
    public fun inventory(path: Path, cancel: CancelToken = CancelToken.never): MysqlDumpInventory =
        inventoryLimited(path, cancel, MysqlSqlLexer.MAX_WINDOW_BYTES)

    /**
     * Streams the file again, applies the same checks to every statement and hands each one to [onStatement]. [onRead]
     * gets the compressed bytes read so far and the compressed size of the file, at most once per MiB of compressed
     * input and once when the file is read to its end.
     *
     * @throws RestoreFormatException with [FormatReason.FILE_CHANGED] when the file is not the one of [inventory].
     */
    public fun read(
        path: Path,
        inventory: MysqlDumpInventory,
        cancel: CancelToken,
        onRead: (Long, Long) -> Unit = { _, _ -> },
        onStatement: (MysqlStatement) -> Unit,
    ) {
        readLimited(path, inventory, cancel, MysqlSqlLexer.MAX_WINDOW_BYTES, onStatement, onRead)
    }

    internal fun inventoryLimited(path: Path, cancel: CancelToken, maxStatementBytes: Long): MysqlDumpInventory {
        DumpInput.open(path).use { input ->
            val scan = Scan(input, cancel, maxStatementBytes)
            scan.run { }
            return MysqlDumpInventory(
                header = scan.header,
                stamp = input.stamp,
                tables = scan.tables,
                views = scan.views,
                foreignKeys = scan.foreignKeys,
                collations = scan.collations,
                largestStatement = MysqlLargestStatement(scan.largestBytes, scan.largestTable),
                rowsPerTable = scan.rowsPerTable,
                statements = scan.statements,
            )
        }
    }

    internal fun readLimited(
        path: Path,
        inventory: MysqlDumpInventory,
        cancel: CancelToken,
        maxStatementBytes: Long,
        onStatement: (MysqlStatement) -> Unit,
        onRead: (Long, Long) -> Unit = { _, _ -> },
    ) {
        if (FileStamp.of(path) != inventory.stamp) throw RestoreFormatException(0, FormatReason.FILE_CHANGED, null)
        DumpInput.open(path).use { input ->
            if (input.stamp != inventory.stamp) throw RestoreFormatException(0, FormatReason.FILE_CHANGED, null)
            val scan = Scan(input, cancel, maxStatementBytes, onRead)
            scan.run(onStatement)
            if (scan.statements != inventory.statements) throw RestoreFormatException(0, FormatReason.FILE_CHANGED, null)
        }
    }

    /** What a statement is being read as: nothing yet, an `INSERT` head, the rows of an `INSERT`, or any other shape. */
    private enum class Mode { NONE, HEAD, ROWS, OTHER }

    /** One pass over the file: the header, then the statements. */
    private class Scan(
        private val input: DumpInput,
        private val cancel: CancelToken,
        private val maxStatementBytes: Long,
        private val onRead: (Long, Long) -> Unit = { _, _ -> },
    ) {
        private val decoder = Utf8Chars(input.stream, ::afterRead, ::malformed)
        private val source = MysqlCharSource(decoder::read)
        private lateinit var lexer: MysqlSqlLexer
        private var headerLines = 0
        private var inHeader = true
        private var lastChecked = 0L

        lateinit var header: DumpHeader
            private set
        var statements = 0
            private set
        val tables = ArrayList<TableRef>()
        val views = ArrayList<TableRef>()
        val foreignKeys = ArrayList<MysqlForeignKeyInfo>()
        val collations = LinkedHashSet<String>()
        val rowsPerTable = LinkedHashMap<TableRef, Long>()
        var largestBytes = 0L
            private set
        var largestTable: TableRef? = null
            private set
        private val created = HashSet<String>()
        private var closed = 0

        // The statement being read.
        private var mode = Mode.NONE
        private var first: MysqlToken? = null
        private var last: MysqlToken? = null
        private val tokens = ArrayList<MysqlTk>()
        private var head: ParsedStatement? = null
        private var validator: MysqlRowValidator? = null

        fun run(onStatement: (MysqlStatement) -> Unit) {
            try {
                readHeader()
                lexer = MysqlSqlLexer(source, headerLines + 1L, maxStatementBytes)
                inHeader = false
                loop(onStatement)
            } catch (_: EOFException) {
                throw input.truncated(currentLine())
            } catch (_: ZipException) {
                throw input.truncated(currentLine())
            }
            checkEnd()
        }

        private fun currentLine(): Long = if (inHeader) headerLines + 1L else lexer.lastLine

        private fun loop(onStatement: (MysqlStatement) -> Unit) {
            while (true) {
                val token = lexer.next() ?: break
                if (token.kind == MysqlTokenKind.COMMENT) {
                    // Comments sit between statements only: the writer never puts one inside a statement.
                    if (first != null) throw RestoreFormatException(first!!.line, FormatReason.UNSUPPORTED_STATEMENT, null)
                    lexer.trimAfter(token)
                    continue
                }
                if (first == null) {
                    if (token.kind == MysqlTokenKind.SEMICOLON) throw RestoreFormatException(token.line, FormatReason.UNSUPPORTED_STATEMENT, null)
                    begin(token)
                }
                if (token.kind == MysqlTokenKind.SEMICOLON) {
                    finish(token, onStatement)
                    continue
                }
                last = token
                when (mode) {
                    Mode.HEAD -> head(token)
                    Mode.ROWS -> if (!validator!!.accept(token)) throw RestoreFormatException(first!!.line, FormatReason.UNSUPPORTED_STATEMENT, null)
                    else -> addToken(token)
                }
            }
            if (first != null) throw RestoreFormatException(first!!.line, FormatReason.UNTERMINATED_STATEMENT, null)
        }

        private fun begin(token: MysqlToken) {
            lexer.trimBefore(token)
            first = token
            tokens.clear()
            head = null
            validator = null
            if (token.kind == MysqlTokenKind.WORD) {
                val word = lexer.text(token).lowercase()
                if (word in CLIENT_COMMANDS) throw RestoreFormatException(token.line, FormatReason.CLIENT_COMMAND, null)
                mode = if (word == "insert") Mode.HEAD else Mode.OTHER
            } else {
                mode = Mode.OTHER
            }
        }

        private fun toTk(token: MysqlToken): MysqlTk = when (token.kind) {
            MysqlTokenKind.BACKTICK_IDENT -> MysqlTk(token.kind, lexer.identifier(token))
            else -> MysqlTk(token.kind, lexer.text(token))
        }

        private fun addToken(token: MysqlToken) {
            if (tokens.size >= MAX_TOKENS) throw RestoreFormatException(first!!.line, FormatReason.STATEMENT_TOO_LARGE, null)
            tokens.add(toTk(token))
        }

        /** Collects the tokens of an `INSERT` up to `VALUES`, then checks the head and switches to the rows. */
        private fun head(token: MysqlToken) {
            if (tokens.size >= MAX_HEAD_TOKENS) throw RestoreFormatException(first!!.line, FormatReason.UNSUPPORTED_STATEMENT, null)
            tokens.add(toTk(token))
            if (token.kind == MysqlTokenKind.WORD && tokens.last().lower == "values") {
                val parsed = MysqlStatementClassifier(tokens, null, first!!.line).insertHead()
                    ?: throw RestoreFormatException(first!!.line, FormatReason.UNSUPPORTED_STATEMENT, null)
                head = parsed
                validator = MysqlRowValidator(parsed.columns!!.size, lexer)
                tokens.clear()
                mode = Mode.ROWS
            }
        }

        private fun finish(semicolon: MysqlToken, onStatement: (MysqlStatement) -> Unit) {
            val start = first!!
            val end = last ?: throw RestoreFormatException(start.line, FormatReason.UNSUPPORTED_STATEMENT, null)
            val line = start.line
            val text = lexer.slice(start.start, end.end)
            val bytes = end.byteEnd - start.byteStart
            lexer.trimAfter(semicolon)
            val parsed = when (mode) {
                Mode.ROWS -> if (validator!!.complete()) head!! else throw RestoreFormatException(line, FormatReason.UNSUPPORTED_STATEMENT, null)
                Mode.HEAD -> throw RestoreFormatException(line, FormatReason.UNSUPPORTED_STATEMENT, null)
                else -> MysqlStatementClassifier(tokens, text, line, cancel).classify()
                    ?: throw RestoreFormatException(line, FormatReason.UNSUPPORTED_STATEMENT, text)
            }
            val rows = validator?.rows
            first = null
            last = null
            mode = Mode.NONE
            tokens.clear()
            head = null
            validator = null
            val statement = accept(parsed, line, text, bytes, rows)
            onStatement(statement)
        }

        private fun accept(parsed: ParsedStatement, line: Long, text: String, bytes: Long, rows: Int?): MysqlStatement {
            val kind = parsed.kind
            // An INSERT carries data: its text never goes into an error.
            val detail = if (kind == MysqlStatementKind.INSERT) null else text
            val content = header.content
            val allowed = when (kind) {
                MysqlStatementKind.SET -> true
                MysqlStatementKind.CREATE_TABLE, MysqlStatementKind.ADD_INDEXES, MysqlStatementKind.ADD_FOREIGN_KEY,
                MysqlStatementKind.CREATE_VIEW,
                -> content != DumpContent.DATA
                MysqlStatementKind.INSERT -> content != DumpContent.STRUCTURE
                MysqlStatementKind.AUTO_INCREMENT -> content == DumpContent.DATA
            }
            if (!allowed) throw RestoreFormatException(line, FormatReason.NOT_ALLOWED_FOR_CONTENT, detail)
            // The five SET lines open the file and the two closing ones end it, byte for byte, and nothing else is a SET.
            if (kind == MysqlStatementKind.SET) {
                val expected = if (statements < OPENING_COUNT) {
                    MysqlStatementClassifier.OPENING_SETS[statements]
                } else {
                    MysqlStatementClassifier.CLOSING_SETS.getOrNull(closed)
                }
                if (expected == null || text != expected) throw RestoreFormatException(line, FormatReason.UNSUPPORTED_STATEMENT, text)
                if (statements >= OPENING_COUNT) closed++
            } else if (statements < OPENING_COUNT || closed > 0) {
                throw RestoreFormatException(line, FormatReason.UNSUPPORTED_STATEMENT, detail)
            }
            val table = parsed.table
            val intoTable = kind == MysqlStatementKind.INSERT || kind == MysqlStatementKind.ADD_INDEXES ||
                kind == MysqlStatementKind.ADD_FOREIGN_KEY
            if (intoTable && content != DumpContent.DATA && table !in created) {
                throw RestoreFormatException(line, FormatReason.COPY_TARGET_NOT_IN_DUMP, detail)
            }
            statements++
            if (bytes > largestBytes) {
                largestBytes = bytes
                largestTable = table?.let { TableRef(null, it) }
            }
            var firstRow: Long? = null
            var foreignKey: MysqlForeignKeyInfo? = null
            when (kind) {
                MysqlStatementKind.CREATE_TABLE -> {
                    created.add(table!!)
                    tables.add(TableRef(null, table))
                    collations.addAll(parsed.collations)
                }
                MysqlStatementKind.CREATE_VIEW -> views.add(TableRef(null, table!!))
                MysqlStatementKind.ADD_FOREIGN_KEY -> {
                    val key = parsed.foreignKey!!
                    val info = MysqlForeignKeyInfo(
                        name = key.name,
                        table = TableRef(null, table!!),
                        columns = key.columns,
                        referenced = TableRef(null, key.referenced),
                        referencedColumns = key.referencedColumns,
                        outside = key.referenced !in created,
                    )
                    foreignKeys.add(info)
                    foreignKey = info
                }
                // A table that only has a counter (an empty table of a data-only dump) is in the dump with no rows.
                MysqlStatementKind.AUTO_INCREMENT -> rowsPerTable.putIfAbsent(TableRef(null, table!!), 0L)
                MysqlStatementKind.INSERT -> {
                    val ref = TableRef(null, table!!)
                    firstRow = rowsPerTable[ref] ?: 0L
                    rowsPerTable[ref] = firstRow + rows!!
                }
                else -> Unit
            }
            return MysqlStatement(
                kind = kind,
                line = line,
                table = table,
                text = text,
                columns = parsed.columns,
                firstRow = firstRow,
                rows = if (kind == MysqlStatementKind.INSERT) rows else null,
                foreignKey = foreignKey,
            )
        }

        /**
         * A gzip file cut at a member boundary reads as complete; the closing lines and, in a dump with structure, the
         * header counts of tables and views tell it apart. Reported at the last line read.
         */
        private fun checkEnd() {
            var complete = closed == CLOSING_COUNT
            if (header.content != DumpContent.DATA) {
                val counts = header.objectCounts
                complete = complete && counts["tables"] == tables.size && counts["views"] == views.size
            }
            if (!complete) throw input.truncated(lexer.lastLine)
        }

        /** Reads the comment lines at the top; stops, without consuming it, at the first line that does not start with `-- `. */
        private fun readHeader() {
            val lines = ArrayList<String>()
            val current = StringBuilder()
            var total = 0L
            while (true) {
                if (!source.ensure(3) || source.peek(0) != '-'.code || source.peek(1) != '-'.code || source.peek(2) != ' '.code) break
                current.setLength(0)
                while (source.ensure(1)) {
                    val c = source.take()
                    if (++total > maxStatementBytes) throw RestoreFormatException(1, FormatReason.STATEMENT_TOO_LARGE, null)
                    if (c == '\n') break
                    current.append(c)
                    if (current.length > MAX_HEADER_LINE) throw RestoreFormatException(lines.size + 1L, FormatReason.NOT_A_ROWCRANE_DUMP, null)
                }
                lines.add(current.toString())
                headerLines = lines.size
                if (otherEngine(lines)) throw RestoreFormatException(1, FormatReason.WRONG_ENGINE, null)
                if (lines.size > MAX_HEADER_LINES) throw RestoreFormatException(lines.size.toLong(), FormatReason.NOT_A_ROWCRANE_DUMP, null)
            }
            val parsed = DumpHeader.parse(lines) ?: throw RestoreFormatException(1, FormatReason.NOT_A_ROWCRANE_DUMP, null)
            if (parsed.engine != Engine.MYSQL) throw RestoreFormatException(1, FormatReason.WRONG_ENGINE, null)
            header = parsed
        }

        /**
         * True when the line just read is the `engine` line of a Rowcrane header and names another engine: the file is
         * refused there, however many header lines follow (a PostgreSQL dump may have a great many).
         */
        private fun otherEngine(lines: List<String>): Boolean {
            if (lines.size < 2 || lines[0] != MARKER_LINE) return false
            val line = lines.last()
            if (!line.startsWith(ENGINE_PREFIX)) return false
            val engine = Engine.entries.firstOrNull { it.name == line.removePrefix(ENGINE_PREFIX) }
            return engine != null && engine != Engine.MYSQL
        }

        /**
         * Called after each read of the compressed file, [ended] when the file is read to its end: once per MiB it checks
         * [cancel] and reports the progress, and the end is always reported.
         */
        private fun afterRead(ended: Boolean) {
            val read = input.compressedRead
            if (read - lastChecked >= PROGRESS_STEP) {
                lastChecked = read
                if (cancel.cancelled) throw RestoreCancelledException()
                onRead(read, input.compressedTotal)
            } else if (ended) {
                onRead(read, input.compressedTotal)
            }
        }

        /** Malformed UTF-8: not a dump when it is in the header, an unsupported statement after it. */
        private fun malformed(): Nothing {
            if (inHeader) throw RestoreFormatException(headerLines + 1L, FormatReason.NOT_A_ROWCRANE_DUMP, null)
            throw RestoreFormatException(lexer.line, FormatReason.UNSUPPORTED_STATEMENT, null)
        }
    }

    /**
     * Decodes UTF-8 and reports malformed input only after the characters before it were handed out, so the line of
     * the error is the line of the bad byte.
     */
    private class Utf8Chars(
        private val stream: InputStream,
        private val afterRead: (Boolean) -> Unit,
        private val onMalformed: () -> Nothing,
    ) {
        private val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        private val bytes: ByteBuffer = ByteBuffer.allocate(BYTE_BUFFER).also { it.limit(0) }
        private var inputEnded = false
        private var pendingMalformed = false

        fun read(dst: CharArray, offset: Int, length: Int): Int {
            if (pendingMalformed) onMalformed()
            val out = CharBuffer.wrap(dst, offset, length)
            while (out.hasRemaining()) {
                val result = decoder.decode(bytes, out, inputEnded)
                if (result.isOverflow) break
                if (result.isError) {
                    if (out.position() == offset) onMalformed()
                    pendingMalformed = true
                    break
                }
                // Underflow: all the bytes read so far are decoded, except a cut multi-byte sequence.
                if (inputEnded || out.position() > offset) break
                refill()
            }
            val produced = out.position() - offset
            return if (produced == 0 && inputEnded) -1 else produced
        }

        private fun refill() {
            bytes.compact()
            val n = stream.read(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining())
            if (n < 0) inputEnded = true else bytes.position(bytes.position() + n)
            bytes.flip()
            afterRead(inputEnded)
        }
    }

    private const val BYTE_BUFFER = 64 * 1024
    private const val PROGRESS_STEP = 1024L * 1024L
    private const val MAX_HEADER_LINE = 64 * 1024
    private const val MAX_HEADER_LINES = 1_000
    private const val MARKER_LINE = "-- Rowcrane dump v1"
    private const val ENGINE_PREFIX = "-- engine: "
    private const val MAX_HEAD_TOKENS = 20_000
    private const val MAX_TOKENS = 2_000_000
    private const val OPENING_COUNT = 5
    private const val CLOSING_COUNT = 2

    /** The words that start a command of the `mysql` client, which is not SQL. */
    private val CLIENT_COMMANDS = setOf("delimiter", "source", "system", "use")
}
