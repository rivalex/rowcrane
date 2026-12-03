package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.RowSink
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.model.ExtensionDef
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.SequenceDef
import dev.rowcrane.engine.postgres.PostgresIdentifiers
import dev.rowcrane.engine.postgres.PostgresLiterals

/**
 * Catalog reads that only a dump needs: extensions, view dependency order, the census of objects the
 * dump does not support, and the current value of sequences. System schemas are never inspected.
 */
public object PostgresDumpCatalog {

    /** The installed extensions except `plpgsql`, by name. */
    public fun extensions(session: DbSession): List<ExtensionDef> =
        rows(
            session,
            """
            SELECT e.extname, n.nspname
            FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace
            WHERE e.extname <> 'plpgsql'
            ORDER BY e.extname COLLATE "C"
            """.trimIndent(),
        ).map { ExtensionDef(it[0] as String, it[1] as String) }

    /**
     * [model] without the tables, views and sequences that belong to an extension (`pg_depend` deptype `e`):
     * `CREATE EXTENSION` recreates them, so a dump that wrote them would collide with it on restore.
     */
    public fun withoutExtensionMembers(session: DbSession, model: SchemaModel): SchemaModel {
        val members = rows(
            session,
            """
            SELECT n.nspname, c.relname
            FROM pg_depend d JOIN pg_class c ON c.oid = d.objid JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE d.classid = 'pg_class'::regclass AND d.deptype = 'e'
            """.trimIndent(),
        ).map { it[0] as String to it[1] as String }.toSet()
        if (members.isEmpty()) return model
        return model.copy(
            schemas = model.schemas.map { s ->
                s.copy(
                    tables = s.tables.filter { (it.schema to it.name) !in members },
                    views = s.views.filter { (it.schema to it.name) !in members },
                    sequences = s.sequences.filter { (it.schema to it.name) !in members },
                )
            },
        )
    }

    /**
     * The views of [model] in an order that runs on an empty database: a view comes after the views it selects
     * from. Dependencies are read from `pg_depend` and `pg_rewrite`.
     */
    public fun viewOrder(session: DbSession, model: SchemaModel): List<TableRef> {
        val views = model.schemas.flatMap { s -> s.views.map { TableRef(it.schema, it.name) } }
        if (views.isEmpty()) return views
        val dependencies = HashMap<TableRef, MutableSet<TableRef>>()
        val sql = """
            SELECT vn.nspname, v.relname, dn.nspname, d.relname
            FROM pg_depend dep
            JOIN pg_rewrite r ON r.oid = dep.objid
            JOIN pg_class v ON v.oid = r.ev_class
            JOIN pg_namespace vn ON vn.oid = v.relnamespace
            JOIN pg_class d ON d.oid = dep.refobjid
            JOIN pg_namespace dn ON dn.oid = d.relnamespace
            WHERE dep.classid = 'pg_rewrite'::regclass AND dep.refclassid = 'pg_class'::regclass
              AND v.relkind = 'v' AND d.relkind = 'v' AND d.oid <> v.oid
        """.trimIndent()
        for (r in rows(session, sql)) {
            dependencies.getOrPut(TableRef(r[0] as String, r[1] as String)) { HashSet() }
                .add(TableRef(r[2] as String, r[3] as String))
        }
        return ViewOrder.sort(views, dependencies)
    }

    /**
     * One line per object of the schemas of [model] that a dump does not support, named `kind schema.name`
     * (a trigger, a policy or a rule: `kind schema.table.name`; an event trigger has no schema: `event trigger name`),
     * plus one line per [dev.rowcrane.engine.core.model.TableDef.unsupported] entry (`label schema.table`). A
     * publication and a user cast have no schema: `publication name`, `cast source AS target`. A column is
     * `statistics target schema.table.column`; a foreign key declared MATCH FULL is
     * `foreign key MATCH FULL schema.table.constraint`. Objects owned by an extension, and functions generated with a type,
     * are not listed. The lines are in a fixed order, without duplicates; an empty list means nothing stops the dump.
     */
    public fun census(session: DbSession, model: SchemaModel): List<String> {
        val found = LinkedHashSet<String>()
        val names = model.schemas.map { it.name }
        if (names.isNotEmpty()) {
            val scope = "n.nspname IN (" + names.sorted().joinToString(", ") { PostgresLiterals.quote(it) } + ")"
            for (sql in censusQueries(scope)) {
                for (r in rows(session, sql)) found.add("${r[0]} ${r[1]}.${r[2]}")
            }
        }
        for (r in rows(session, EVENT_TRIGGERS)) found.add("event trigger ${r[0]}")
        for (sql in GLOBAL_QUERIES) {
            for (r in rows(session, sql)) found.add(r[0] as String)
        }
        for (schema in model.schemas) {
            for (table in schema.tables) {
                for (label in table.unsupported) found.add("$label ${table.schema}.${table.name}")
            }
        }
        return found.toList()
    }

    /**
     * One `SELECT pg_catalog.setval(...)` statement per sequence of [sequences], with the value read from the
     * sequence itself. A sequence that never had `nextval` is written with `false`, so its next value is its last
     * value. Identity sequences are not in [SequenceDef]: see [identityValues].
     */
    public fun sequenceValues(session: DbSession, sequences: List<SequenceDef>): List<String> =
        sequences.map { s ->
            val name = PostgresIdentifiers.qualified(TableRef(s.schema, s.name))
            val (last, called) = currentValue(session, name)
            "SELECT pg_catalog.setval(${PostgresLiterals.quote(name)}, $last, $called);"
        }

    /**
     * Like [sequenceValues] for the sequences behind the identity columns of [model], which the model does not hold
     * as sequences. The sequence is found at restore time through `pg_get_serial_sequence`, so its generated name
     * does not have to match.
     */
    public fun identityValues(session: DbSession, model: SchemaModel): List<String> {
        val result = ArrayList<String>()
        for (table in model.schemas.flatMap { it.tables }) {
            val qualified = PostgresIdentifiers.qualified(TableRef(table.schema, table.name))
            for (column in table.columns.filter { it.identity != null }) {
                val sequence = rows(
                    session,
                    "SELECT pg_catalog.pg_get_serial_sequence(${PostgresLiterals.quote(qualified)}, " +
                        "${PostgresLiterals.quote(column.name)})",
                ).single()[0] as String
                val (last, called) = currentValue(session, sequence)
                result.add(
                    "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence(${PostgresLiterals.quote(qualified)}, " +
                        "${PostgresLiterals.quote(column.name)}), $last, $called);",
                )
            }
        }
        return result
    }

    private fun currentValue(session: DbSession, qualifiedName: String): Pair<Long, Boolean> {
        val r = rows(session, "SELECT last_value, is_called FROM $qualifiedName").single()
        return (r[0] as Number).toLong() to (r[1] as Boolean)
    }

    private fun rows(session: DbSession, sql: String): List<List<Any?>> {
        val result = ArrayList<List<Any?>>()
        session.query(sql, sink = RowSink { result.add(it) })
        return result
    }

    private fun censusQueries(scope: String): List<String> = listOf(
        // Functions, procedures and aggregates that no extension owns and that are not generated with another object
        // (the constructors of a range type depend on the type, deptype 'i').
        """
        SELECT CASE p.prokind WHEN 'p' THEN 'procedure' WHEN 'a' THEN 'aggregate' WHEN 'w' THEN 'window function'
                              ELSE 'function' END, n.nspname, p.proname
        FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE $scope AND NOT EXISTS (
                SELECT 1 FROM pg_depend d
                WHERE d.classid = 'pg_proc'::regclass AND d.objid = p.oid AND d.deptype IN ('e', 'i'))
        ORDER BY n.nspname, p.proname, 1
        """.trimIndent(),
        // Triggers the user created (constraint triggers of foreign keys are internal).
        """
        SELECT 'trigger', n.nspname, c.relname || '.' || t.tgname
        FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE $scope AND NOT t.tgisinternal AND ${notMember("pg_class", "c")}
        ORDER BY n.nspname, c.relname, t.tgname
        """.trimIndent(),
        // Enum, domain, composite (not the row type of a table) and range types that no extension owns.
        """
        SELECT CASE ty.typtype WHEN 'e' THEN 'enum type' WHEN 'd' THEN 'domain' WHEN 'r' THEN 'range type'
                               ELSE 'composite type' END, n.nspname, ty.typname
        FROM pg_type ty JOIN pg_namespace n ON n.oid = ty.typnamespace
        WHERE $scope
          AND (ty.typtype IN ('e', 'd', 'r')
               OR (ty.typtype = 'c' AND EXISTS (SELECT 1 FROM pg_class c WHERE c.oid = ty.typrelid AND c.relkind = 'c')))
          AND NOT EXISTS (
                SELECT 1 FROM pg_depend d
                WHERE d.classid = 'pg_type'::regclass AND d.objid = ty.oid AND d.deptype = 'e')
        ORDER BY n.nspname, ty.typname
        """.trimIndent(),
        // Relations: materialized views, foreign tables, partitioned tables, partitions, inheritance children.
        """
        SELECT CASE WHEN c.relkind = 'm' THEN 'materialized view' WHEN c.relkind = 'f' THEN 'foreign table'
                    WHEN c.relkind = 'p' THEN 'partitioned table' WHEN c.relispartition THEN 'table partition'
                    ELSE 'table inheritance' END, n.nspname, c.relname
        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE $scope
          AND (c.relkind IN ('m', 'f', 'p') OR c.relispartition
               OR (c.relkind = 'r' AND EXISTS (SELECT 1 FROM pg_inherits i WHERE i.inhrelid = c.oid)))
          AND ${notMember("pg_class", "c")}
        ORDER BY n.nspname, c.relname
        """.trimIndent(),
        """
        SELECT 'policy', n.nspname, c.relname || '.' || pol.polname
        FROM pg_policy pol JOIN pg_class c ON c.oid = pol.polrelid JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE $scope AND ${notMember("pg_class", "c")}
        ORDER BY n.nspname, c.relname, pol.polname
        """.trimIndent(),
        // Rules other than the _RETURN rule that makes a view a view.
        """
        SELECT 'rule', n.nspname, c.relname || '.' || r.rulename
        FROM pg_rewrite r JOIN pg_class c ON c.oid = r.ev_class JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE $scope AND r.rulename <> '_RETURN' AND ${notMember("pg_class", "c")}
        ORDER BY n.nspname, c.relname, r.rulename
        """.trimIndent(),
        // Objects the model does not carry and a restore would lose silently or fail on.
        """
        SELECT 'extended statistics', n.nspname, s.stxname
        FROM pg_statistic_ext s JOIN pg_namespace n ON n.oid = s.stxnamespace JOIN pg_class c ON c.oid = s.stxrelid
        WHERE $scope AND ${notMember("pg_class", "c")}
        ORDER BY n.nspname, s.stxname
        """.trimIndent(),
        """
        SELECT 'collation', n.nspname, co.collname
        FROM pg_collation co JOIN pg_namespace n ON n.oid = co.collnamespace
        WHERE $scope AND ${notMember("pg_collation", "co")}
        ORDER BY n.nspname, co.collname
        """.trimIndent(),
        """
        SELECT 'text search configuration', n.nspname, t.cfgname
        FROM pg_ts_config t JOIN pg_namespace n ON n.oid = t.cfgnamespace
        WHERE $scope AND ${notMember("pg_ts_config", "t")}
        ORDER BY n.nspname, t.cfgname
        """.trimIndent(),
        """
        SELECT 'text search dictionary', n.nspname, t.dictname
        FROM pg_ts_dict t JOIN pg_namespace n ON n.oid = t.dictnamespace
        WHERE $scope AND ${notMember("pg_ts_dict", "t")}
        ORDER BY n.nspname, t.dictname
        """.trimIndent(),
        // reloptions: fillfactor, autovacuum settings and the like.
        """
        SELECT 'storage parameters', n.nspname, c.relname
        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE $scope AND c.relkind IN ('r', 'p') AND c.reloptions IS NOT NULL AND ${notMember("pg_class", "c")}
        ORDER BY n.nspname, c.relname
        """.trimIndent(),
        """
        SELECT 'index comment', n.nspname, c.relname
        FROM pg_description d
        JOIN pg_class c ON c.oid = d.objoid JOIN pg_namespace n ON n.oid = c.relnamespace
        JOIN pg_index i ON i.indexrelid = c.oid JOIN pg_class t ON t.oid = i.indrelid
        WHERE d.classoid = 'pg_class'::regclass AND d.objsubid = 0 AND $scope AND ${notMember("pg_class", "t")}
        ORDER BY n.nspname, c.relname
        """.trimIndent(),
        """
        SELECT 'constraint comment', n.nspname, c.relname || '.' || con.conname
        FROM pg_description d
        JOIN pg_constraint con ON con.oid = d.objoid JOIN pg_class c ON c.oid = con.conrelid
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE d.classoid = 'pg_constraint'::regclass AND d.objsubid = 0 AND con.conrelid <> 0 AND $scope
          AND ${notMember("pg_class", "c")}
        ORDER BY n.nspname, c.relname, con.conname
        """.trimIndent(),
        // The model renders every foreign key as MATCH SIMPLE.
        """
        SELECT 'foreign key MATCH FULL', n.nspname, c.relname || '.' || con.conname
        FROM pg_constraint con JOIN pg_class c ON c.oid = con.conrelid JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE $scope AND con.contype = 'f' AND con.confmatchtype = 'f' AND ${notMember("pg_class", "c")}
        ORDER BY n.nspname, c.relname, con.conname
        """.trimIndent(),
        // The default differs by version: -1 up to PostgreSQL 16, NULL from 17. Only an explicit target counts.
        """
        SELECT 'statistics target', n.nspname, c.relname || '.' || a.attname
        FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE $scope AND c.relkind IN ('r', 'p') AND a.attnum > 0 AND NOT a.attisdropped
          AND a.attstattarget IS NOT NULL AND a.attstattarget <> -1 AND ${notMember("pg_class", "c")}
        ORDER BY n.nspname, c.relname, a.attnum
        """.trimIndent(),
    )

    /**
     * True for an object [alias] of the catalog [catalog] that no extension owns: no `pg_depend` row of deptype 'e'
     * (or one of [deptypes] when given, for objects that are also generated with a type).
     */
    private fun notMember(catalog: String, alias: String, deptypes: String = "'e'"): String =
        "NOT EXISTS (SELECT 1 FROM pg_depend x WHERE x.classid = '$catalog'::regclass AND x.objid = $alias.oid " +
            "AND x.deptype IN ($deptypes))"

    /** Objects outside any schema; each row is the whole census line. Casts below the first user oid are built in; the cast a range type creates for its multirange is not listed. */
    private val GLOBAL_QUERIES = listOf(
        "SELECT 'publication ' || p.pubname FROM pg_publication p ORDER BY p.pubname",
        """
        SELECT 'cast ' || format_type(c.castsource, NULL) || ' AS ' || format_type(c.casttarget, NULL)
        FROM pg_cast c
        WHERE c.oid >= 16384 AND ${notMember("pg_cast", "c", "'e', 'i'")}
        ORDER BY 1
        """.trimIndent(),
    )

    private val EVENT_TRIGGERS = """
        SELECT e.evtname FROM pg_event_trigger e
        WHERE NOT EXISTS (
                SELECT 1 FROM pg_depend d
                WHERE d.classid = 'pg_event_trigger'::regclass AND d.objid = e.oid AND d.deptype = 'e')
        ORDER BY e.evtname
    """.trimIndent()
}
