package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.model.CheckConstraint
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.ForeignKey
import dev.rowcrane.engine.core.model.IndexDef
import dev.rowcrane.engine.core.model.IndexPart
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.model.ViewDef

/**
 * Renders the MySQL structure model as DDL.
 *
 * [DdlStyle.CLEAN] quotes identifiers only where required and omits only what is identical by definition: a column
 * `CHARACTER SET` and `COLLATE` equal to the table's, `DEFAULT NULL` on a nullable column, `NULL` on a nullable column,
 * `USING BTREE` (where it is the default), `ASC`, and `SQL SECURITY DEFINER`. It keeps `ENGINE`, the table character
 * set and collation (they depend on the target server settings), and it keeps `NULL` on a nullable `timestamp` column,
 * because without `explicit_defaults_for_timestamp` (the 5.7 default) such a column is `NOT NULL` unless it says
 * `NULL`.
 * [DdlStyle.FULL] quotes every identifier and writes all of them. Foreign key actions are written in both styles:
 * the default is `RESTRICT` on 5.7 and `NO ACTION` on 8.x, so omitting one would change the meaning on another server.
 *
 * The default index method is `HASH` on a `MEMORY` table and `BTREE` on any other: the clean style omits
 * `USING <method>` only when it equals that default, and the full style always writes it. A key without index detail
 * is a plain `BTREE` key of ascending whole columns.
 *
 * Every object is qualified with its database. Object renderers end with a newline. MySQL has no owners and no
 * sequences, so neither is rendered.
 *
 * A view definition is rendered exactly as the model holds it, and the server writes it with the name of the database
 * the view was read from (`` `app`.`c`.`id` ``). The text therefore runs only where the database has that name; a
 * restore into another database name is the job of the dump step, not of this renderer. The round trip
 * test renames the database in the model, including the qualifier in the view definitions, before it renders.
 *
 * Views are rendered after all tables, in catalog order: a view that selects from another view is not reordered.
 *
 * Model fields that cannot be rendered: `IndexDef.definition` is ignored, an index must carry [IndexDef.parts].
 *
 * The renderer writes these model strings as they are, so they must be server catalog text, never user input:
 * `type`, `charset`, `collation`, `default` (SQL text by contract, literals already quoted by the introspector),
 * `generated.expression`, `onUpdate`, `CheckConstraint.expression`, `IndexPart.expression`, `IndexDef.kind` and
 * `method`, foreign key `onUpdate` and `onDelete`, `TableDef.engine`, `charset`, `collation` and `options`,
 * `ViewDef.query`, `checkOption` and `security`. Names go through [MysqlIdentifiers] and table, column and index
 * comments through [MysqlLiterals.quote].
 */
public object MysqlDdlRenderer {

    /**
     * Renders [t] as `CREATE TABLE` followed by its foreign keys as `ALTER TABLE ... ADD CONSTRAINT`. A leading
     * `-- not rendered:` line is written for each label in [TableDef.unsupported].
     */
    public fun table(t: TableDef, style: DdlStyle): String =
        lines(listOf(createTable(t, style)) + foreignKeys(t, style))

    /**
     * The dump form of one table: [create] is the `CREATE TABLE` without unique and secondary indexes and
     * without foreign keys (the primary key stays), [addIndexes] is the `ALTER TABLE` that adds those indexes, followed
     * by one `ALTER TABLE` for each `FULLTEXT` index after the first, or null when the table has none. Names are not
     * qualified and every statement ends with a newline.
     */
    public class DumpTableSql(public val create: String, public val addIndexes: String?)

    /**
     * Renders [t] for a dump in the clean style, with `AUTO_INCREMENT=[autoIncrement]` as a table option when it is
     * not null. A column with `AUTO_INCREMENT` must be the first column of a key when the table is created: when the
     * primary key does not start with it, the first unique or secondary index that does stays in `CREATE TABLE`.
     */
    public fun dumpTable(t: TableDef, autoIncrement: Long?): DumpTableSql {
        val inline = inlineIndexNames(t)
        val create = createTable(t, DdlStyle.CLEAN, DumpShape(autoIncrement, inline)) + "\n"
        val added = t.indexes.filter { it.name !in inline }
        // InnoDB builds one FULLTEXT index per statement (error 1795 on 5.7, 8.0 and 8.4, verified 2026-11-11): the
        // first one joins the other indexes, each further one gets an ALTER TABLE of its own.
        val laterFulltext = added.filter { it.kind == FULLTEXT }.drop(1)
        val items = t.uniques.filter { it.name !in inline }.map { key("UNIQUE KEY ${id(it.name, DdlStyle.CLEAN)}", it, t, DdlStyle.CLEAN) } +
            added.filter { it !in laterFulltext }.map { index(it, t, DdlStyle.CLEAN) }
        val statements = listOf(items).filter { it.isNotEmpty() } + laterFulltext.map { listOf(index(it, t, DdlStyle.CLEAN)) }
        val alter = statements.joinToString("") { alterAdd(t, it) }.ifEmpty { null }
        return DumpTableSql(create, alter)
    }

    private const val FULLTEXT = "FULLTEXT"

    private fun alterAdd(t: TableDef, items: List<String>): String =
        "ALTER TABLE ${id(t.name, DdlStyle.CLEAN)}\n" + items.joinToString(",\n") { "    ADD $it" } + ";\n"

    /** Renders [fk] of [t] as `ALTER TABLE ... ADD CONSTRAINT` for a dump: names are not qualified. */
    public fun dumpForeignKey(t: TableDef, fk: ForeignKey): String {
        val style = DdlStyle.CLEAN
        return "ALTER TABLE ${id(t.name, style)}\n" +
            "    ADD CONSTRAINT ${id(fk.name, style)} FOREIGN KEY (${idList(fk.columns, style)}) " +
            "REFERENCES ${id(fk.refTable, style)} (${idList(fk.refColumns, style)}) " +
            "ON UPDATE ${fk.onUpdate} ON DELETE ${fk.onDelete};\n"
    }

    /** What a dump changes in `CREATE TABLE`: the counter option and the indexes that stay inside it. */
    private class DumpShape(val autoIncrement: Long?, val inlineIndexes: Set<String>)

    private fun inlineIndexNames(t: TableDef): Set<String> {
        val auto = t.columns.firstOrNull { it.autoIncrement } ?: return emptySet()
        val primaryFirst = t.primaryKey?.let { it.index?.parts?.firstOrNull()?.column ?: it.columns.firstOrNull() }
        if (primaryFirst == auto.name) return emptySet()
        val unique = t.uniques.firstOrNull { (it.index?.parts?.firstOrNull()?.column ?: it.columns.firstOrNull()) == auto.name }?.name
        val secondary = t.indexes.firstOrNull { it.parts.firstOrNull()?.column == auto.name }?.name
        return setOfNotNull(unique ?: secondary)
    }

    /** Renders [v] as `CREATE VIEW`. */
    public fun view(v: ViewDef, style: DdlStyle): String = lines(listOf(createView(v, style)))

    /**
     * Renders the whole [model] as one script, in this order: tables without their foreign keys, in catalog order,
     * then all foreign keys, then views. The databases are not created.
     */
    public fun schema(model: SchemaModel, style: DdlStyle): String {
        val tables = model.schemas.flatMap { it.tables }
        val views = model.schemas.flatMap { it.views }
        val sections = listOf(
            tables.map { createTable(it, style) }.separated(),
            tables.flatMap { foreignKeys(it, style) },
            views.map { createView(it, style) }.separated(),
        )
        return sections.filter { it.isNotEmpty() }.joinToString("\n") { it.joinToString("\n") + "\n" }
    }

    private fun lines(statements: List<String>): String = statements.joinToString("\n") + "\n"

    /** Joins multi-line statements with a blank line between them. */
    private fun List<String>.separated(): List<String> =
        if (isEmpty()) this else listOf(joinToString("\n\n"))

    private fun id(name: String, style: DdlStyle): String =
        if (style == DdlStyle.CLEAN) MysqlIdentifiers.quoteIfNeeded(name) else MysqlIdentifiers.quote(name)

    private fun qualified(schema: String, name: String, style: DdlStyle): String =
        MysqlIdentifiers.qualified(schema, name, quoteAlways = style == DdlStyle.FULL)

    private fun literal(value: String): String = MysqlLiterals.quote(value)

    /** ` NOT ENFORCED` in both styles; ` ENFORCED` only in full, where the default is written out too. */
    private fun checkEnforcement(c: CheckConstraint, style: DdlStyle): String = when {
        !c.enforced -> " NOT ENFORCED"
        style == DdlStyle.FULL -> " ENFORCED"
        else -> ""
    }

    private fun idList(names: List<String>, style: DdlStyle): String = names.joinToString(", ") { id(it, style) }

    private fun createTable(t: TableDef, style: DdlStyle, dump: DumpShape? = null): String {
        val header = if (dump == null) {
            t.unsupported.joinToString("") { "-- not rendered: $it\n" } + "CREATE TABLE ${qualified(t.schema, t.name, style)}"
        } else {
            "CREATE TABLE ${id(t.name, style)}"
        }
        val uniques = if (dump == null) t.uniques else t.uniques.filter { it.name in dump.inlineIndexes }
        val indexes = if (dump == null) t.indexes else t.indexes.filter { it.name in dump.inlineIndexes }
        val items = t.columns.map { column(it, t, style) } +
            listOfNotNull(
                t.primaryKey?.let { key("PRIMARY KEY", it, t, style) },
            ) +
            uniques.map { key("UNIQUE KEY ${id(it.name, style)}", it, t, style) } +
            indexes.map { index(it, t, style) } +
            t.checks.map { "CONSTRAINT ${id(it.name, style)} CHECK (${it.expression})${checkEnforcement(it, style)}" }
        val options = listOfNotNull(
            t.engine?.let { "ENGINE=$it" },
            t.charset?.let { "DEFAULT CHARSET=$it" },
            t.collation?.let { "COLLATE=$it" },
            t.options,
            dump?.autoIncrement?.let { "AUTO_INCREMENT=$it" },
            t.comment?.let { "COMMENT=${literal(it)}" },
        )
        val tail = (if (options.isEmpty()) "" else " " + options.joinToString(" ")) + ";"
        if (items.isEmpty()) return "$header ()$tail"
        return header + " (\n" + items.joinToString(",\n") { "    $it" } + "\n)" + tail
    }

    private fun column(c: ColumnDef, t: TableDef, style: DdlStyle): String {
        val full = style == DdlStyle.FULL
        val parts = arrayListOf(id(c.name, style), c.type)
        if (full || c.charset != t.charset || c.collation != t.collation) {
            c.charset?.let { parts.add("CHARACTER SET $it") }
            c.collation?.let { parts.add("COLLATE $it") }
        }
        c.generated?.let { parts.add("GENERATED ALWAYS AS (${MysqlCatalogRules.checkExpression(it.expression)}) ${if (it.stored) "STORED" else "VIRTUAL"}") }
        if (c.notNull) {
            parts.add("NOT NULL")
        } else if (full || c.type.startsWith("timestamp", ignoreCase = true)) {
            parts.add("NULL")
        }
        if (c.default != null) {
            parts.add("DEFAULT ${c.default}")
        } else if (full && !c.notNull && c.generated == null) {
            parts.add("DEFAULT NULL")
        }
        c.onUpdate?.let { parts.add("ON UPDATE $it") }
        if (c.invisible) parts.add("INVISIBLE")
        if (c.autoIncrement) parts.add("AUTO_INCREMENT")
        c.comment?.let { parts.add("COMMENT ${literal(it)}") }
        return parts.joinToString(" ")
    }

    /** The index method the server uses when none is written: `HASH` on a `MEMORY` table, `BTREE` otherwise. */
    private fun defaultMethod(t: TableDef): String = if (t.engine.equals("MEMORY", ignoreCase = true)) "HASH" else "BTREE"

    /**
     * One index inside `CREATE TABLE`. A unique index that the model keeps as an index (not a plain visible `BTREE`
     * one) is rendered as `UNIQUE KEY` with its method, comment and visibility.
     */
    private fun index(i: IndexDef, t: TableDef, style: DdlStyle): String {
        val kind = when {
            i.kind != null -> "${i.kind} KEY"
            i.unique -> "UNIQUE KEY"
            else -> "KEY"
        }
        return indexBody("$kind ${id(i.name, style)}", i, t, style)
    }

    /** [head] followed by the parts, method, comment and visibility of [i]. */
    private fun indexBody(head: String, i: IndexDef, t: TableDef, style: DdlStyle): String {
        require(i.parts.isNotEmpty()) { "MySQL index ${i.name} has no key parts" }
        // `ASC` is written only for BTREE key parts; for other kinds it is not verified that the server accepts it.
        val explicitAsc = style == DdlStyle.FULL && i.kind == null && i.method == "BTREE"
        val parts = i.parts.joinToString(", ") { part(it, explicitAsc, style) }
        val method = i.method?.takeIf { style == DdlStyle.FULL || it != defaultMethod(t) }?.let { " USING $it" }.orEmpty()
        val comment = i.comment?.let { " COMMENT ${literal(it)}" }.orEmpty()
        return "$head ($parts)$method$comment" + if (i.visible) "" else " INVISIBLE"
    }

    /**
     * `PRIMARY KEY` or `UNIQUE KEY <name>` ([head]). With [KeyConstraint.index] it renders that index. Without it the
     * key is a plain `BTREE` key of ascending whole columns: the full style writes `ASC` and `USING BTREE`, the clean
     * style writes `USING BTREE` only where the table's default method is not `BTREE`.
     */
    private fun key(head: String, k: KeyConstraint, t: TableDef, style: DdlStyle): String {
        k.index?.let { return indexBody(head, it, t, style) }
        val full = style == DdlStyle.FULL
        val columns = k.columns.joinToString(", ") { id(it, style) + if (full) " ASC" else "" }
        val method = if (full || defaultMethod(t) != "BTREE") " USING BTREE" else ""
        return "$head ($columns)$method"
    }

    private fun part(p: IndexPart, explicitAsc: Boolean, style: DdlStyle): String {
        val key = if (p.column != null) {
            id(p.column!!, style) + (p.length?.let { "($it)" }.orEmpty())
        } else {
            "(${p.expression})"
        }
        return key + when {
            p.descending -> " DESC"
            explicitAsc -> " ASC"
            else -> ""
        }
    }

    private fun foreignKeys(t: TableDef, style: DdlStyle): List<String> = t.foreignKeys.map { fk -> foreignKey(t, fk, style) }

    private fun foreignKey(t: TableDef, fk: ForeignKey, style: DdlStyle): String =
        "ALTER TABLE ${qualified(t.schema, t.name, style)}\n" +
            "    ADD CONSTRAINT ${id(fk.name, style)} FOREIGN KEY (${idList(fk.columns, style)}) " +
            "REFERENCES ${qualified(fk.refSchema, fk.refTable, style)} (${idList(fk.refColumns, style)}) " +
            "ON UPDATE ${fk.onUpdate} ON DELETE ${fk.onDelete};"

    private fun createView(v: ViewDef, style: DdlStyle): String {
        val security = v.security?.takeIf { style == DdlStyle.FULL || it != "DEFINER" }?.let { "SQL SECURITY $it " }.orEmpty()
        return "CREATE ${security}VIEW ${qualified(v.schema, v.name, style)} AS\n" +
            v.query.trim().removeSuffix(";").trimEnd() +
            (v.checkOption?.let { "\nWITH $it CHECK OPTION" }.orEmpty()) + ";"
    }
}
