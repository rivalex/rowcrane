package dev.rowcrane.engine.mysql

/**
 * Quoting of MySQL identifiers for generated SQL.
 */
public object MysqlIdentifiers {

    /**
     * Wraps [identifier] in backticks, doubling any embedded backtick.
     *
     * @throws IllegalArgumentException when the identifier contains a NUL character.
     */
    public fun quote(identifier: String): String {
        require('\u0000' !in identifier) { "Identifier must not contain a NUL character" }
        return "`" + identifier.replace("`", "``") + "`"
    }

    /**
     * Returns [identifier] unquoted when it is made only of `A-Z a-z 0-9 _ $`, does not start with a digit and is
     * not a reserved word (case insensitive); otherwise returns [quote]. A name that starts with a digit is always
     * quoted: `1e5`, `0x1F` and `0b1` read as literals otherwise.
     */
    public fun quoteIfNeeded(identifier: String): String =
        if (PLAIN.matches(identifier) && !identifier[0].isDigit() && identifier.lowercase() !in RESERVED_WORDS) {
            identifier
        } else {
            quote(identifier)
        }

    /**
     * Renders `schema.name`, or `name` when [schema] is null. Each part is quoted with [quote] when [quoteAlways] is
     * true and with [quoteIfNeeded] otherwise.
     */
    public fun qualified(schema: String?, name: String, quoteAlways: Boolean): String {
        val render: (String) -> String = if (quoteAlways) ::quote else ::quoteIfNeeded
        return if (schema == null) render(name) else render(schema) + "." + render(name)
    }

    private val PLAIN = Regex("[A-Za-z0-9_$]+")

    /**
     * Reserved words of MySQL 8.4, in lower case. Source: the output of
     * `SELECT word FROM information_schema.KEYWORDS WHERE reserved = 1 ORDER BY word` on MySQL 8.4.13 (262 words).
     */
    internal val RESERVED_WORDS: Set<String> = setOf(
        "accessible", "add", "all", "alter", "analyze", "and",
        "as", "asc", "asensitive", "before", "between", "bigint",
        "binary", "blob", "both", "by", "call", "cascade",
        "case", "change", "char", "character", "check", "collate",
        "column", "condition", "constraint", "continue", "convert", "create",
        "cross", "cube", "cume_dist", "current_date", "current_time", "current_timestamp",
        "current_user", "cursor", "database", "databases", "day_hour", "day_microsecond",
        "day_minute", "day_second", "dec", "decimal", "declare", "default",
        "delayed", "delete", "dense_rank", "desc", "describe", "deterministic",
        "distinct", "distinctrow", "div", "double", "drop", "dual",
        "each", "else", "elseif", "empty", "enclosed", "escaped",
        "except", "exists", "exit", "explain", "false", "fetch",
        "first_value", "float", "float4", "float8", "for", "force",
        "foreign", "from", "fulltext", "function", "generated", "get",
        "grant", "group", "grouping", "groups", "having", "high_priority",
        "hour_microsecond", "hour_minute", "hour_second", "if", "ignore", "in",
        "index", "infile", "inner", "inout", "insensitive", "insert",
        "int", "int1", "int2", "int3", "int4", "int8",
        "integer", "intersect", "interval", "into", "io_after_gtids", "io_before_gtids",
        "is", "iterate", "join", "json_table", "key", "keys",
        "kill", "lag", "last_value", "lateral", "lead", "leading",
        "leave", "left", "like", "limit", "linear", "lines",
        "load", "localtime", "localtimestamp", "lock", "long", "longblob",
        "longtext", "loop", "low_priority", "match", "maxvalue", "mediumblob",
        "mediumint", "mediumtext", "middleint", "minute_microsecond", "minute_second", "mod",
        "modifies", "natural", "no_write_to_binlog", "not", "nth_value", "ntile",
        "null", "numeric", "of", "on", "optimize", "optimizer_costs",
        "option", "optionally", "or", "order", "out", "outer",
        "outfile", "over", "partition", "percent_rank", "precision", "primary",
        "procedure", "purge", "qualify", "range", "rank", "read",
        "read_write", "reads", "real", "recursive", "references", "regexp",
        "release", "rename", "repeat", "replace", "require", "resignal",
        "restrict", "return", "revoke", "right", "rlike", "row",
        "row_number", "rows", "schema", "schemas", "second_microsecond", "select",
        "sensitive", "separator", "set", "show", "signal", "smallint",
        "spatial", "specific", "sql", "sql_big_result", "sql_calc_found_rows", "sql_small_result",
        "sqlexception", "sqlstate", "sqlwarning", "ssl", "starting", "stored",
        "straight_join", "system", "table", "tablesample", "terminated", "then",
        "tinyblob", "tinyint", "tinytext", "to", "trailing", "trigger",
        "true", "undo", "union", "unique", "unlock", "unsigned",
        "update", "usage", "use", "using", "utc_date", "utc_time",
        "utc_timestamp", "values", "varbinary", "varchar", "varcharacter", "varying",
        "virtual", "when", "where", "while", "window", "with",
        "write", "xor", "year_month", "zerofill",
    )
}
