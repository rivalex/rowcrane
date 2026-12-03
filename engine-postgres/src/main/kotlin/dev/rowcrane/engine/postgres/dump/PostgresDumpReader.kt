package dev.rowcrane.engine.postgres.dump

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
import dev.rowcrane.engine.core.model.ExtensionDef
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.file.Path
import java.util.zip.ZipException

/** The kind of a statement of a Rowcrane PostgreSQL dump. */
public enum class StatementKind {
    SET,
    CREATE_SCHEMA,
    CREATE_EXTENSION,
    CREATE_SEQUENCE,
    CREATE_TABLE,
    ALTER_SEQUENCE_OWNED_BY,
    COPY,
    SET_SEQUENCE_VALUE,
    CREATE_INDEX,
    ADD_FOREIGN_KEY,
    CREATE_VIEW,
    COMMENT,
}

/**
 * A statement of the dump.
 *
 * @property text the statement without its final `;`, from its first token.
 * @property line line of the file where the statement starts.
 * @property table the table (or sequence, or view) the statement is about; for [StatementKind.ADD_FOREIGN_KEY] and
 *   [StatementKind.CREATE_INDEX] the table that holds the key or index.
 * @property schema the schema created by [StatementKind.CREATE_SCHEMA].
 * @property extension the extension created by [StatementKind.CREATE_EXTENSION].
 * @property constraint the name of the foreign key of [StatementKind.ADD_FOREIGN_KEY].
 * @property referenced the table a foreign key points at.
 * @property columns the column list of a [StatementKind.COPY], or null when it has none.
 * @property sequence the sequence a [StatementKind.SET_SEQUENCE_VALUE] names by its own name.
 * @property ownerTable the table whose column owns the sequence of a [StatementKind.ALTER_SEQUENCE_OWNED_BY], or the
 *   table of the `pg_get_serial_sequence` form of a [StatementKind.SET_SEQUENCE_VALUE].
 * @property commentOn what a [StatementKind.COMMENT] is about; [table] is the object, except for [CommentTarget.SCHEMA].
 * @property targetSchema the schema a [StatementKind.COMMENT] on a schema names.
 * @property column the column a [StatementKind.COMMENT] on a column names.
 * @property indexName the name of the index of a [StatementKind.CREATE_INDEX].
 * @property namedSchemas the schemas of the qualified names (an identifier, a dot, an identifier) in the body of a
 *   [StatementKind.CREATE_TABLE] and in the part of a [StatementKind.CREATE_INDEX] after the table name: functions,
 *   types, collations and operator classes.
 */
public data class DumpStatement(
    public val kind: StatementKind,
    public val text: String,
    public val line: Long,
    public val table: TableRef?,
    public val schema: String?,
    public val extension: ExtensionDef?,
    public val constraint: String?,
    public val referenced: TableRef?,
    public val columns: List<String>?,
    public val sequence: TableRef? = null,
    public val ownerTable: TableRef? = null,
    public val commentOn: CommentTarget? = null,
    public val targetSchema: String? = null,
    public val column: String? = null,
    public val namedSchemas: Set<String> = emptySet(),
    public val indexName: String? = null,
)

/** The kind of object a `COMMENT ON` statement of the dump is about. */
public enum class CommentTarget {
    SCHEMA,
    TABLE,
    COLUMN,
    SEQUENCE,
    VIEW,
}

/**
 * One `COPY` block of the dump.
 *
 * @property rows number of data lines of the block.
 * @property line line of the file where the `COPY` statement starts.
 */
public data class CopyInfo(
    public val table: TableRef,
    public val columns: List<String>?,
    public val rows: Long,
    public val line: Long,
)

/** A foreign key added by the dump. */
public data class ForeignKeyInfo(
    public val name: String,
    public val table: TableRef,
    public val referenced: TableRef,
)

/**
 * A `setval` of the dump: [sequence] is set for the form that names the sequence, [ownerTable] for the
 * `pg_get_serial_sequence` form; [line] is the line of the statement.
 */
public data class SequenceValueInfo(
    public val sequence: TableRef?,
    public val ownerTable: TableRef?,
    public val line: Long,
)

/**
 * What a whole read of the dump found. [statements] counts every statement, `COPY` statements included.
 *
 * @property dataOrderCycle the `schema.name` lines of the header's `data-order-cycle` entries.
 * @property droppedForeignKeys the names of the header's `dropped-foreign-key` entries.
 * @property outsideForeignKeys the foreign keys (also in [foreignKeys]) whose referenced table the dump does not create
 *   before them.
 * @property indexes the name of every index the dump creates, in the schema of its table.
 * @property sequenceValues every `setval` of the dump.
 */
public data class PostgresDumpInventory(
    override val header: DumpHeader,
    override val stamp: FileStamp,
    public val schemas: List<String>,
    public val extensions: List<ExtensionDef>,
    public val sequences: List<TableRef>,
    override val tables: List<TableRef>,
    override val views: List<TableRef>,
    public val copies: List<CopyInfo>,
    public val foreignKeys: List<ForeignKeyInfo>,
    public val dataOrderCycle: List<String>,
    public val droppedForeignKeys: List<String>,
    override val statements: Int,
    public val outsideForeignKeys: List<ForeignKeyInfo>,
    public val indexes: List<TableRef>,
    public val sequenceValues: List<SequenceValueInfo>,
) : RestoreInventory {
    /**
     * The created schemas plus the schema of every table, sequence, view and extension. Never `pg_catalog`: it is the
     * system schema, an extension may only be installed there, and a restore never looks for objects in it.
     */
    public val usedSchemas: Set<String>
        get() = buildSet {
            addAll(schemas)
            (tables + sequences + views).forEach { ref -> ref.schema?.let { add(it) } }
            extensions.forEach { add(it.schema) }
            remove("pg_catalog")
        }
}

/**
 * Reads a Rowcrane PostgreSQL dump (gzip, plain SQL) and accepts only what the Rowcrane writer produces: a `psql`
 * meta-command, any other statement, a `COPY` into a table the dump does not create, or a statement the header's
 * content does not allow is refused with a [RestoreFormatException]. The file is streamed: the only text kept in memory
 * is the statement being read.
 *
 * The writer ends a dump without a marker line, so completeness comes from the gzip stream: a file that ends early
 * surfaces as [FormatReason.TRUNCATED].
 */
public object PostgresDumpReader {

    /**
     * Reads the whole file once and checks every statement. [cancel] is checked at least once per MiB of compressed
     * input.
     *
     * @throws RestoreCancelledException when [cancel] is cancelled while the file is read.
     */
    public fun inventory(path: Path, cancel: CancelToken = CancelToken.never): PostgresDumpInventory {
        DumpInput.open(path).use { input ->
            val scan = Scan(input, null, cancel)
            val collector = Collector()
            scan.run(
                onStatement = { collector.add(it) },
                onCopy = { statement, stream ->
                    collector.add(statement)
                    collector.copies.add(CopyInfo(statement.table!!, statement.columns, countLines(stream), statement.line))
                },
            )
            return PostgresDumpInventory(
                header = scan.header,
                stamp = input.stamp,
                schemas = collector.schemas,
                extensions = collector.extensions,
                sequences = collector.sequences,
                tables = collector.tables,
                views = collector.views,
                copies = collector.copies,
                foreignKeys = collector.foreignKeys,
                dataOrderCycle = scan.dataOrderCycle,
                droppedForeignKeys = scan.droppedForeignKeys,
                statements = scan.statements,
                outsideForeignKeys = collector.outsideForeignKeys,
                indexes = collector.indexes,
                sequenceValues = collector.sequenceValues,
            )
        }
    }

    /**
     * Streams the file again and applies the same checks to every statement. Statements other than `COPY` go to
     * [onStatement]; a `COPY` goes to [onCopy] with the bytes of its data (the newline before `\.` included, `\.`
     * excluded), which the callback must read to the end. [onRead] gets the compressed bytes read and the compressed
     * size at least once per MiB of compressed input and at the end.
     *
     * @throws RestoreFormatException with [FormatReason.FILE_CHANGED] when the file is not the one of [inventory].
     */
    public fun read(
        path: Path,
        inventory: PostgresDumpInventory,
        onStatement: (DumpStatement) -> Unit,
        onCopy: (DumpStatement, InputStream) -> Unit,
        onRead: (Long, Long) -> Unit,
    ) {
        if (FileStamp.of(path) != inventory.stamp) throw RestoreFormatException(0, FormatReason.FILE_CHANGED, null)
        DumpInput.open(path).use { input ->
            if (input.stamp != inventory.stamp) throw RestoreFormatException(0, FormatReason.FILE_CHANGED, null)
            Scan(input, onRead).run(onStatement, onCopy)
        }
    }

    private fun countLines(stream: InputStream): Long {
        val chunk = ByteArray(CHUNK)
        var rows = 0L
        while (true) {
            val n = stream.read(chunk)
            if (n < 0) return rows
            for (i in 0 until n) if (chunk[i] == NEWLINE) rows++
        }
    }

    private class Collector {
        val schemas = ArrayList<String>()
        val extensions = ArrayList<ExtensionDef>()
        val sequences = ArrayList<TableRef>()
        val tables = ArrayList<TableRef>()
        private val tableSet = HashSet<TableRef>()
        val views = ArrayList<TableRef>()
        val copies = ArrayList<CopyInfo>()
        val foreignKeys = ArrayList<ForeignKeyInfo>()
        val outsideForeignKeys = ArrayList<ForeignKeyInfo>()
        val indexes = ArrayList<TableRef>()
        val sequenceValues = ArrayList<SequenceValueInfo>()

        fun add(s: DumpStatement) {
            when (s.kind) {
                StatementKind.CREATE_SCHEMA -> schemas.add(s.schema!!)
                StatementKind.CREATE_EXTENSION -> extensions.add(s.extension!!)
                StatementKind.CREATE_SEQUENCE -> sequences.add(s.table!!)
                StatementKind.CREATE_TABLE -> {
                    tables.add(s.table!!)
                    tableSet.add(s.table)
                }
                StatementKind.CREATE_VIEW -> views.add(s.table!!)
                StatementKind.ADD_FOREIGN_KEY -> {
                    val key = ForeignKeyInfo(s.constraint!!, s.table!!, s.referenced!!)
                    foreignKeys.add(key)
                    if (key.referenced !in tableSet) outsideForeignKeys.add(key)
                }
                StatementKind.CREATE_INDEX -> indexes.add(TableRef(s.table!!.schema, s.indexName!!))
                StatementKind.SET_SEQUENCE_VALUE -> sequenceValues.add(SequenceValueInfo(s.sequence, s.ownerTable, s.line))
                else -> Unit
            }
        }
    }

    /** One pass over the file: the header, then the statements and the `COPY` blocks. */
    private class Scan(
        private val input: DumpInput,
        private val onRead: ((Long, Long) -> Unit)?,
        private val cancel: CancelToken = CancelToken.never,
    ) {
        private val buf = ByteArray(BUFFER)
        private var pos = 0
        private var limit = 0
        private var eof = false
        private val lexer = PostgresSqlLexer()
        private var lastReported = 0L
        private var lastChecked = 0L
        private val created = HashSet<TableRef>()
        private val schemasCreated = HashSet<String>()
        private val sequencesCreated = HashSet<TableRef>()
        private val viewsCreated = HashSet<TableRef>()
        private var tableCount = 0
        private var viewCount = 0
        private var sequenceCount = 0
        private var extensionCount = 0

        lateinit var header: DumpHeader
            private set
        var dataOrderCycle: List<String> = emptyList()
            private set
        var droppedForeignKeys: List<String> = emptyList()
            private set
        var statements = 0
            private set

        fun run(onStatement: (DumpStatement) -> Unit, onCopy: (DumpStatement, InputStream) -> Unit) {
            readHeader()
            while (true) {
                if (pos == limit && !fill()) break
                val b = buf[pos++].toInt() and 0xff
                when (lexer.accept(b)) {
                    PostgresSqlLexer.Event.NONE -> Unit
                    PostgresSqlLexer.Event.META_COMMAND ->
                        throw RestoreFormatException(lexer.line, FormatReason.PSQL_META_COMMAND, null)
                    PostgresSqlLexer.Event.STATEMENT -> statement(onStatement, onCopy)
                }
            }
            lexer.unterminatedLine()?.let { throw RestoreFormatException(it, FormatReason.UNTERMINATED_STATEMENT, null) }
            checkCounts()
            onRead?.invoke(input.compressedRead, input.compressedTotal)
        }

        private fun statement(onStatement: (DumpStatement) -> Unit, onCopy: (DumpStatement, InputStream) -> Unit) {
            val text = lexer.statementText()
            val line = lexer.statementLine
            val statement = DumpClassifier(lexer.tokens, text, line).classify()
                ?: throw RestoreFormatException(line, FormatReason.UNSUPPORTED_STATEMENT, text)
            lexer.next()
            check(statement)
            statements++
            when (statement.kind) {
                StatementKind.CREATE_SCHEMA -> schemasCreated.add(statement.schema!!)
                StatementKind.CREATE_TABLE -> {
                    created.add(statement.table!!)
                    tableCount++
                }
                StatementKind.CREATE_SEQUENCE -> {
                    sequencesCreated.add(statement.table!!)
                    sequenceCount++
                }
                StatementKind.CREATE_VIEW -> {
                    viewsCreated.add(statement.table!!)
                    viewCount++
                }
                StatementKind.CREATE_EXTENSION -> extensionCount++
                else -> Unit
            }
            if (statement.kind != StatementKind.COPY) {
                onStatement(statement)
                return
            }
            // The data starts on the line after the statement; anything else on its line is not the writer's shape.
            if (pos == limit && !fill()) throw RestoreFormatException(line, FormatReason.UNTERMINATED_COPY, null)
            if (buf[pos] != NEWLINE) throw RestoreFormatException(line, FormatReason.UNSUPPORTED_STATEMENT, text)
            pos++
            lexer.line++
            val stream = CopyStream(line)
            onCopy(statement, stream)
            stream.drain()
        }

        private fun check(s: DumpStatement) {
            val allowed = when (header.content) {
                DumpContent.STRUCTURE -> s.kind != StatementKind.COPY && s.kind != StatementKind.SET_SEQUENCE_VALUE
                DumpContent.DATA ->
                    s.kind == StatementKind.SET || s.kind == StatementKind.COPY || s.kind == StatementKind.SET_SEQUENCE_VALUE
                DumpContent.STRUCTURE_AND_DATA -> true
            }
            if (!allowed) throw RestoreFormatException(s.line, FormatReason.NOT_ALLOWED_FOR_CONTENT, s.text)
            // The four SET lines open the file, in the writer's order, and nothing else is a SET.
            val expectedSet = SET_ORDER.getOrNull(statements)
            if (if (expectedSet != null) s.text != expectedSet else s.kind == StatementKind.SET) {
                throw RestoreFormatException(s.line, FormatReason.UNSUPPORTED_STATEMENT, s.text)
            }
            if (header.content != DumpContent.DATA) checkReferences(s)
            if (s.kind == StatementKind.COPY && header.content != DumpContent.DATA && s.table!! !in created) {
                throw RestoreFormatException(s.line, FormatReason.COPY_TARGET_NOT_IN_DUMP, s.text)
            }
        }

        /**
         * In a dump with structure, every object a statement names is created by an earlier statement of the file, except
         * the referenced table of a foreign key: such a key is listed as an outside foreign key and only replace mode may
         * restore it.
         */
        private fun checkReferences(s: DumpStatement) {
            fun schemaKnown(name: String?) = name != null && (name == PUBLIC || name in schemasCreated)
            // Unqualified names resolve in pg_catalog only (the restore pins an empty search path).
            fun namedKnown() = s.namedSchemas.all { it == PG_CATALOG || schemaKnown(it) }
            val known = when (s.kind) {
                StatementKind.CREATE_SEQUENCE, StatementKind.CREATE_VIEW -> schemaKnown(s.table!!.schema)
                StatementKind.CREATE_TABLE -> schemaKnown(s.table!!.schema) && namedKnown()
                StatementKind.CREATE_EXTENSION -> s.extension!!.schema == PG_CATALOG || schemaKnown(s.extension.schema)
                // The referenced table may be outside the dump (an outside foreign key); the parser requires it qualified.
                StatementKind.ADD_FOREIGN_KEY -> s.table in created
                StatementKind.CREATE_INDEX -> s.table in created && namedKnown()
                StatementKind.ALTER_SEQUENCE_OWNED_BY -> s.table in sequencesCreated && s.ownerTable in created
                StatementKind.SET_SEQUENCE_VALUE -> s.sequence in sequencesCreated || s.ownerTable in created
                StatementKind.COMMENT -> when (s.commentOn!!) {
                    CommentTarget.SCHEMA -> schemaKnown(s.targetSchema)
                    CommentTarget.TABLE -> s.table in created
                    CommentTarget.COLUMN -> s.table in created && s.column != null
                    CommentTarget.SEQUENCE -> s.table in sequencesCreated
                    CommentTarget.VIEW -> s.table in viewsCreated
                }
                else -> true
            }
            if (!known) throw RestoreFormatException(s.line, FormatReason.REFERENCE_OUTSIDE_DUMP, s.text)
        }

        /**
         * A gzip file cut at a member boundary reads as complete; the header counts of a dump with structure tell it
         * apart. Reported at the last line read.
         */
        private fun checkCounts() {
            if (header.content == DumpContent.DATA) return
            val counts = header.objectCounts
            val complete = counts["tables"] == tableCount && counts["views"] == viewCount &&
                counts["sequences"] == sequenceCount && counts["extensions"] == extensionCount
            if (!complete) {
                val lastLine = if (limit > 0 && buf[limit - 1] == NEWLINE) lexer.line - 1 else lexer.line
                throw input.truncated(lastLine)
            }
        }

        /** Reads the comment lines at the top; stops, without consuming it, at the first line that does not start with `-- `. */
        private fun readHeader() {
            val lines = ArrayList<String>()
            val current = ByteArrayOutputStream()
            var total = 0L
            while (true) {
                ensure(3)
                if (limit - pos < 3 || buf[pos] != DASH || buf[pos + 1] != DASH || buf[pos + 2] != SPACE) break
                current.reset()
                while (true) {
                    if (pos == limit && !fill()) break
                    val b = buf[pos++]
                    if (++total > MAX_STATEMENT_BYTES) throw RestoreFormatException(1, FormatReason.STATEMENT_TOO_LARGE, null)
                    if (b == NEWLINE) break
                    current.write(b.toInt())
                    if (current.size() > MAX_HEADER_LINE) throw RestoreFormatException(lines.size + 1L, FormatReason.NOT_A_ROWCRANE_DUMP, null)
                }
                lines.add(current.toString(Charsets.UTF_8))
                if (lines.size > MAX_HEADER_LINES) throw RestoreFormatException(lines.size.toLong(), FormatReason.NOT_A_ROWCRANE_DUMP, null)
            }
            val parsed = DumpHeader.parse(lines) ?: throw RestoreFormatException(1, FormatReason.NOT_A_ROWCRANE_DUMP, null)
            if (parsed.engine != Engine.POSTGRESQL) throw RestoreFormatException(1, FormatReason.WRONG_ENGINE, null)
            header = parsed
            dataOrderCycle = lines.filter { it.startsWith(DATA_ORDER_CYCLE) }.map { it.removePrefix(DATA_ORDER_CYCLE) }
            droppedForeignKeys = lines.filter { it.startsWith(DROPPED_FOREIGN_KEY) }.map { it.removePrefix(DROPPED_FOREIGN_KEY) }
            lexer.line = lines.size + 1L
        }

        /** Refills the empty buffer. Returns false at the end of the input. */
        private fun fill(): Boolean {
            if (eof) return false
            val n = readInto(0, buf.size)
            if (n <= 0) {
                eof = true
                return false
            }
            pos = 0
            limit = n
            reportProgress()
            return true
        }

        /** Makes at least [count] bytes available from [pos], unless the input ends first. */
        private fun ensure(count: Int) {
            if (limit - pos >= count || eof) return
            val remaining = limit - pos
            System.arraycopy(buf, pos, buf, 0, remaining)
            pos = 0
            limit = remaining
            while (limit < count) {
                val n = readInto(limit, buf.size - limit)
                if (n <= 0) {
                    eof = true
                    return
                }
                limit += n
            }
            reportProgress()
        }

        private fun readInto(offset: Int, length: Int): Int =
            try {
                input.stream.read(buf, offset, length)
            } catch (_: EOFException) {
                throw input.truncated(lexer.line)
            } catch (_: ZipException) {
                throw input.truncated(lexer.line)
            }

        private fun reportProgress() {
            val read = input.compressedRead
            if (read - lastChecked >= PROGRESS_STEP) {
                lastChecked = read
                if (cancel.cancelled) throw RestoreCancelledException()
            }
            val callback = onRead ?: return
            if (read - lastReported >= PROGRESS_STEP) {
                lastReported = read
                callback(read, input.compressedTotal)
            }
        }

        /** The data bytes of one `COPY` block, up to the line that is exactly `\.`. */
        inner class CopyStream(private val copyLine: Long) : InputStream() {
            private var lineStart = true
            private var done = false
            private val single = ByteArray(1)

            override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (done) return -1
                var n = 0
                while (n < len) {
                    if (pos == limit) {
                        if (n > 0) break
                        if (!fill()) throw RestoreFormatException(copyLine, FormatReason.UNTERMINATED_COPY, null)
                    }
                    if (lineStart && buf[pos] == BACKSLASH) {
                        ensure(3)
                        if (limit - pos >= 3 && buf[pos + 1] == DOT && buf[pos + 2] == NEWLINE) {
                            pos += 3
                            lexer.line++
                            done = true
                            return if (n > 0) n else -1
                        }
                    }
                    lineStart = false
                    val max = minOf(limit, pos + (len - n))
                    var end = pos
                    while (end < max && buf[end] != NEWLINE) end++
                    val hasNewline = end < max
                    val take = if (hasNewline) end + 1 - pos else end - pos
                    System.arraycopy(buf, pos, b, off + n, take)
                    pos += take
                    n += take
                    if (hasNewline) {
                        lineStart = true
                        lexer.line++
                    }
                }
                return n
            }

            /** Reads what the callback left unread, so the next statement starts at the right byte. */
            fun drain() {
                val sink = ByteArray(CHUNK)
                while (read(sink, 0, sink.size) >= 0) {
                    // Discarded.
                }
            }
        }
    }

    private const val BUFFER = 64 * 1024
    private const val CHUNK = 8 * 1024
    private const val PROGRESS_STEP = 1024L * 1024L
    private const val MAX_HEADER_LINE = 64 * 1024
    private const val MAX_HEADER_LINES = 1_000_000
    private const val DATA_ORDER_CYCLE = "-- data-order-cycle: "
    private const val DROPPED_FOREIGN_KEY = "-- dropped-foreign-key: "
    private const val PUBLIC = "public"
    private const val PG_CATALOG = "pg_catalog"
    private val SET_ORDER = listOf(
        "SET client_encoding = 'UTF8'",
        "SET standard_conforming_strings = on",
        "SET check_function_bodies = false",
        "SET search_path = ''",
    )
    private const val NEWLINE: Byte = '\n'.code.toByte()
    private const val BACKSLASH: Byte = '\\'.code.toByte()
    private const val DOT: Byte = '.'.code.toByte()
    private const val DASH: Byte = '-'.code.toByte()
    private const val SPACE: Byte = ' '.code.toByte()
}

/** Maps the tokens of one statement to a [DumpStatement], or returns null when the shape is not one the writer produces. */
private class DumpClassifier(private val tokens: List<SqlToken>, private val text: String, private val line: Long) {
    private var i = 0

    fun classify(): DumpStatement? {
        if (!plausible()) return null
        return classifyShape()
    }

    /**
     * A `;` token inside parentheses is never writer output (and splitters count parentheses differently), a string
     * that follows an escape string is read by the server as more of that escape string, and a string that starts where
     * a number ends is split differently by PostgreSQL 14 and 15+ (`1E'...'`).
     */
    private fun plausible(): Boolean {
        for ((index, token) in tokens.withIndex()) {
            if (token.kind == TokenKind.PUNCT && token.text == ";") return false
            if (token.kind == TokenKind.STRING && index > 0) {
                val previous = tokens[index - 1]
                if (previous.kind == TokenKind.STRING && previous.escape) return false
                if (previous.kind == TokenKind.NUMBER && previous.end == token.start) return false
            }
        }
        return true
    }

    private fun classifyShape(): DumpStatement? = when {
        word("set") -> setLine()
        word("create") -> create()
        word("alter") -> alter()
        word("copy") -> copy()
        word("select") -> setval()
        word("comment") -> comment()
        else -> null
    }

    private fun setLine(): DumpStatement? = if (text in SET_LINES) make(StatementKind.SET) else null

    private fun create(): DumpStatement? {
        if (word("schema")) {
            val name = identifier() ?: return null
            return if (atEnd) make(StatementKind.CREATE_SCHEMA, schema = name) else null
        }
        if (word("extension")) {
            if (!(word("if") && word("not") && word("exists"))) return null
            val name = identifier() ?: return null
            if (!(word("with") && word("schema"))) return null
            val schema = identifier() ?: return null
            return if (atEnd) make(StatementKind.CREATE_EXTENSION, extension = ExtensionDef(name, schema)) else null
        }
        if (word("sequence")) {
            val sequence = qualifiedName() ?: return null
            return if (sequenceOptions()) make(StatementKind.CREATE_SEQUENCE, table = sequence) else null
        }
        if (word("view")) {
            val view = qualifiedName() ?: return null
            return if (word("as") && !atEnd) make(StatementKind.CREATE_VIEW, table = view) else null
        }
        val unlogged = word("unlogged")
        if (word("table")) {
            val table = qualifiedName() ?: return null
            if (!punct("(")) return null
            val bodyStart = i
            var depth = 1
            var element = true
            var foreign = false
            while (depth > 0) {
                val token = tokens.getOrNull(i++) ?: return null
                // `REFERENCES` anywhere and `LIKE` as a table element reach a table the dump may not create.
                if (token.kind == TokenKind.WORD && (token.text == "references" || (element && depth == 1 && token.text == "like"))) {
                    foreign = true
                }
                element = false
                if (token.kind == TokenKind.PUNCT) {
                    if (token.text == "(") {
                        depth++
                    } else if (token.text == ")") {
                        depth--
                    } else if (token.text == "," && depth == 1) {
                        element = true
                    }
                }
            }
            if (!atEnd) return null
            if (foreign) throw RestoreFormatException(line, FormatReason.REFERENCE_OUTSIDE_DUMP, text)
            val named = namedSchemas(bodyStart, i) ?: return null
            return make(StatementKind.CREATE_TABLE, table = table, namedSchemas = named)
        }
        if (unlogged) return null
        word("unique")
        if (!word("index")) return null
        // `CONCURRENTLY` cannot run inside the restore transaction; as a bare word it would be read as the index name.
        if (tokens.getOrNull(i)?.let { it.kind == TokenKind.WORD && it.text == "concurrently" } == true) return null
        val indexName = identifier() ?: return null
        if (!word("on")) return null
        word("only")
        val table = qualifiedName() ?: return null
        // A third name part would make the parsed table a schema of another database.
        if (punct(".")) return null
        val named = namedSchemas(i, tokens.size) ?: return null
        return make(StatementKind.CREATE_INDEX, table = table, namedSchemas = named, indexName = indexName)
    }

    private fun alter(): DumpStatement? {
        if (word("sequence")) {
            val sequence = qualifiedName() ?: return null
            if (!(word("owned") && word("by"))) return null
            val owner = qualifiedName() ?: return null
            if (!punct(".") || identifier() == null || !atEnd) return null
            return make(StatementKind.ALTER_SEQUENCE_OWNED_BY, table = sequence, ownerTable = owner)
        }
        if (!word("table")) return null
        val table = qualifiedName() ?: return null
        if (!(word("add") && word("constraint"))) return null
        val constraint = identifier() ?: return null
        if (!(word("foreign") && word("key") && punct("("))) return null
        var depth = 1
        while (depth > 0) {
            val token = tokens.getOrNull(i++) ?: return null
            if (token.kind == TokenKind.PUNCT) {
                if (token.text == "(") depth++ else if (token.text == ")") depth--
            }
        }
        if (!word("references")) return null
        val referenced = qualifiedName() ?: return null
        if (!punct("(")) return null
        do {
            identifier() ?: return null
        } while (punct(","))
        if (!punct(")")) return null
        while (!atEnd) {
            val token = tokens[i++]
            if (token.kind != TokenKind.WORD || token.text !in FOREIGN_KEY_WORDS) return null
        }
        return make(StatementKind.ADD_FOREIGN_KEY, table = table, constraint = constraint, referenced = referenced)
    }

    private fun copy(): DumpStatement? {
        val table = qualifiedName() ?: return null
        var columns: List<String>? = null
        if (punct("(")) {
            val names = ArrayList<String>()
            do {
                names.add(identifier() ?: return null)
            } while (punct(","))
            if (!punct(")")) return null
            columns = names
        }
        if (!(word("from") && word("stdin") && atEnd)) return null
        return make(StatementKind.COPY, table = table, columns = columns)
    }

    private fun setval(): DumpStatement? {
        if (!(word("pg_catalog") && punct(".") && word("setval") && punct("("))) return null
        var sequence: TableRef? = null
        var ownerTable: TableRef? = null
        val literal = stringToken()
        if (literal != null) {
            sequence = regclass(literal) ?: return null
        } else {
            if (!(word("pg_catalog") && punct(".") && word("pg_get_serial_sequence") && punct("("))) return null
            ownerTable = regclass(stringToken() ?: return null) ?: return null
            if (!(punct(",") && stringToken() != null && punct(")"))) return null
        }
        if (!punct(",")) return null
        punct("-")
        if (!integer() || !punct(",") || !(word("true") || word("false")) || !punct(")") || !atEnd) return null
        return make(StatementKind.SET_SEQUENCE_VALUE, sequence = sequence, ownerTable = ownerTable)
    }

    private fun comment(): DumpStatement? {
        if (!word("on")) return null
        var table: TableRef? = null
        var schema: String? = null
        var column: String? = null
        val target = when {
            word("schema") -> {
                schema = identifier() ?: return null
                CommentTarget.SCHEMA
            }
            word("table") -> {
                table = qualifiedName() ?: return null
                CommentTarget.TABLE
            }
            word("column") -> {
                table = qualifiedName() ?: return null
                if (!punct(".")) return null
                column = identifier() ?: return null
                CommentTarget.COLUMN
            }
            word("sequence") -> {
                table = qualifiedName() ?: return null
                CommentTarget.SEQUENCE
            }
            word("view") -> {
                table = qualifiedName() ?: return null
                CommentTarget.VIEW
            }
            else -> return null
        }
        // The name ends here: a longer one would name another object than the one parsed.
        if (!word("is")) return null
        return make(StatementKind.COMMENT, table = table, commentOn = target, targetSchema = schema, column = column)
    }

    /** The clauses of `PostgresDdlRenderer.sequenceClauses`, in any order. */
    private fun sequenceOptions(): Boolean {
        while (!atEnd) {
            val ok = when {
                word("as") -> word("smallint") || word("integer") || word("bigint")
                word("increment") -> word("by") && signedInteger()
                word("minvalue") || word("maxvalue") || word("cache") -> signedInteger()
                word("start") -> word("with") && signedInteger()
                word("cycle") -> true
                word("no") -> word("cycle")
                else -> false
            }
            if (!ok) return false
        }
        return true
    }

    private fun signedInteger(): Boolean {
        punct("-")
        return integer()
    }

    private fun make(
        kind: StatementKind,
        table: TableRef? = null,
        schema: String? = null,
        extension: ExtensionDef? = null,
        constraint: String? = null,
        referenced: TableRef? = null,
        columns: List<String>? = null,
        sequence: TableRef? = null,
        ownerTable: TableRef? = null,
        commentOn: CommentTarget? = null,
        targetSchema: String? = null,
        column: String? = null,
        namedSchemas: Set<String> = emptySet(),
        indexName: String? = null,
    ) = DumpStatement(
        kind, text, line, table, schema, extension, constraint, referenced, columns,
        sequence, ownerTable, commentOn, targetSchema, column, namedSchemas, indexName,
    )

    /**
     * The schemas of the qualified names in tokens [from] until [to]: a name, a dot and a name, outside quotes and
     * comments (the lexer has set those aside). Null when a name has three parts, which would name a database.
     */
    private fun namedSchemas(from: Int, to: Int): Set<String>? {
        fun isName(k: Int) = tokens[k].kind == TokenKind.WORD || tokens[k].kind == TokenKind.QUOTED_IDENT
        fun isDot(k: Int) = tokens[k].kind == TokenKind.PUNCT && tokens[k].text == "."
        val schemas = LinkedHashSet<String>()
        var k = from
        while (k < to) {
            // `U&"..."` and `$n` are never writer output, and the lexer hides a qualifier behind them.
            if (tokens[k].kind == TokenKind.OTHER) return null
            if (!isName(k)) {
                k++
                continue
            }
            var last = k
            var parts = 1
            while (last + 2 < to && isDot(last + 1) && isName(last + 2)) {
                last += 2
                parts++
            }
            // A name followed by a dot qualifies whatever comes after it, an operator included: `OPERATOR(prod.+)`.
            val dotAfter = last + 1 < to && isDot(last + 1)
            if (parts >= 3 || (parts == 2 && dotAfter)) return null
            if (parts == 2 || dotAfter) schemas.add(tokens[k].text)
            k = last + 1
        }
        return schemas
    }

    private val atEnd: Boolean get() = i == tokens.size

    /** The text of a string with its backslashes decoded: `\\` is one backslash in an escape string; anything else null. */
    private fun unescaped(token: SqlToken): String? {
        val text = token.text
        if ('\\' !in text) return text
        if (!token.escape) return null
        val out = StringBuilder()
        var k = 0
        while (k < text.length) {
            val c = text[k++]
            if (c != '\\') {
                out.append(c)
            } else if (k < text.length && text[k] == '\\') {
                out.append('\\')
                k++
            } else {
                return null
            }
        }
        return out.toString()
    }

    /**
     * Reads the text of a string as the `regclass` input `schema.name`: two identifiers, quoted or plain, joined by a dot,
     * with no blank. An escape string may hold doubled backslashes (what the writer emits for a name with a backslash);
     * any other backslash is refused. Returns null for anything else.
     */
    private fun regclass(token: SqlToken): TableRef? {
        val text = unescaped(token) ?: return null
        var at = 0

        fun part(): String? {
            if (at >= text.length) return null
            val out = StringBuilder()
            if (text[at] == '"') {
                at++
                while (true) {
                    if (at >= text.length) return null
                    val c = text[at++]
                    if (c != '"') {
                        out.append(c)
                    } else if (at < text.length && text[at] == '"') {
                        out.append('"')
                        at++
                    } else {
                        break
                    }
                }
            } else {
                val first = text[at]
                if (!(first in 'a'..'z' || first in 'A'..'Z' || first == '_' || first.code >= 0x80)) return null
                while (at < text.length && text[at] != '.') {
                    val c = text[at]
                    if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '$' || c.code >= 0x80)) return null
                    out.append(if (c in 'A'..'Z') c + 32 else c)
                    at++
                }
            }
            return out.toString().takeIf { it.isNotEmpty() }
        }

        val schema = part() ?: return null
        if (at >= text.length || text[at++] != '.') return null
        val name = part() ?: return null
        return if (at == text.length) TableRef(schema, name) else null
    }

    private fun word(expected: String): Boolean {
        val token = tokens.getOrNull(i) ?: return false
        if (token.kind != TokenKind.WORD || token.text != expected) return false
        i++
        return true
    }

    private fun punct(expected: String): Boolean {
        val token = tokens.getOrNull(i) ?: return false
        if (token.kind != TokenKind.PUNCT || token.text != expected) return false
        i++
        return true
    }

    private fun stringToken(): SqlToken? {
        val token = tokens.getOrNull(i) ?: return null
        if (token.kind != TokenKind.STRING) return null
        i++
        return token
    }

    private fun integer(): Boolean {
        val token = tokens.getOrNull(i) ?: return false
        if (token.kind != TokenKind.NUMBER || token.text.isEmpty() || !token.text.all { it in '0'..'9' }) return false
        i++
        return true
    }

    private fun identifier(): String? {
        val token = tokens.getOrNull(i) ?: return null
        if (token.kind != TokenKind.WORD && token.kind != TokenKind.QUOTED_IDENT) return null
        i++
        return token.text
    }

    /** `schema.name`; the writer always qualifies, and a dump restores with an empty search path. */
    private fun qualifiedName(): TableRef? {
        val schema = identifier() ?: return null
        if (!punct(".")) return null
        val name = identifier() ?: return null
        if (schema.isBlank() || name.isBlank()) return null
        return TableRef(schema, name)
    }

    private companion object {
        val SET_LINES = setOf(
            "SET client_encoding = 'UTF8'",
            "SET standard_conforming_strings = on",
            "SET check_function_bodies = false",
            "SET search_path = ''",
        )
        val FOREIGN_KEY_WORDS = setOf(
            "on", "update", "delete", "no", "action", "restrict", "cascade", "set", "null", "default",
            "deferrable", "not", "initially", "deferred", "immediate",
        )
    }
}
