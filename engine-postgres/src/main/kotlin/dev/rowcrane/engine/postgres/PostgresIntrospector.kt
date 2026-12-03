package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.RowSink
import dev.rowcrane.engine.core.model.CheckConstraint
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.ColumnRef
import dev.rowcrane.engine.core.model.ForeignKey
import dev.rowcrane.engine.core.model.Generated
import dev.rowcrane.engine.core.model.Identity
import dev.rowcrane.engine.core.model.IndexDef
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.SchemaDef
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.SequenceDef
import dev.rowcrane.engine.core.model.SequenceOptions
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.model.ViewDef

/**
 * Reads the structure of a PostgreSQL database from the system catalogs.
 *
 * Every catalog kind is read with one query for the whole scope. The queries carry no parameters:
 * schema names are rendered with [PostgresLiterals.quote].
 */
public class PostgresIntrospector(private val session: DbSession) {

    /**
     * Reads the model of [schemas], or of every schema except the system ones when [schemas] is null.
     */
    public fun introspect(schemas: Set<String>? = null): SchemaModel {
        if (schemas != null && schemas.isEmpty()) return SchemaModel(emptyList())
        val scope = scopeFilter(schemas)

        val schemaRows = rows(
            """
            SELECT n.nspname, pg_get_userbyid(n.nspowner), d.description
            FROM pg_namespace n
            LEFT JOIN pg_description d
              ON d.objoid = n.oid AND d.classoid = 'pg_namespace'::regclass AND d.objsubid = 0
            WHERE $scope
            ORDER BY n.nspname
            """,
        )

        // Sequences first: identity columns take their options from the sequences they own.
        val identityOptions = HashMap<ColumnRef, SequenceOptions>()
        val sequencesBySchema = HashMap<String, MutableList<SequenceDef>>()
        for (r in sequenceRows(scope)) {
            val options = SequenceOptions(
                type = r[4] as String,
                start = r[5] as Long,
                increment = r[6] as Long,
                min = r[7] as Long,
                max = r[8] as Long,
                cache = r[9] as Long,
                cycle = r[10] as Boolean,
            )
            val owner = if (r[11] == null) null else ColumnRef(r[11] as String, r[12] as String, r[13] as String)
            when (r[14] as String?) {
                "i" -> identityOptions[owner!!] = options
                else -> sequencesBySchema.getOrPut(r[0] as String) { ArrayList() }.add(
                    SequenceDef(
                        schema = r[0] as String,
                        name = r[1] as String,
                        owner = r[2] as String?,
                        comment = r[3] as String?,
                        options = options,
                        ownedBy = owner,
                    ),
                )
            }
        }

        val columnsByTable = HashMap<Pair<String, String>, MutableList<ColumnDef>>()
        for (r in columnRows(scope)) {
            val schema = r[0] as String
            val table = r[1] as String
            val name = r[2] as String
            val expression = r[5] as String?
            val identityKind = r[6] as String
            val generatedKind = r[7] as String
            val identity = if (identityKind.isEmpty()) {
                null
            } else {
                val options = checkNotNull(identityOptions[ColumnRef(schema, table, name)]) {
                    "Identity column $schema.$table.$name has no identity sequence"
                }
                Identity(always = identityKind == "a", sequence = options)
            }
            val generated = if (generatedKind.isEmpty()) {
                null
            } else {
                Generated(expression = checkNotNull(expression), stored = generatedKind == "s")
            }
            columnsByTable.getOrPut(schema to table) { ArrayList() }.add(
                ColumnDef(
                    name = name,
                    type = r[3] as String,
                    notNull = r[4] as Boolean,
                    default = if (generated != null) null else expression,
                    identity = identity,
                    generated = generated,
                    collation = r[8] as String?,
                    comment = r[9] as String?,
                ),
            )
        }

        val primaryKeys = HashMap<Pair<String, String>, KeyConstraint>()
        val uniques = HashMap<Pair<String, String>, MutableList<KeyConstraint>>()
        val checks = HashMap<Pair<String, String>, MutableList<CheckConstraint>>()
        val foreignKeys = HashMap<Pair<String, String>, MutableList<ForeignKey>>()
        val exclusions = HashSet<Pair<String, String>>()
        for (r in constraintRows(scope)) {
            val key = (r[0] as String) to (r[1] as String)
            val name = r[2] as String
            val deferrable = r[4] as Boolean
            val initiallyDeferred = r[5] as Boolean
            when (r[3] as String) {
                "p" -> primaryKeys[key] = KeyConstraint(name, names(r[6]), deferrable, initiallyDeferred)
                "u" -> uniques.getOrPut(key) { ArrayList() }
                    .add(KeyConstraint(name, names(r[6]), deferrable, initiallyDeferred))
                "c" -> checks.getOrPut(key) { ArrayList() }.add(CheckConstraint(name, checkExpression(r[10] as String)))
                "f" -> foreignKeys.getOrPut(key) { ArrayList() }.add(
                    ForeignKey(
                        name = name,
                        columns = names(r[6]),
                        refSchema = r[7] as String,
                        refTable = r[8] as String,
                        refColumns = names(r[9]),
                        onUpdate = referentialAction(r[11] as String),
                        onDelete = referentialAction(r[12] as String),
                        deferrable = deferrable,
                        initiallyDeferred = initiallyDeferred,
                    ),
                )
                "x" -> exclusions.add(key)
                else -> Unit // 'n' (PostgreSQL 18 NOT NULL) is read from attnotnull; 't' is a constraint trigger.
            }
        }

        val indexesByTable = HashMap<Pair<String, String>, MutableList<IndexDef>>()
        for (r in indexRows(scope)) {
            indexesByTable.getOrPut((r[0] as String) to (r[1] as String)) { ArrayList() }
                .add(IndexDef(name = r[2] as String, definition = r[3] as String))
        }

        val tablesBySchema = HashMap<String, MutableList<TableDef>>()
        for (r in tableRows(scope)) {
            val schema = r[0] as String
            val name = r[1] as String
            val key = schema to name
            val unsupported = ArrayList<String>()
            when (r[2] as String) {
                "p" -> unsupported.add("partitioned table")
            }
            if (r[4] as Boolean) unsupported.add("table partition")
            if (r[8] as Boolean) unsupported.add("table inheritance")
            if (r[5] as Boolean) unsupported.add("row level security")
            if (r[9] as Boolean) unsupported.add("triggers")
            if (key in exclusions) unsupported.add("exclusion constraint")
            if (r[6] as Boolean) unsupported.add("typed table")
            tablesBySchema.getOrPut(schema) { ArrayList() }.add(
                TableDef(
                    schema = schema,
                    name = name,
                    owner = r[7] as String?,
                    comment = r[10] as String?,
                    unlogged = (r[3] as String) == "u",
                    columns = columnsByTable[key].orEmpty(),
                    primaryKey = primaryKeys[key],
                    uniques = uniques[key].orEmpty(),
                    checks = checks[key].orEmpty(),
                    foreignKeys = foreignKeys[key].orEmpty(),
                    indexes = indexesByTable[key].orEmpty(),
                    unsupported = unsupported,
                ),
            )
        }

        val viewsBySchema = HashMap<String, MutableList<ViewDef>>()
        for (r in viewRows(scope)) {
            viewsBySchema.getOrPut(r[0] as String) { ArrayList() }.add(
                ViewDef(
                    schema = r[0] as String,
                    name = r[1] as String,
                    owner = r[2] as String?,
                    comment = r[4] as String?,
                    query = r[3] as String,
                ),
            )
        }

        return SchemaModel(
            schemaRows.map { r ->
                val name = r[0] as String
                SchemaDef(
                    name = name,
                    owner = r[1] as String?,
                    comment = r[2] as String?,
                    tables = tablesBySchema[name].orEmpty(),
                    views = viewsBySchema[name].orEmpty(),
                    sequences = sequencesBySchema[name].orEmpty(),
                )
            },
        )
    }

    private fun scopeFilter(schemas: Set<String>?): String =
        if (schemas == null) {
            "n.nspname NOT IN ('pg_catalog', 'information_schema', 'pg_toast') " +
                "AND n.nspname NOT LIKE 'pg\\_temp\\_%' AND n.nspname NOT LIKE 'pg\\_toast\\_temp\\_%'"
        } else {
            "n.nspname IN (" + schemas.sorted().joinToString(", ") { PostgresLiterals.quote(it) } + ")"
        }

    private fun rows(sql: String): List<List<Any?>> {
        val result = ArrayList<List<Any?>>()
        session.query(
            sql.trimIndent(),
            sink = RowSink { row ->
                result.add(row)
            },
        )
        return result
    }

    /** Sequences with the column that owns them: deptype 'a' for OWNED BY, 'i' for an identity column. */
    private fun sequenceRows(scope: String): List<List<Any?>> = rows(
        """
        SELECT n.nspname, s.relname, pg_get_userbyid(s.relowner), d.description,
               format_type(q.seqtypid, NULL), q.seqstart, q.seqincrement, q.seqmin, q.seqmax, q.seqcache, q.seqcycle,
               tn.nspname, t.relname, ta.attname, dep.deptype::text
        FROM pg_class s
        JOIN pg_namespace n ON n.oid = s.relnamespace
        JOIN pg_sequence q ON q.seqrelid = s.oid
        LEFT JOIN pg_description d
          ON d.objoid = s.oid AND d.classoid = 'pg_class'::regclass AND d.objsubid = 0
        LEFT JOIN pg_depend dep
          ON dep.classid = 'pg_class'::regclass AND dep.objid = s.oid
         AND dep.refclassid = 'pg_class'::regclass AND dep.refobjsubid > 0 AND dep.deptype IN ('a', 'i')
        LEFT JOIN pg_class t ON t.oid = dep.refobjid
        LEFT JOIN pg_namespace tn ON tn.oid = t.relnamespace
        LEFT JOIN pg_attribute ta ON ta.attrelid = dep.refobjid AND ta.attnum = dep.refobjsubid
        WHERE s.relkind = 'S' AND $scope
        ORDER BY n.nspname, s.relname
        """,
    )

    private fun columnRows(scope: String): List<List<Any?>> = rows(
        """
        SELECT n.nspname, c.relname, a.attname, format_type(a.atttypid, a.atttypmod), a.attnotnull,
               pg_get_expr(ad.adbin, ad.adrelid), a.attidentity::text, a.attgenerated::text,
               CASE WHEN a.attcollation <> ty.typcollation THEN co.collname END,
               d.description
        FROM pg_attribute a
        JOIN pg_class c ON c.oid = a.attrelid
        JOIN pg_namespace n ON n.oid = c.relnamespace
        JOIN pg_type ty ON ty.oid = a.atttypid
        LEFT JOIN pg_collation co ON co.oid = a.attcollation
        LEFT JOIN pg_attrdef ad ON ad.adrelid = a.attrelid AND ad.adnum = a.attnum
        LEFT JOIN pg_description d
          ON d.objoid = c.oid AND d.classoid = 'pg_class'::regclass AND d.objsubid = a.attnum
        WHERE c.relkind IN ('r', 'p') AND a.attnum > 0 AND NOT a.attisdropped AND $scope
        ORDER BY n.nspname, c.relname, a.attnum
        """,
    )

    private fun constraintRows(scope: String): List<List<Any?>> = rows(
        """
        SELECT n.nspname, c.relname, con.conname, con.contype::text, con.condeferrable, con.condeferred,
               (SELECT array_agg(a.attname::text ORDER BY k.ord)
                  FROM unnest(con.conkey) WITH ORDINALITY AS k(attnum, ord)
                  JOIN pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = k.attnum),
               rn.nspname, rc.relname,
               (SELECT array_agg(a.attname::text ORDER BY k.ord)
                  FROM unnest(con.confkey) WITH ORDINALITY AS k(attnum, ord)
                  JOIN pg_attribute a ON a.attrelid = con.confrelid AND a.attnum = k.attnum),
               pg_get_constraintdef(con.oid, true), con.confupdtype::text, con.confdeltype::text
        FROM pg_constraint con
        JOIN pg_class c ON c.oid = con.conrelid
        JOIN pg_namespace n ON n.oid = c.relnamespace
        LEFT JOIN pg_class rc ON rc.oid = con.confrelid
        LEFT JOIN pg_namespace rn ON rn.oid = rc.relnamespace
        WHERE con.contype IN ('p', 'u', 'c', 'f', 'x') AND $scope
        ORDER BY n.nspname, c.relname, con.conname
        """,
    )

    /** Indexes that do not back a primary key, unique or exclusion constraint. */
    private fun indexRows(scope: String): List<List<Any?>> = rows(
        """
        SELECT n.nspname, tc.relname, ic.relname, pg_get_indexdef(i.indexrelid)
        FROM pg_index i
        JOIN pg_class ic ON ic.oid = i.indexrelid
        JOIN pg_class tc ON tc.oid = i.indrelid
        JOIN pg_namespace n ON n.oid = tc.relnamespace
        WHERE NOT EXISTS (
                SELECT 1 FROM pg_constraint con
                WHERE con.conindid = i.indexrelid AND con.contype IN ('p', 'u', 'x')
              )
          AND $scope
        ORDER BY n.nspname, tc.relname, ic.relname
        """,
    )

    private fun tableRows(scope: String): List<List<Any?>> = rows(
        """
        SELECT n.nspname, c.relname, c.relkind::text, c.relpersistence::text, c.relispartition, c.relrowsecurity,
               c.reloftype <> 0, pg_get_userbyid(c.relowner),
               EXISTS (SELECT 1 FROM pg_inherits i WHERE i.inhrelid = c.oid AND NOT c.relispartition),
               EXISTS (SELECT 1 FROM pg_trigger t WHERE t.tgrelid = c.oid AND NOT t.tgisinternal),
               d.description
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        LEFT JOIN pg_description d
          ON d.objoid = c.oid AND d.classoid = 'pg_class'::regclass AND d.objsubid = 0
        WHERE c.relkind IN ('r', 'p') AND $scope
        ORDER BY n.nspname, c.relname
        """,
    )

    private fun viewRows(scope: String): List<List<Any?>> = rows(
        """
        SELECT v.schemaname, v.viewname, pg_get_userbyid(c.relowner), pg_get_viewdef(c.oid, true), d.description
        FROM pg_views v
        JOIN pg_namespace n ON n.nspname = v.schemaname
        JOIN pg_class c ON c.relnamespace = n.oid AND c.relname = v.viewname
        LEFT JOIN pg_description d
          ON d.objoid = c.oid AND d.classoid = 'pg_class'::regclass AND d.objsubid = 0
        WHERE $scope
        ORDER BY v.schemaname, v.viewname
        """,
    )

    private fun names(value: Any?): List<String> =
        (value as List<*>).map { it as String }

    private fun checkExpression(definition: String): String =
        CHECK_DEFINITION.matchEntire(definition)?.groupValues?.get(1) ?: definition

    private fun referentialAction(code: String): String = when (code) {
        "a" -> "NO ACTION"
        "r" -> "RESTRICT"
        "c" -> "CASCADE"
        "n" -> "SET NULL"
        "d" -> "SET DEFAULT"
        else -> error("Unknown referential action code: $code")
    }

    private companion object {
        val CHECK_DEFINITION = Regex("CHECK \\((.*)\\)(?: NO INHERIT)?(?: NOT VALID)?", RegexOption.DOT_MATCHES_ALL)
    }
}
