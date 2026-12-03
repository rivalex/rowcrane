package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.RowSink
import dev.rowcrane.engine.core.Version
import dev.rowcrane.engine.core.model.CheckConstraint
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.ForeignKey
import dev.rowcrane.engine.core.model.IndexDef
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.SchemaDef
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.model.ViewDef

/**
 * Reads the structure of MySQL databases (5.7, 8.0, 8.4) from `information_schema`.
 *
 * Every catalog view is read with one query for the whole scope. The queries carry no parameters:
 * schema names are rendered with [MysqlLiterals.nameValue]. In MySQL a schema is a database.
 */
public class MysqlIntrospector(private val session: DbSession) {

    /**
     * Reads the model of the databases named in [schemas]. A name with no database is left out of the model.
     */
    public fun introspect(schemas: Set<String>): SchemaModel {
        if (schemas.isEmpty()) return SchemaModel(emptyList())
        val version = session.serverVersion
        val scope = schemas.sorted().joinToString(", ") { MysqlLiterals.nameValue(it) }
        val expressionDefaults = MysqlCatalogRules.expressionDefaults(version)
        val hasChecks = version >= CHECKS_SINCE
        // From 8.0 the catalog holds expressions escaped one more level than SHOW CREATE TABLE writes them.
        val doubleEscaped = version.major >= 8
        fun expression(value: String): String =
            if (doubleEscaped) MysqlCatalogRules.unescapeCatalogExpression(value) else value

        val schemaRows = rows(
            "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME IN ($scope) ORDER BY SCHEMA_NAME",
        )

        val columnsByTable = HashMap<Pair<String, String>, MutableList<ColumnDef>>()
        for (r in columnRows(scope)) {
            val extra = text(r[6]).orEmpty()
            val rawDefault = text(r[5])?.let { if ("DEFAULT_GENERATED" in extra) expression(it) else it }
            columnsByTable.getOrPut(text(r[0])!! to text(r[1])!!) { ArrayList() }.add(
                ColumnDef(
                    name = text(r[2])!!,
                    type = text(r[3])!!,
                    notNull = MysqlCatalogRules.notNull(text(r[4])!!),
                    default = MysqlCatalogRules.columnDefault(rawDefault, extra, text(r[11])!!, expressionDefaults),
                    identity = null,
                    generated = MysqlCatalogRules.generated(extra, text(r[7])?.let(::expression)),
                    collation = text(r[9]),
                    comment = MysqlCatalogRules.nullIfEmpty(text(r[10])),
                    charset = text(r[8]),
                    autoIncrement = MysqlCatalogRules.autoIncrement(extra),
                    onUpdate = MysqlCatalogRules.onUpdate(extra),
                    invisible = MysqlCatalogRules.invisible(extra),
                ),
            )
        }

        val primaryKeys = HashMap<Pair<String, String>, KeyConstraint>()
        val uniques = HashMap<Pair<String, String>, MutableList<KeyConstraint>>()
        val indexesByTable = HashMap<Pair<String, String>, MutableList<IndexDef>>()
        for (raw in indexes(version, scope)) {
            val key = raw.schema to raw.table
            val index = MysqlCatalogRules.indexDef(raw)
            if (raw.name == "PRIMARY") {
                primaryKeys[key] = MysqlCatalogRules.primaryKey(raw)
                continue
            }
            val unique = MysqlCatalogRules.uniqueKey(index)
            if (unique != null) {
                uniques.getOrPut(key) { ArrayList() }.add(unique)
            } else {
                indexesByTable.getOrPut(key) { ArrayList() }.add(index)
            }
        }

        val checkClauses = HashMap<Pair<String, String>, String>()
        if (hasChecks) {
            for (r in rows(
                "SELECT CONSTRAINT_SCHEMA, CONSTRAINT_NAME, CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS " +
                    "WHERE CONSTRAINT_SCHEMA IN ($scope)",
            )) {
                checkClauses[text(r[0])!! to text(r[1])!!] = expression(text(r[2])!!)
            }
        }
        val foreignKeyColumns = foreignKeyColumns(scope)
        val foreignKeyRules = HashMap<Triple<String, String, String>, List<String>>()
        for (r in rows(
            "SELECT CONSTRAINT_SCHEMA, TABLE_NAME, CONSTRAINT_NAME, UPDATE_RULE, DELETE_RULE " +
                "FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA IN ($scope)",
        )) {
            foreignKeyRules[Triple(text(r[0])!!, text(r[1])!!, text(r[2])!!)] = listOf(text(r[3])!!, text(r[4])!!)
        }
        val checks = HashMap<Pair<String, String>, MutableList<CheckConstraint>>()
        val foreignKeys = HashMap<Pair<String, String>, MutableList<ForeignKey>>()
        val constraintTypes = if (hasChecks) "'FOREIGN KEY', 'CHECK'" else "'FOREIGN KEY'"
        val enforcedColumn = if (hasChecks) "ENFORCED" else "'YES'"
        for (r in rows(
            "SELECT TABLE_SCHEMA, TABLE_NAME, CONSTRAINT_NAME, CONSTRAINT_TYPE, $enforcedColumn FROM information_schema.TABLE_CONSTRAINTS " +
                "WHERE TABLE_SCHEMA IN ($scope) AND CONSTRAINT_TYPE IN ($constraintTypes) " +
                "ORDER BY TABLE_SCHEMA, TABLE_NAME, CONSTRAINT_NAME",
        )) {
            val schema = text(r[0])!!
            val table = text(r[1])!!
            val name = text(r[2])!!
            when (text(r[3])!!) {
                "CHECK" -> checks.getOrPut(schema to table) { ArrayList() }.add(
                    CheckConstraint(
                        name,
                        MysqlCatalogRules.checkExpression(checkClauses.getValue(schema to name)),
                        enforced = text(r[4]) == "YES",
                    ),
                )
                else -> {
                    val parts = foreignKeyColumns.getValue(Triple(schema, table, name))
                    val rules = foreignKeyRules.getValue(Triple(schema, table, name))
                    foreignKeys.getOrPut(schema to table) { ArrayList() }.add(
                        ForeignKey(
                            name = name,
                            columns = parts.map { it.column },
                            refSchema = parts.first().refSchema,
                            refTable = parts.first().refTable,
                            refColumns = parts.map { it.refColumn },
                            onUpdate = rules[0],
                            onDelete = rules[1],
                            deferrable = false,
                            initiallyDeferred = false,
                        ),
                    )
                }
            }
        }

        val tablesWithTriggers = HashSet<Pair<String, String>>()
        for (r in rows(
            "SELECT DISTINCT EVENT_OBJECT_SCHEMA, EVENT_OBJECT_TABLE FROM information_schema.TRIGGERS " +
                "WHERE EVENT_OBJECT_SCHEMA IN ($scope)",
        )) {
            tablesWithTriggers.add(text(r[0])!! to text(r[1])!!)
        }

        val tablesBySchema = HashMap<String, MutableList<TableDef>>()
        for (r in tableRows(scope)) {
            val schema = text(r[0])!!
            val name = text(r[1])!!
            val key = schema to name
            val createOptions = text(r[5]).orEmpty()
            tablesBySchema.getOrPut(schema) { ArrayList() }.add(
                TableDef(
                    schema = schema,
                    name = name,
                    owner = null,
                    comment = MysqlCatalogRules.nullIfEmpty(text(r[6])),
                    unlogged = false,
                    columns = columnsByTable[key].orEmpty(),
                    primaryKey = primaryKeys[key],
                    uniques = uniques[key].orEmpty(),
                    checks = checks[key].orEmpty(),
                    foreignKeys = foreignKeys[key].orEmpty(),
                    indexes = indexesByTable[key].orEmpty(),
                    unsupported = MysqlCatalogRules.unsupported(createOptions, key in tablesWithTriggers),
                    engine = text(r[2]),
                    charset = text(r[4]),
                    collation = text(r[3]),
                    options = MysqlCatalogRules.tableOptions(createOptions),
                ),
            )
        }

        val viewsBySchema = HashMap<String, MutableList<ViewDef>>()
        for (r in rows(
            "SELECT TABLE_SCHEMA, TABLE_NAME, VIEW_DEFINITION, CHECK_OPTION, SECURITY_TYPE FROM information_schema.VIEWS " +
                "WHERE TABLE_SCHEMA IN ($scope) ORDER BY TABLE_SCHEMA, TABLE_NAME",
        )) {
            viewsBySchema.getOrPut(text(r[0])!!) { ArrayList() }.add(
                ViewDef(
                    schema = text(r[0])!!,
                    name = text(r[1])!!,
                    owner = null,
                    comment = null,
                    query = text(r[2])!!,
                    checkOption = MysqlCatalogRules.checkOption(text(r[3])!!),
                    security = text(r[4]),
                ),
            )
        }

        return SchemaModel(
            schemaRows.map { r ->
                val name = text(r[0])!!
                SchemaDef(
                    name = name,
                    owner = null,
                    comment = null,
                    tables = tablesBySchema[name].orEmpty(),
                    views = viewsBySchema[name].orEmpty(),
                    sequences = emptyList(),
                )
            },
        )
    }

    private fun rows(sql: String): List<List<Any?>> {
        val result = ArrayList<List<Any?>>()
        session.query(sql, sink = RowSink { row -> result.add(row) })
        return result
    }

    /** Base tables only: views are read from `VIEWS`. The character set comes from the table collation. */
    private fun tableRows(scope: String): List<List<Any?>> = rows(
        """
        SELECT t.TABLE_SCHEMA, t.TABLE_NAME, t.ENGINE, t.TABLE_COLLATION, c.CHARACTER_SET_NAME, t.CREATE_OPTIONS,
               t.TABLE_COMMENT
        FROM information_schema.TABLES t
        LEFT JOIN information_schema.COLLATION_CHARACTER_SET_APPLICABILITY c ON c.COLLATION_NAME = t.TABLE_COLLATION
        WHERE t.TABLE_TYPE = 'BASE TABLE' AND t.TABLE_SCHEMA IN ($scope)
        ORDER BY t.TABLE_SCHEMA, t.TABLE_NAME
        """.trimIndent(),
    )

    private fun columnRows(scope: String): List<List<Any?>> = rows(
        """
        SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA,
               GENERATION_EXPRESSION, CHARACTER_SET_NAME, COLLATION_NAME, COLUMN_COMMENT, DATA_TYPE
        FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA IN ($scope)
        ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION
        """.trimIndent(),
    )

    /** Index parts grouped by index, in catalog order. `IS_VISIBLE` exists from 8.0, `EXPRESSION` from 8.0.13. */
    private fun indexes(version: Version, scope: String): List<RawIndex> {
        val visible = if (version.major >= 8) "IS_VISIBLE" else "'YES'"
        val expression = if (version >= EXPRESSION_INDEXES_SINCE) "EXPRESSION" else "NULL"
        val grouped = LinkedHashMap<Triple<String, String, String>, RawIndex>()
        for (r in rows(
            """
            SELECT TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, NON_UNIQUE, COLUMN_NAME, COLLATION, SUB_PART, INDEX_TYPE,
                   INDEX_COMMENT, $visible, $expression
            FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA IN ($scope)
            ORDER BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX
            """.trimIndent(),
        )) {
            val schema = text(r[0])!!
            val table = text(r[1])!!
            val name = text(r[2])!!
            val index = grouped.getOrPut(Triple(schema, table, name)) {
                RawIndex(
                    schema = schema,
                    table = table,
                    name = name,
                    unique = (r[3] as Number).toInt() == 0,
                    type = text(r[7])!!,
                    visible = MysqlCatalogRules.visible(text(r[9])),
                    comment = text(r[8]),
                )
            }
            index.parts.add(
                MysqlCatalogRules.indexPart(
                    column = text(r[4]),
                    collation = text(r[5]),
                    subPart = (r[6] as Number?)?.toInt(),
                    // From 8.0 the catalog holds the expression escaped one more level than SHOW CREATE TABLE.
                    expression = text(r[10])?.let { if (version.major >= 8) MysqlCatalogRules.unescapeCatalogExpression(it) else it },
                ),
            )
        }
        return grouped.values.toList()
    }

    private fun foreignKeyColumns(scope: String): Map<Triple<String, String, String>, List<ForeignKeyPart>> {
        val result = LinkedHashMap<Triple<String, String, String>, MutableList<ForeignKeyPart>>()
        for (r in rows(
            """
            SELECT TABLE_SCHEMA, TABLE_NAME, CONSTRAINT_NAME, COLUMN_NAME, REFERENCED_TABLE_SCHEMA,
                   REFERENCED_TABLE_NAME, REFERENCED_COLUMN_NAME
            FROM information_schema.KEY_COLUMN_USAGE
            WHERE TABLE_SCHEMA IN ($scope) AND REFERENCED_TABLE_NAME IS NOT NULL
            ORDER BY TABLE_SCHEMA, TABLE_NAME, CONSTRAINT_NAME, ORDINAL_POSITION
            """.trimIndent(),
        )) {
            result.getOrPut(Triple(text(r[0])!!, text(r[1])!!, text(r[2])!!)) { ArrayList() }.add(
                ForeignKeyPart(
                    column = text(r[3])!!,
                    refSchema = text(r[4])!!,
                    refTable = text(r[5])!!,
                    refColumn = text(r[6])!!,
                ),
            )
        }
        return result
    }

    /** A catalog value as text; null stays null. */
    private fun text(value: Any?): String? = value?.toString()

    private class ForeignKeyPart(val column: String, val refSchema: String, val refTable: String, val refColumn: String)

    private companion object {
        val EXPRESSION_INDEXES_SINCE = Version(8, 0, 13)
        val CHECKS_SINCE = Version(8, 0, 16)
    }
}
