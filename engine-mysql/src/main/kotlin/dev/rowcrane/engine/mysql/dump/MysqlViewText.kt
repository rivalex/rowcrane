package dev.rowcrane.engine.mysql.dump

/**
 * The text of a view with the source database removed.
 *
 * @property text the view text without the qualifier of the dumped database.
 * @property foreign the names of other databases (as spelled in the set given to the stripper) the text refers to.
 */
public data class ViewTextResult(val text: String, val foreign: Set<String>)

/**
 * Rules for the text of a view (`information_schema.VIEWS.VIEW_DEFINITION`), which qualifies every table as
 * `` `database`.`table` ``. Strings and comments are never changed.
 */
public object MysqlViewText {

    private enum class Kind { IDENTIFIER, OTHER }

    private class Token(val kind: Kind, val start: Int, val end: Int, val name: String = "")

    /**
     * Removes every backticked identifier equal to [database] that is directly followed by `.`, with the dot, and
     * reports in [ViewTextResult.foreign] every such identifier equal to a name of [otherDatabases]. Names are
     * compared without case when [ignoreCase].
     */
    public fun stripDatabase(
        text: String,
        database: String,
        otherDatabases: Set<String>,
        ignoreCase: Boolean,
    ): ViewTextResult {
        val out = StringBuilder(text.length)
        val foreign = linkedSetOf<String>()
        var copiedTo = 0
        for (token in tokenize(text)) {
            if (token.kind != Kind.IDENTIFIER || token.end >= text.length || text[token.end] != '.') continue
            if (token.name.equals(database, ignoreCase)) {
                out.append(text, copiedTo, token.start)
                copiedTo = token.end + 1
            } else {
                otherDatabases.firstOrNull { it.equals(token.name, ignoreCase) }?.let { foreign += it }
            }
        }
        out.append(text, copiedTo, text.length)
        return ViewTextResult(out.toString(), foreign)
    }

    /** The members of [names] that appear in [text] as a backticked identifier. */
    public fun references(text: String, names: Set<String>, ignoreCase: Boolean): Set<String> {
        val found = linkedSetOf<String>()
        for (token in tokenize(text)) {
            if (token.kind != Kind.IDENTIFIER) continue
            names.firstOrNull { it.equals(token.name, ignoreCase) }?.let { found += it }
        }
        return found
    }

    private fun tokenize(text: String): List<Token> {
        val tokens = ArrayList<Token>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '`' -> {
                    val name = StringBuilder()
                    var j = i + 1
                    while (j < text.length) {
                        if (text[j] == '`') {
                            if (j + 1 < text.length && text[j + 1] == '`') {
                                name.append('`')
                                j += 2
                                continue
                            }
                            break
                        }
                        name.append(text[j])
                        j++
                    }
                    val end = minOf(j + 1, text.length)
                    tokens += Token(Kind.IDENTIFIER, i, end, name.toString())
                    i = end
                }
                c == '\'' || c == '"' -> {
                    var j = i + 1
                    while (j < text.length) {
                        if (text[j] == '\\') {
                            j += 2
                            continue
                        }
                        if (text[j] == c) {
                            if (j + 1 < text.length && text[j + 1] == c) {
                                j += 2
                                continue
                            }
                            break
                        }
                        j++
                    }
                    val end = minOf(j + 1, text.length)
                    tokens += Token(Kind.OTHER, i, end)
                    i = end
                }
                c == '#' || (c == '-' && text.startsWith("--", i) && (i + 2 >= text.length || text[i + 2].isWhitespace())) -> {
                    val newline = text.indexOf('\n', i)
                    val end = if (newline < 0) text.length else newline
                    tokens += Token(Kind.OTHER, i, end)
                    i = end
                }
                c == '/' && text.startsWith("/*", i) -> {
                    val close = text.indexOf("*/", i + 2)
                    val end = if (close < 0) text.length else close + 2
                    tokens += Token(Kind.OTHER, i, end)
                    i = end
                }
                else -> i++
            }
        }
        return tokens
    }
}
