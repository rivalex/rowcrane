package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.ExtensionDef
import dev.rowcrane.engine.core.model.Identity
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.SequenceDef
import dev.rowcrane.engine.core.model.SequenceOptions
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.model.ViewDef

/**
 * Renders the PostgreSQL structure model as DDL.
 *
 * [DdlStyle.CLEAN] quotes identifiers only where required and omits only what is identical by definition: the default
 * collation, `NO ACTION` referential actions, `NOT DEFERRABLE`, and sequence options equal to the defaults of the
 * sequence type. [DdlStyle.FULL] quotes every identifier and writes all of them. In both styles every object is
 * schema-qualified. Object renderers end with a newline; owners are rendered only by [schema], in a final section.
 *
 * Whether a column type is collatable is not part of the model: in [DdlStyle.FULL] the default collation is written
 * for the built-in character types only.
 */
public object PostgresDdlRenderer {

    /**
     * Renders [t] as `CREATE TABLE`, its foreign keys, its indexes and its comments. A leading `-- not rendered:`
     * line is written for each label in [TableDef.unsupported].
     */
    public fun table(t: TableDef, style: DdlStyle): String =
        lines(
            listOf(createTable(t, style)) + foreignKeys(t, style) + indexes(t, style) + tableComments(t, style),
        )

    /** Renders [v] as `CREATE VIEW` followed by its comment. */
    public fun view(v: ViewDef, style: DdlStyle): String =
        lines(listOf(createView(v, style)) + viewComments(v, style))

    /**
     * Renders [t] with the sequences its columns own, in an order that runs on an empty schema: each
     * `CREATE SEQUENCE` before the table (a column default may call `nextval` on it), then the table, then each
     * `OWNED BY` clause (it needs the table) and each sequence comment. With no owned sequence, same as [table].
     */
    public fun tableWithOwnedSequences(t: TableDef, owned: List<SequenceDef>, style: DdlStyle): String {
        if (owned.isEmpty()) return table(t, style)
        return lines(owned.map { createSequence(it, style) }) + "\n" + table(t, style) +
            lines(owned.flatMap { ownedBy(it, style) + sequenceComments(it, style) })
    }

    /** Renders [s] as `CREATE SEQUENCE`, its `OWNED BY` clause and its comment. */
    public fun sequence(s: SequenceDef, style: DdlStyle): String =
        lines(listOf(createSequence(s, style)) + ownedBy(s, style) + sequenceComments(s, style))

    /**
     * Renders the whole [model] as one script, in this order: schemas, sequences, tables, `OWNED BY`, foreign keys,
     * indexes, views, comments, owners. The `public` schema is not created.
     */
    public fun schema(model: SchemaModel, style: DdlStyle): String {
        val schemas = model.schemas
        val tables = schemas.flatMap { it.tables }
        val sequences = schemas.flatMap { it.sequences }
        val views = schemas.flatMap { it.views }
        val sections = listOf(
            schemas.filter { it.name != "public" }.map { "CREATE SCHEMA ${id(it.name, style)};" },
            sequences.map { createSequence(it, style) },
            tables.map { createTable(it, style) }.separated(),
            sequences.flatMap { ownedBy(it, style) },
            tables.flatMap { foreignKeys(it, style) },
            tables.flatMap { indexes(it, style) },
            views.map { createView(it, style) }.separated(),
            schemas.flatMap { s -> s.comment?.let { listOf("COMMENT ON SCHEMA ${id(s.name, style)} IS ${literal(it)};") }.orEmpty() } +
                tables.flatMap { tableComments(it, style) } +
                sequences.flatMap { sequenceComments(it, style) } +
                views.flatMap { viewComments(it, style) },
            schemas.flatMap { s -> s.owner?.let { listOf("ALTER SCHEMA ${id(s.name, style)} OWNER TO ${id(it, style)};") }.orEmpty() } +
                tables.flatMap { t -> t.owner?.let { listOf("ALTER TABLE ${qualified(t.schema, t.name, style)} OWNER TO ${id(it, style)};") }.orEmpty() } +
                sequences.flatMap { s -> s.owner?.let { listOf("ALTER SEQUENCE ${qualified(s.schema, s.name, style)} OWNER TO ${id(it, style)};") }.orEmpty() } +
                views.flatMap { v -> v.owner?.let { listOf("ALTER VIEW ${qualified(v.schema, v.name, style)} OWNER TO ${id(it, style)};") }.orEmpty() },
        )
        return sections.filter { it.isNotEmpty() }.joinToString("\n") { it.joinToString("\n") + "\n" }
    }

    /**
     * Renders the whole [model] as the two sections of a dump, without owners.
     *
     * The pre-data section holds what the data needs to load into: schemas (not `public`), [extensions],
     * sequences, tables and `OWNED BY`. The post-data section holds what is cheaper or only possible after the data:
     * indexes, foreign keys, views and comments. Run pre-data, load the rows, then run post-data.
     *
     * Views are written in the order of [viewOrder] (see `ViewOrder`); a view not listed there follows the listed
     * ones in model order. With an empty [viewOrder] they stay in model order.
     */
    public fun dumpSections(
        model: SchemaModel,
        extensions: List<ExtensionDef>,
        style: DdlStyle,
        viewOrder: List<TableRef>,
    ): DumpSections {
        val schemas = model.schemas
        val tables = schemas.flatMap { it.tables }
        val sequences = schemas.flatMap { it.sequences }
        val rank = viewOrder.withIndex().associate { it.value to it.index }
        val views = schemas.flatMap { it.views }.sortedBy { rank[TableRef(it.schema, it.name)] ?: Int.MAX_VALUE }
        val pre = listOf(
            schemas.filter { it.name != "public" }.map { "CREATE SCHEMA ${id(it.name, style)};" },
            extensions.map { "CREATE EXTENSION IF NOT EXISTS ${id(it.name, style)} WITH SCHEMA ${id(it.schema, style)};" },
            sequences.map { createSequence(it, style) },
            tables.map { createTable(it, style) }.separated(),
            sequences.flatMap { ownedBy(it, style) },
        )
        val post = listOf(
            tables.flatMap { indexes(it, style) },
            tables.flatMap { foreignKeys(it, style) },
            views.map { createView(it, style) }.separated(),
            schemas.flatMap { s -> s.comment?.let { listOf("COMMENT ON SCHEMA ${id(s.name, style)} IS ${literal(it)};") }.orEmpty() } +
                tables.flatMap { tableComments(it, style) } +
                sequences.flatMap { sequenceComments(it, style) } +
                views.flatMap { viewComments(it, style) },
        )
        return DumpSections(join(pre), join(post))
    }

    private fun join(sections: List<List<String>>): String =
        sections.filter { it.isNotEmpty() }.joinToString("\n") { it.joinToString("\n") + "\n" }

    private fun lines(statements: List<String>): String = statements.joinToString("\n") + "\n"

    /** Joins multi-line statements with a blank line between them. */
    private fun List<String>.separated(): List<String> =
        if (isEmpty()) this else listOf(joinToString("\n\n"))

    private fun id(name: String, style: DdlStyle): String =
        if (style == DdlStyle.CLEAN) PostgresIdentifiers.quoteIfNeeded(name) else PostgresIdentifiers.quote(name)

    private fun qualified(schema: String, name: String, style: DdlStyle): String =
        id(schema, style) + "." + id(name, style)

    private fun literal(value: String): String = PostgresLiterals.quote(value)

    private fun idList(names: List<String>, style: DdlStyle): String = names.joinToString(", ") { id(it, style) }

    private fun createTable(t: TableDef, style: DdlStyle): String {
        val header = t.unsupported.joinToString("") { "-- not rendered: $it\n" } +
            "CREATE ${if (t.unlogged) "UNLOGGED " else ""}TABLE ${qualified(t.schema, t.name, style)}"
        val items = t.columns.map { column(it, style) } +
            listOfNotNull(t.primaryKey?.let { key("PRIMARY KEY", it, style) }) +
            t.uniques.map { key("UNIQUE", it, style) } +
            t.checks.map { "CONSTRAINT ${id(it.name, style)} CHECK (${it.expression})" }
        if (items.isEmpty()) return "$header ();"
        return header + " (\n" + items.joinToString(",\n") { "    $it" } + "\n);"
    }

    private fun column(c: ColumnDef, style: DdlStyle): String {
        val parts = arrayListOf(id(c.name, style), c.type)
        if (c.collation != null) {
            parts.add("COLLATE ${id(c.collation!!, style)}")
        } else if (style == DdlStyle.FULL && COLLATABLE.matches(c.type)) {
            parts.add("COLLATE ${PostgresIdentifiers.quote("pg_catalog")}.${PostgresIdentifiers.quote("default")}")
        }
        c.generated?.let { parts.add("GENERATED ALWAYS AS ${wrapped(it.expression)} ${if (it.stored) "STORED" else "VIRTUAL"}") }
        c.identity?.let { parts.add(identity(it, style)) }
        c.default?.let { parts.add("DEFAULT $it") }
        if (c.notNull && !(style == DdlStyle.CLEAN && c.identity != null)) parts.add("NOT NULL")
        return parts.joinToString(" ")
    }

    private fun identity(identity: Identity, style: DdlStyle): String {
        val clauses = sequenceClauses(identity.sequence, style, includeType = false)
        val kind = if (identity.always) "ALWAYS" else "BY DEFAULT"
        return "GENERATED $kind AS IDENTITY" + if (clauses.isEmpty()) "" else " (${clauses.joinToString(" ")})"
    }

    /** Wraps [expression] in parentheses unless one pair already encloses all of it. */
    private fun wrapped(expression: String): String {
        if (!expression.startsWith("(") || !expression.endsWith(")")) return "($expression)"
        var depth = 0
        var inString = false
        var inIdent = false
        for ((index, ch) in expression.withIndex()) {
            when {
                ch == '\'' && !inIdent -> inString = !inString
                ch == '"' && !inString -> inIdent = !inIdent
                inString || inIdent -> Unit
                ch == '(' -> depth++
                ch == ')' -> {
                    depth--
                    if (depth == 0 && index < expression.length - 1) return "($expression)"
                }
            }
        }
        return expression
    }

    private fun key(kind: String, k: KeyConstraint, style: DdlStyle): String =
        "CONSTRAINT ${id(k.name, style)} $kind (${idList(k.columns, style)})" +
            deferral(k.deferrable, k.initiallyDeferred, style)

    private fun deferral(deferrable: Boolean, initiallyDeferred: Boolean, style: DdlStyle): String = when {
        !deferrable -> if (style == DdlStyle.FULL) " NOT DEFERRABLE" else ""
        initiallyDeferred -> " DEFERRABLE INITIALLY DEFERRED"
        style == DdlStyle.FULL -> " DEFERRABLE INITIALLY IMMEDIATE"
        else -> " DEFERRABLE"
    }

    private fun foreignKeys(t: TableDef, style: DdlStyle): List<String> = t.foreignKeys.map { fk ->
        "ALTER TABLE ${qualified(t.schema, t.name, style)}\n" +
            "    ADD CONSTRAINT ${id(fk.name, style)} FOREIGN KEY (${idList(fk.columns, style)}) " +
            "REFERENCES ${qualified(fk.refSchema, fk.refTable, style)} (${idList(fk.refColumns, style)})" +
            action("UPDATE", fk.onUpdate, style) + action("DELETE", fk.onDelete, style) +
            deferral(fk.deferrable, fk.initiallyDeferred, style) + ";"
    }

    private fun action(event: String, action: String, style: DdlStyle): String =
        if (style == DdlStyle.CLEAN && action == "NO ACTION") "" else " ON $event $action"

    /** Index definitions come from the server; the clean style drops `USING btree`, the default access method. */
    private fun indexes(t: TableDef, style: DdlStyle): List<String> = t.indexes.map {
        val definition = it.definition.trimEnd().removeSuffix(";")
        (if (style == DdlStyle.CLEAN) withoutDefaultMethod(definition, t, it.name) else definition) + ";"
    }

    /**
     * Removes `USING btree ` from [definition] only at its place, right after the table name in
     * `CREATE [UNIQUE ]INDEX <name> ON [ONLY ]<schema>.<table> USING btree (`. The three names are written as the
     * server writes them (`quote_ident`), and the head matches when `PostgresIdentifiers.quoteIfNeeded` writes them
     * the same way. With `quote_all_identifiers = on`, or a keyword the bundled list does not have, the head does not
     * match and `USING btree` stays (valid DDL). Any other shape, including an index name that contains the words,
     * is returned as it is.
     */
    private fun withoutDefaultMethod(definition: String, t: TableDef, indexName: String): String {
        val target = PostgresIdentifiers.quoteIfNeeded(t.schema) + "." + PostgresIdentifiers.quoteIfNeeded(t.name)
        val name = PostgresIdentifiers.quoteIfNeeded(indexName)
        val method = "USING btree "
        for (create in listOf("CREATE INDEX", "CREATE UNIQUE INDEX")) {
            for (only in listOf("", "ONLY ")) {
                val head = "$create $name ON $only$target "
                if (definition.startsWith("$head$method(")) return head + definition.substring(head.length + method.length)
            }
        }
        return definition
    }

    private fun createView(v: ViewDef, style: DdlStyle): String =
        "CREATE VIEW ${qualified(v.schema, v.name, style)} AS\n" + v.query.trim().removeSuffix(";").trimEnd() + ";"

    private fun createSequence(s: SequenceDef, style: DdlStyle): String {
        val clauses = sequenceClauses(s.options, style, includeType = true)
        return "CREATE SEQUENCE ${qualified(s.schema, s.name, style)}" +
            clauses.joinToString("") { "\n    $it" } + ";"
    }

    private fun ownedBy(s: SequenceDef, style: DdlStyle): List<String> = listOfNotNull(
        s.ownedBy?.let {
            "ALTER SEQUENCE ${qualified(s.schema, s.name, style)} OWNED BY " +
                "${qualified(it.schema, it.table, style)}.${id(it.column, style)};"
        },
    )

    /** The type is written for sequences only; an identity sequence takes the type of its column. */
    private fun sequenceClauses(o: SequenceOptions, style: DdlStyle, includeType: Boolean): List<String> {
        val full = style == DdlStyle.FULL
        val d = defaults(o.type, o.increment)
        val clauses = ArrayList<String>()
        if (includeType && (full || o.type != "bigint")) clauses.add("AS ${o.type}")
        if (full || o.increment != 1L) clauses.add("INCREMENT BY ${o.increment}")
        if (full || o.min != d.min) clauses.add("MINVALUE ${o.min}")
        if (full || o.max != d.max) clauses.add("MAXVALUE ${o.max}")
        if (full || o.start != d.start) clauses.add("START WITH ${o.start}")
        if (full || o.cache != 1L) clauses.add("CACHE ${o.cache}")
        if (o.cycle) clauses.add("CYCLE") else if (full) clauses.add("NO CYCLE")
        return clauses
    }

    private class Defaults(val start: Long, val min: Long, val max: Long)

    /** PostgreSQL's defaults for a sequence of [type] with the given [increment]. */
    private fun defaults(type: String, increment: Long): Defaults {
        val typeMax = when (type) {
            "smallint" -> Short.MAX_VALUE.toLong()
            "integer" -> Int.MAX_VALUE.toLong()
            else -> Long.MAX_VALUE
        }
        val typeMin = when (type) {
            "smallint" -> Short.MIN_VALUE.toLong()
            "integer" -> Int.MIN_VALUE.toLong()
            else -> Long.MIN_VALUE
        }
        return if (increment > 0) Defaults(start = 1, min = 1, max = typeMax) else Defaults(start = -1, min = typeMin, max = -1)
    }

    private fun tableComments(t: TableDef, style: DdlStyle): List<String> {
        val name = qualified(t.schema, t.name, style)
        return listOfNotNull(t.comment?.let { "COMMENT ON TABLE $name IS ${literal(it)};" }) +
            t.columns.mapNotNull { c ->
                c.comment?.let { "COMMENT ON COLUMN $name.${id(c.name, style)} IS ${literal(it)};" }
            }
    }

    private fun sequenceComments(s: SequenceDef, style: DdlStyle): List<String> = listOfNotNull(
        s.comment?.let { "COMMENT ON SEQUENCE ${qualified(s.schema, s.name, style)} IS ${literal(it)};" },
    )

    private fun viewComments(v: ViewDef, style: DdlStyle): List<String> = listOfNotNull(
        v.comment?.let { "COMMENT ON VIEW ${qualified(v.schema, v.name, style)} IS ${literal(it)};" },
    )

    private val COLLATABLE = Regex("(text|character varying|character|varchar|char|bpchar)(\\(\\d+\\))?(\\[])*")
}

/**
 * The two sections of a dump script (see [PostgresDdlRenderer.dumpSections]). Each is empty or ends with a newline.
 *
 * @property preData what must exist before the rows load.
 * @property postData what is created after the rows are loaded.
 */
public data class DumpSections(
    public val preData: String,
    public val postData: String,
)
