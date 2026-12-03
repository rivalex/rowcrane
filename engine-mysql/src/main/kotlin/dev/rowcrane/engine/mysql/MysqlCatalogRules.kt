package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.Version
import dev.rowcrane.engine.core.model.Generated
import dev.rowcrane.engine.core.model.IndexDef
import dev.rowcrane.engine.core.model.IndexPart
import dev.rowcrane.engine.core.model.KeyConstraint

/**
 * One MySQL index as read from `information_schema.STATISTICS`, before it is classified.
 */
internal class RawIndex(
    val schema: String,
    val table: String,
    val name: String,
    val unique: Boolean,
    val type: String,
    val visible: Boolean,
    val comment: String?,
    val parts: MutableList<IndexPart> = ArrayList(),
)

/**
 * The rules that map catalog values to the model, as pure functions so they are tested without a server.
 */
internal object MysqlCatalogRules {

    private val CURRENT_TIMESTAMP = Regex("CURRENT_TIMESTAMP(\\(\\d*\\))?", RegexOption.IGNORE_CASE)
    private val ON_UPDATE = Regex("on update (CURRENT_TIMESTAMP(?:\\(\\d*\\))?)", RegexOption.IGNORE_CASE)
    private val TIMESTAMP_TYPES = setOf("timestamp", "datetime")

    /**
     * Whether the server records explicit default expressions such as `DEFAULT (uuid())` with `DEFAULT_GENERATED`:
     * they exist from 8.0.13, so earlier 8.0 releases follow the 5.7 rule.
     */
    fun expressionDefaults(version: Version): Boolean = version >= Version(8, 0, 13)

    /**
     * Removes one level of backslash escaping: every `\x` becomes `x`, for any character `x`; a lone trailing
     * backslash stays. From 8.0 the catalog holds generation expressions, expression defaults and check clauses
     * escaped one more level than `SHOW CREATE TABLE` writes them.
     */
    fun unescapeCatalogExpression(text: String): String {
        if ('\\' !in text) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                out.append(text[i + 1])
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    fun nullIfEmpty(value: String?): String? = value?.ifEmpty { null }

    fun notNull(isNullable: String): Boolean = isNullable == "NO"

    /**
     * The default as SQL text ready to render. [expressionDefaults] is true on 8.0 and later, where `EXTRA` carries
     * `DEFAULT_GENERATED` for an expression; on 5.7 the catalog shows `CURRENT_TIMESTAMP` the same way for the
     * function and for the string literal, so it is a function only for a `timestamp` or `datetime` column.
     */
    fun columnDefault(raw: String?, extra: String, dataType: String, expressionDefaults: Boolean): String? {
        if (raw == null) return null
        if (expressionDefaults && "DEFAULT_GENERATED" in extra) {
            return if (CURRENT_TIMESTAMP.matches(raw)) raw else "($raw)"
        }
        if (!expressionDefaults && dataType.lowercase() in TIMESTAMP_TYPES && CURRENT_TIMESTAMP.matches(raw)) return raw
        return MysqlLiterals.quote(raw)
    }

    fun onUpdate(extra: String): String? = ON_UPDATE.find(extra)?.groupValues?.get(1)

    fun autoIncrement(extra: String): Boolean = "auto_increment" in extra

    fun invisible(extra: String): Boolean = "INVISIBLE" in extra

    fun generated(extra: String, expression: String?): Generated? = when {
        "STORED GENERATED" in extra -> Generated(checkNotNull(expression), stored = true)
        "VIRTUAL GENERATED" in extra -> Generated(checkNotNull(expression), stored = false)
        else -> null
    }

    /** `FULLTEXT` or `SPATIAL` for those index types; null for a plain index. */
    fun indexKind(indexType: String): String? = indexType.uppercase().takeIf { it == "FULLTEXT" || it == "SPATIAL" }

    /** `BTREE` or `HASH`; null for a `FULLTEXT` or `SPATIAL` index, where the kind says it all. */
    fun indexMethod(indexType: String): String? = indexType.uppercase().takeIf { it == "BTREE" || it == "HASH" }

    /**
     * The primary key from the `PRIMARY` index, with the column names in catalog order. The full index is kept in
     * [KeyConstraint.index] when the columns cannot describe it (prefix length, `DESC`, comment, `HASH`). A primary
     * key never has an expression part.
     */
    fun primaryKey(raw: RawIndex): KeyConstraint {
        val index = indexDef(raw)
        return KeyConstraint(
            raw.name, raw.parts.map { checkNotNull(it.column) }, false, false,
            index = index.takeUnless { plain(it) },
        )
    }

    /**
     * One index part. The expression counts only when [column] is null (a functional part). [collation] is `D` for
     * descending; `A` or null (5.7) is ascending. [subPart] is the prefix length.
     */
    fun indexPart(column: String?, collation: String?, subPart: Int?, expression: String?): IndexPart = IndexPart(
        column = column,
        expression = if (column == null) expression else null,
        length = subPart,
        descending = collation == "D",
    )

    fun visible(isVisible: String?): Boolean = isVisible == "YES"

    fun indexDef(raw: RawIndex): IndexDef = IndexDef(
        name = raw.name,
        definition = "",
        unique = raw.unique,
        kind = indexKind(raw.type),
        method = indexMethod(raw.type),
        parts = raw.parts.toList(),
        visible = raw.visible,
        comment = nullIfEmpty(raw.comment),
    )

    /**
     * The index as a unique key when nothing but its columns and name needs to be kept: unique, every part a plain
     * ascending column without prefix length, visible, no comment, a `BTREE` index. Null otherwise.
     */
    fun uniqueKey(index: IndexDef): KeyConstraint? =
        if (plain(index)) KeyConstraint(index.name, index.parts.map { it.column!! }, false, false) else null

    private fun plain(index: IndexDef): Boolean = index.unique && index.kind == null && index.method == "BTREE" &&
        index.visible && index.comment == null &&
        index.parts.all { it.column != null && it.length == null && !it.descending }

    /** Strips one enclosing pair of parentheses, if one pair encloses all of [clause] (check and generated-column expressions). */
    fun checkExpression(clause: String): String {
        if (!clause.startsWith("(") || !clause.endsWith(")")) return clause
        var depth = 0
        var quote: Char? = null
        var i = 0
        while (i < clause.length) {
            val c = clause[i]
            when {
                quote != null -> when {
                    c == '\\' && quote != '`' -> i++
                    c == quote -> quote = null
                }
                c == '\'' || c == '"' || c == '`' -> quote = c
                c == '(' -> depth++
                c == ')' -> {
                    depth--
                    if (depth == 0 && i < clause.length - 1) return clause
                }
            }
            i++
        }
        return clause.substring(1, clause.length - 1)
    }

    fun checkOption(raw: String): String? = raw.takeIf { it != "NONE" }

    private fun optionWords(createOptions: String): List<String> = createOptions.split(' ').filter { it.isNotEmpty() }

    fun isPartitioned(createOptions: String): Boolean =
        optionWords(createOptions).any { it.equals("partitioned", ignoreCase = true) }

    /** `CREATE_OPTIONS` without `partitioned`; null when nothing is left. */
    fun tableOptions(createOptions: String): String? =
        optionWords(createOptions).filterNot { it.equals("partitioned", ignoreCase = true) }
            .joinToString(" ").ifEmpty { null }

    fun unsupported(createOptions: String, hasTriggers: Boolean): List<String> = buildList {
        if (isPartitioned(createOptions)) add("partitioned table")
        if (hasTriggers) add("triggers")
    }
}
