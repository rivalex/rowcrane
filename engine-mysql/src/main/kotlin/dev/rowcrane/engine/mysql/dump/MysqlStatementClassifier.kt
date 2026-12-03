package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreFormatException

/** A token with its text: a backtick identifier holds the name it stands for. */
internal class MysqlTk(val kind: MysqlTokenKind, val text: String) {
    val lower: String get() = text.lowercase()
}

/** A foreign key of an `ALTER TABLE` statement. */
internal class ParsedForeignKey(
    val name: String,
    val columns: List<String>,
    val referenced: String,
    val referencedColumns: List<String>,
)

/** What the shape check learned from one statement. */
internal class ParsedStatement(
    val kind: MysqlStatementKind,
    val table: String? = null,
    val columns: List<String>? = null,
    val foreignKey: ParsedForeignKey? = null,
    val collations: Set<String> = emptySet(),
)

/**
 * Maps the tokens of one statement to a [ParsedStatement], or returns null when the shape is not one the Rowcrane
 * writer produces. A name followed by a dot (a database qualifier) is a [FormatReason.QUALIFIED_NAME].
 *
 * The accepted shapes are the lines the writer puts around the data, `CREATE TABLE`, the `INSERT` head (the rows are
 * checked by [MysqlRowValidator]), `ALTER TABLE ... ADD` of indexes or one foreign key, `ALTER TABLE ...
 * AUTO_INCREMENT=<n>` and `CREATE ALGORITHM=<a> SQL SECURITY <s> VIEW`.
 */
internal class MysqlStatementClassifier(
    private val tokens: List<MysqlTk>,
    private val text: String?,
    private val line: Long,
    private val cancel: CancelToken = CancelToken.never,
) {
    private var i = 0
    private val collations = LinkedHashSet<String>()

    fun classify(): ParsedStatement? {
        if (tokens.isEmpty()) return null
        return when {
            word("set") -> if (text in SET_TEXTS) ParsedStatement(MysqlStatementKind.SET) else null
            word("create") -> create()
            word("alter") -> {
                checkQualified(0, tokens.size)
                alter()
            }
            else -> null
        }
    }

    /** The head of an `INSERT` up to and including `VALUES`. */
    fun insertHead(): ParsedStatement? {
        checkQualified(0, tokens.size)
        if (!(word("insert") && word("into"))) return null
        val table = name() ?: return null
        val columns = nameList() ?: return null
        if (!(word("values") && atEnd)) return null
        return ParsedStatement(MysqlStatementKind.INSERT, table = table, columns = columns)
    }

    private fun create(): ParsedStatement? {
        if (word("table")) {
            checkQualified(0, tokens.size)
            return createTable()
        }
        if (tokens.getOrNull(i)?.let { it.kind == MysqlTokenKind.WORD && it.lower == "algorithm" } == true) return createView()
        return null
    }

    private fun createTable(): ParsedStatement? {
        val table = name() ?: return null
        if (!punct("(")) return null
        var depth = 1
        var previous: MysqlTk? = null
        while (depth > 0) {
            val token = tokens.getOrNull(i++) ?: return null
            if (token.kind == MysqlTokenKind.WORD) {
                when (token.lower) {
                    // A reference, a copy or a query would reach a table the dump may not create.
                    "references", "select" -> return null
                    "like" -> if (depth == 1 && previous != null && (isPunct(previous, "(") || isPunct(previous, ","))) return null
                    "collate" -> {
                        optionalEquals()
                        collations.add(nameOrString() ?: return null)
                    }
                    "character" -> if (word("set")) {
                        optionalEquals()
                        charsetWithImplied(nameOrString() ?: return null)
                    }
                }
            } else if (token.kind == MysqlTokenKind.PUNCT) {
                if (token.text == "(") depth++ else if (token.text == ")") depth--
            }
            previous = token
        }
        return if (options()) ParsedStatement(MysqlStatementKind.CREATE_TABLE, table = table, collations = collations) else null
    }

    /** A column `CHARACTER SET x` with no `COLLATE` right after it stands for the default collation of x. */
    private fun charsetWithImplied(charset: String) {
        val next = tokens.getOrNull(i)
        if (next != null && next.kind == MysqlTokenKind.WORD && next.lower == "collate") return
        MysqlCollations.defaultFor(charset)?.let { collations.add(it) }
    }

    /** The table options after the closing parenthesis. */
    private fun options(): Boolean {
        var charset: String? = null
        var hasCollate = false
        while (!atEnd) {
            var token = tokens[i++]
            if (token.kind == MysqlTokenKind.WORD && token.lower == "default") token = tokens.getOrNull(i++) ?: return false
            if (token.kind != MysqlTokenKind.WORD) return false
            when (token.lower) {
                "charset" -> {
                    optionalEquals()
                    charset = nameOrString() ?: return false
                }
                "character" -> {
                    if (!word("set")) return false
                    optionalEquals()
                    charset = nameOrString() ?: return false
                }
                "collate" -> {
                    optionalEquals()
                    collations.add(nameOrString() ?: return false)
                    hasCollate = true
                }
                "engine" -> {
                    optionalEquals()
                    // The engines the dump census allows; a table of any other engine (FEDERATED) reaches another server.
                    if ((nameOrString() ?: return false).lowercase() !in ENGINES) return false
                }
                // Options that point at a file or another server are never writer output.
                "connection", "data", "index" -> return false
                "auto_increment" -> {
                    optionalEquals()
                    if (!integer()) return false
                }
                "comment" -> {
                    optionalEquals()
                    if (tokens.getOrNull(i)?.kind != MysqlTokenKind.STRING) return false
                    i++
                }
                in GENERIC_OPTIONS -> {
                    optionalEquals()
                    val value = tokens.getOrNull(i++) ?: return false
                    if (value.kind != MysqlTokenKind.WORD && value.kind != MysqlTokenKind.NUMBER && value.kind != MysqlTokenKind.STRING) return false
                }
                else -> return false
            }
        }
        if (charset != null && !hasCollate) MysqlCollations.defaultFor(charset)?.let { collations.add(it) }
        return true
    }

    private fun alter(): ParsedStatement? {
        if (!word("table")) return null
        val table = name() ?: return null
        if (word("auto_increment")) {
            if (!(punct("=") && integer() && atEnd)) return null
            return ParsedStatement(MysqlStatementKind.AUTO_INCREMENT, table = table)
        }
        var foreignKey: ParsedForeignKey? = null
        var indexes = 0
        while (true) {
            if (!word("add")) return null
            if (word("constraint")) {
                if (foreignKey != null || indexes > 0) return null
                foreignKey = foreignKey() ?: return null
            } else {
                if (foreignKey != null) return null
                if (!index()) return null
                indexes++
            }
            if (atEnd) break
            if (!punct(",")) return null
        }
        return if (foreignKey != null) {
            ParsedStatement(MysqlStatementKind.ADD_FOREIGN_KEY, table = table, foreignKey = foreignKey)
        } else {
            ParsedStatement(MysqlStatementKind.ADD_INDEXES, table = table)
        }
    }

    /** `[UNIQUE |FULLTEXT |SPATIAL ]{KEY|INDEX} [name] (parts)` or `PRIMARY KEY (parts)`, then the index options. */
    private fun index(): Boolean {
        if (word("primary")) {
            if (!word("key")) return false
        } else {
            listOf("unique", "fulltext", "spatial").any { word(it) }
            if (!(word("key") || word("index"))) return false
        }
        val name = tokens.getOrNull(i)
        val after = tokens.getOrNull(i + 1)
        if (name != null && isName(name) && after != null && isPunct(after, "(")) i++
        if (!balanced()) return false
        while (!atEnd && !isPunct(tokens[i], ",")) {
            when {
                word("using") -> if (!(word("btree") || word("hash"))) return false
                word("comment") -> {
                    if (tokens.getOrNull(i)?.kind != MysqlTokenKind.STRING) return false
                    i++
                }
                word("invisible") || word("visible") -> Unit
                else -> return false
            }
        }
        return true
    }

    private fun foreignKey(): ParsedForeignKey? {
        val name = name() ?: return null
        if (!(word("foreign") && word("key"))) return null
        val columns = nameList() ?: return null
        if (!word("references")) return null
        val referenced = name() ?: return null
        val referencedColumns = nameList() ?: return null
        var onDelete = false
        var onUpdate = false
        while (word("on")) {
            if (word("delete")) {
                if (onDelete) return null
                onDelete = true
            } else if (word("update")) {
                if (onUpdate) return null
                onUpdate = true
            } else {
                return null
            }
            if (!action()) return null
        }
        if (!atEnd && !isPunct(tokens[i], ",")) return null
        return ParsedForeignKey(name, columns, referenced, referencedColumns)
    }

    private fun action(): Boolean = when {
        word("cascade") || word("restrict") -> true
        word("no") -> word("action")
        word("set") -> word("null") || word("default")
        else -> false
    }

    private fun createView(): ParsedStatement? {
        // Names before the body are checked the same way as in any statement.
        word("algorithm")
        if (!(punct("=") && (word("undefined") || word("merge") || word("temptable")))) return null
        if (!(word("sql") && word("security") && (word("definer") || word("invoker")))) return null
        if (!word("view")) return null
        val headEnd = i
        val view = name() ?: return null
        checkQualified(headEnd, minOf(i + 1, tokens.size))
        if (!word("as")) return null
        var end = tokens.size
        // `WITH [CASCADED|LOCAL] CHECK OPTION` closes the statement.
        if (end - i >= 4 && wordAt(end - 1, "option") && wordAt(end - 2, "check")) {
            end -= 2
            if (wordAt(end - 1, "cascaded") || wordAt(end - 1, "local")) end--
            if (!wordAt(end - 1, "with")) return null
            end--
        }
        if (end <= i) return null
        val first = tokens[i]
        val selectLike = (first.kind == MysqlTokenKind.WORD && (first.lower == "select" || first.lower == "with")) || isPunct(first, "(")
        if (!selectLike) return null
        checkViewBody(i, end)
        return ParsedStatement(MysqlStatementKind.CREATE_VIEW, table = view)
    }

    /**
     * The writer strips the name of the dumped database from the text of a view, and a text that names another one is
     * never dumped. A name with three parts, a qualified routine call (`name.name(`) and a qualified name where a
     * table reference stands (after `FROM` of a query, `JOIN`, `STRAIGHT_JOIN` or `TABLE`, in a table list after a
     * comma, or at the start of a parenthesised group that is itself in such a place) are refused. A `table.column`
     * anywhere else is accepted, as is a `FROM` that is part of a function (`extract(year from x)`).
     *
     * The body is read once, forward, with a stack of the open groups: a body over [MAX_VIEW_TOKENS] tokens or nested
     * deeper than [MAX_VIEW_NESTING] is [FormatReason.STATEMENT_TOO_LARGE], and the cancel token is checked every
     * [CANCEL_CHECK_TOKENS] tokens.
     */
    private fun checkViewBody(from: Int, to: Int) {
        if (to - from > MAX_VIEW_TOKENS) throw RestoreFormatException(line, FormatReason.STATEMENT_TOO_LARGE, null)
        val groups = ArrayList<ViewGroup>()
        var group = ViewGroup(false)
        for (k in from until to) {
            if ((k - from) % CANCEL_CHECK_TOKENS == 0 && cancel.cancelled) throw RestoreCancelledException()
            val token = tokens[k]
            if (isName(token) && k + 1 < to && isPunct(tokens[k + 1], ".")) {
                val threeParts = k + 3 < to && isName(tokens[k + 2]) && isPunct(tokens[k + 3], ".")
                val routine = k + 3 < to && isName(tokens[k + 2]) && isPunct(tokens[k + 3], "(")
                if (threeParts || routine || tablePosition(from, k, group)) {
                    throw RestoreFormatException(line, FormatReason.QUALIFIED_NAME, text)
                }
            }
            if (token.kind == MysqlTokenKind.PUNCT) {
                if (token.text == "(") {
                    val opened = ViewGroup(tablePosition(from, k, group))
                    groups.add(group)
                    if (groups.size > MAX_VIEW_NESTING) throw RestoreFormatException(line, FormatReason.STATEMENT_TOO_LARGE, null)
                    group = opened
                } else if (token.text == ")") {
                    // A `)` with no open group hides what came before it, like a closed group does.
                    group = if (groups.isEmpty()) ViewGroup(false) else groups.removeAt(groups.size - 1)
                }
            } else if (token.kind == MysqlTokenKind.WORD) {
                group.see(token.lower, k > from && tokens[k - 1].kind == MysqlTokenKind.WORD && tokens[k - 1].lower == "for")
            }
        }
    }

    /**
     * True when the token at [k] stands where a table reference stands in the view body that starts at [from], given the
     * state of the group that holds it. The tokens before [k] have already been seen by [group].
     */
    private fun tablePosition(from: Int, k: Int, group: ViewGroup): Boolean {
        if (k <= from) return false
        val previous = tokens[k - 1]
        if (previous.kind == MysqlTokenKind.WORD) {
            return when (previous.lower) {
                "join", "table" -> true
                "straight_join" -> group.fromBeforeSelect
                "from" -> group.selectSeen
                else -> false
            }
        }
        if (isPunct(previous, "(")) return group.opensInTablePosition
        if (isPunct(previous, ",")) return group.listPosition
        return false
    }

    /**
     * What the forward pass over a view body knows about one open group (the body itself is the outermost one): a group
     * that is closed again leaves no trace in the group that holds it.
     *
     * @property opensInTablePosition true when the `(` that opened the group stands where a table reference stands.
     */
    private class ViewGroup(val opensInTablePosition: Boolean) {
        /** True when a `SELECT` came before in this group. */
        var selectSeen = false
            private set

        /** True when the last of `FROM` and `SELECT` in this group is a `FROM`: a `STRAIGHT_JOIN` there joins tables. */
        var fromBeforeSelect = false
            private set

        private var list: Boolean? = null

        /** True when a comma here separates tables: the last word that says which list it is decides, else the group's opening. */
        val listPosition: Boolean get() = list ?: opensInTablePosition

        /** Takes in the next word; [afterFor] is true when the word before it is `FOR` (an index hint). */
        fun see(word: String, afterFor: Boolean) {
            when (word) {
                "select" -> {
                    selectSeen = true
                    fromBeforeSelect = false
                    list = false
                }
                "from" -> {
                    list = selectSeen
                    fromBeforeSelect = true
                }
                "join", "on", "using" -> list = true
                "straight_join" -> list = fromBeforeSelect
                // `FOR ORDER BY` and `FOR GROUP BY` belong to an index hint, which sits inside a table list.
                "order", "group" -> if (!afterFor) list = false
                "where", "having", "limit", "union" -> list = false
            }
        }
    }

    /** A name followed by a dot between [from] and [to] is a database qualifier. */
    private fun checkQualified(from: Int, to: Int) {
        for (k in from until to - 1) {
            if (isName(tokens[k]) && isPunct(tokens[k + 1], ".")) throw RestoreFormatException(line, FormatReason.QUALIFIED_NAME, text)
        }
    }

    private fun isName(token: MysqlTk): Boolean = token.kind == MysqlTokenKind.WORD || token.kind == MysqlTokenKind.BACKTICK_IDENT

    private fun isPunct(token: MysqlTk, expected: String): Boolean = token.kind == MysqlTokenKind.PUNCT && token.text == expected

    private fun wordAt(index: Int, expected: String): Boolean {
        val token = tokens.getOrNull(index) ?: return false
        return token.kind == MysqlTokenKind.WORD && token.lower == expected
    }

    private val atEnd: Boolean get() = i == tokens.size

    private fun word(expected: String): Boolean {
        val token = tokens.getOrNull(i) ?: return false
        if (token.kind != MysqlTokenKind.WORD || token.lower != expected) return false
        i++
        return true
    }

    private fun punct(expected: String): Boolean {
        val token = tokens.getOrNull(i) ?: return false
        if (!isPunct(token, expected)) return false
        i++
        return true
    }

    private fun optionalEquals() {
        punct("=")
    }

    private fun name(): String? {
        val token = tokens.getOrNull(i) ?: return null
        if (!isName(token)) return null
        i++
        return token.text
    }

    private fun nameOrString(): String? {
        val token = tokens.getOrNull(i) ?: return null
        if (!isName(token) && token.kind != MysqlTokenKind.STRING) return null
        i++
        // A string keeps its quotes in the token text; a name in a string is the text between them.
        return if (token.kind == MysqlTokenKind.STRING) token.text.trim('\'', '"') else token.text
    }

    private fun integer(): Boolean {
        val token = tokens.getOrNull(i) ?: return false
        if (token.kind != MysqlTokenKind.NUMBER || token.text.isEmpty() || !token.text.all { it in '0'..'9' }) return false
        i++
        return true
    }

    /** `(name, name, ...)`. */
    private fun nameList(): List<String>? {
        if (!punct("(")) return null
        val names = ArrayList<String>()
        do {
            names.add(name() ?: return null)
        } while (punct(","))
        return if (punct(")")) names else null
    }

    /** A parenthesised group, nested groups included. */
    private fun balanced(): Boolean {
        if (!punct("(")) return false
        var depth = 1
        while (depth > 0) {
            val token = tokens.getOrNull(i++) ?: return false
            if (token.kind == MysqlTokenKind.PUNCT) {
                if (token.text == "(") depth++ else if (token.text == ")") depth--
            }
        }
        return true
    }

    internal companion object {
        /** The five lines that open a dump and the two that close it, without their `;`. */
        val OPENING_SETS = listOf(
            "SET NAMES utf8mb4",
            "SET TIME_ZONE='+00:00'",
            "SET SQL_MODE='NO_AUTO_VALUE_ON_ZERO'",
            "SET FOREIGN_KEY_CHECKS=0",
            "SET UNIQUE_CHECKS=0",
        )
        val CLOSING_SETS = listOf(
            "SET FOREIGN_KEY_CHECKS=1",
            "SET UNIQUE_CHECKS=1",
        )
        /** A view body longer than this, or nested deeper, is refused as too large: the check is one pass over the tokens. */
        private const val MAX_VIEW_TOKENS = 100_000
        private const val MAX_VIEW_NESTING = 256

        /** The view body check looks at the cancel token once per this many tokens. */
        private const val CANCEL_CHECK_TOKENS = 10_000
        private val ENGINES = setOf("innodb", "myisam", "memory")
        private val SET_TEXTS =(OPENING_SETS + CLOSING_SETS).toSet()

        /** Table options that the server lists in `CREATE_OPTIONS`, with a word, a number or a string as value. */
        private val GENERIC_OPTIONS = setOf(
            "row_format", "stats_persistent", "stats_auto_recalc", "stats_sample_pages", "checksum", "delay_key_write",
            "key_block_size", "max_rows", "min_rows", "avg_row_length", "pack_keys", "compression", "encryption",
        )
    }
}

/** Default collations of the character sets that a table or column may name without a `COLLATE`. */
internal object MysqlCollations {
    /**
     * The default collation of [charset] on every supported version, or null for a character set not listed. For
     * `utf8mb4` it is the pre-8.0 default, which every version has; a dump written by the Rowcrane writer always
     * names the collation itself.
     */
    fun defaultFor(charset: String): String? = when (charset.lowercase()) {
        "latin1" -> "latin1_swedish_ci"
        "ascii" -> "ascii_general_ci"
        "binary" -> "binary"
        "utf8" -> "utf8_general_ci"
        "utf8mb3" -> "utf8mb3_general_ci"
        "utf8mb4" -> "utf8mb4_general_ci"
        else -> null
    }
}

/**
 * Checks the rows of one `INSERT` token by token, so a statement of any size is checked without holding its tokens:
 * `(` value {`,` value} `)` {`,` row}, where a value is a number (with a leading `-`), a string, a hexadecimal
 * literal or `NULL`, and every row has as many values as the statement has columns.
 */
internal class MysqlRowValidator(private val columnCount: Int, private val lexer: MysqlSqlLexer) {
    private enum class State { ROW_OPEN, VALUE, NUMBER, AFTER_VALUE, AFTER_ROW }

    private var state = State.ROW_OPEN
    private var values = 0

    /** The number of complete rows so far. */
    var rows = 0
        private set

    /** Feeds one token; false when it is not what the shape allows next. */
    fun accept(token: MysqlToken): Boolean {
        when (state) {
            State.ROW_OPEN -> {
                if (!punct(token, '(')) return false
                values = 0
                state = State.VALUE
            }
            State.VALUE -> when (token.kind) {
                MysqlTokenKind.NUMBER, MysqlTokenKind.STRING, MysqlTokenKind.HEX -> {
                    values++
                    state = State.AFTER_VALUE
                }
                MysqlTokenKind.WORD -> {
                    if (!lexer.text(token).equals("null", ignoreCase = true)) return false
                    values++
                    state = State.AFTER_VALUE
                }
                MysqlTokenKind.PUNCT -> {
                    if (!punct(token, '-')) return false
                    state = State.NUMBER
                }
                else -> return false
            }
            State.NUMBER -> {
                if (token.kind != MysqlTokenKind.NUMBER) return false
                values++
                state = State.AFTER_VALUE
            }
            State.AFTER_VALUE -> when {
                punct(token, ',') -> state = State.VALUE
                punct(token, ')') -> {
                    if (values != columnCount) return false
                    rows++
                    state = State.AFTER_ROW
                }
                else -> return false
            }
            State.AFTER_ROW -> {
                if (!punct(token, ',')) return false
                state = State.ROW_OPEN
            }
        }
        return true
    }

    /** True when the statement ended right after a complete row. */
    fun complete(): Boolean = state == State.AFTER_ROW && rows > 0

    private fun punct(token: MysqlToken, expected: Char): Boolean =
        token.kind == MysqlTokenKind.PUNCT && lexer.charAt(token.start) == expected
}
