package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.TableRef

/**
 * Quoting of PostgreSQL identifiers for generated SQL.
 */
public object PostgresIdentifiers {

    /**
     * Wraps [identifier] in double quotes, doubling any embedded double quote. Case is preserved.
     *
     * @throws IllegalArgumentException when the identifier contains a NUL character.
     */
    public fun quote(identifier: String): String {
        require('\u0000' !in identifier) { "Identifier must not contain a NUL character" }
        return "\"" + identifier.replace("\"", "\"\"") + "\""
    }

    /**
     * Returns [identifier] unquoted when it is made of lower-case letters, digits and underscores, does not start
     * with a digit and is not a keyword that PostgreSQL restricts; otherwise returns [quote].
     */
    public fun quoteIfNeeded(identifier: String): String =
        if (PLAIN.matches(identifier) && identifier !in RESTRICTED_KEYWORDS) identifier else quote(identifier)

    /**
     * Renders [table] as `"schema"."name"`, or `"name"` when it has no schema.
     */
    public fun qualified(table: TableRef): String {
        val schema = table.schema ?: return quote(table.name)
        return quote(schema) + "." + quote(table.name)
    }

    private val PLAIN = Regex("[a-z_][a-z0-9_]*")

    /**
     * Keywords that PostgreSQL does not accept as plain identifiers, in lower case. Source: the output of
     * `SELECT word FROM pg_get_keywords() WHERE catcode IN ('R','T','C') ORDER BY word` on PostgreSQL 18.6, where
     * R is reserved, T is reserved but can be a function or type name, and C is unreserved but cannot be a
     * function or type name.
     */
    internal val RESTRICTED_KEYWORDS: Set<String> = setOf(
        "all", "analyse", "analyze", "and", "any", "array", "as", "asc",
        "asymmetric", "authorization", "between", "bigint", "binary", "bit", "boolean", "both",
        "case", "cast", "char", "character", "check", "coalesce", "collate", "collation",
        "column", "concurrently", "constraint", "create", "cross", "current_catalog", "current_date", "current_role",
        "current_schema", "current_time", "current_timestamp", "current_user", "dec", "decimal", "default", "deferrable",
        "desc", "distinct", "do", "else", "end", "except", "exists", "extract",
        "false", "fetch", "float", "for", "foreign", "freeze", "from", "full",
        "grant", "greatest", "group", "grouping", "having", "ilike", "in", "initially",
        "inner", "inout", "int", "integer", "intersect", "interval", "into", "is",
        "isnull", "join", "json", "json_array", "json_arrayagg", "json_exists", "json_object", "json_objectagg",
        "json_query", "json_scalar", "json_serialize", "json_table", "json_value", "lateral", "leading", "least",
        "left", "like", "limit", "localtime", "localtimestamp", "merge_action", "national", "natural",
        "nchar", "none", "normalize", "not", "notnull", "null", "nullif", "numeric",
        "offset", "on", "only", "or", "order", "out", "outer", "overlaps",
        "overlay", "placing", "position", "precision", "primary", "real", "references", "returning",
        "right", "row", "select", "session_user", "setof", "similar", "smallint", "some",
        "substring", "symmetric", "system_user", "table", "tablesample", "then", "time", "timestamp",
        "to", "trailing", "treat", "trim", "true", "union", "unique", "user",
        "using", "values", "varchar", "variadic", "verbose", "when", "where", "window",
        "with", "xmlattributes", "xmlconcat", "xmlelement", "xmlexists", "xmlforest", "xmlnamespaces", "xmlparse",
        "xmlpi", "xmlroot", "xmlserialize", "xmltable",
    )
}
