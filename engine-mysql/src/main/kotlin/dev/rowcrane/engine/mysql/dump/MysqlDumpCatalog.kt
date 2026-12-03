package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.RowSink
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.DataOrder
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.mysql.MysqlIdentifiers
import dev.rowcrane.engine.mysql.MysqlLiterals

/**
 * Catalog reads and rules that only a MySQL dump needs: the census of objects the dump does not support, the view
 * algorithm, the view order and the facts of the server that the dump relies on.
 */
public object MysqlDumpCatalog {

    private val SNAPSHOT_ENGINES = setOf("INNODB")
    private val SUPPORTED_ENGINES = setOf("INNODB", "MYISAM", "MEMORY")
    private val ALGORITHMS = setOf("UNDEFINED", "MERGE", "TEMPTABLE")
    private val SECURITIES = setOf("DEFINER", "INVOKER")
    private val CHECK_OPTIONS = setOf("CASCADED", "LOCAL")
    private val ALGORITHM = Regex("^CREATE\\s+ALGORITHM\\s*=\\s*(UNDEFINED|MERGE|TEMPTABLE)\\b", RegexOption.IGNORE_CASE)

    /** True when [engine] is neither InnoDB, MyISAM nor MEMORY (or unknown): the dump does not support the table. */
    public fun unsupportedEngine(engine: String?): Boolean = engine == null || engine.uppercase() !in SUPPORTED_ENGINES

    /** True when the consistent snapshot does not cover a table of [engine]: every engine but InnoDB. */
    public fun outsideSnapshot(engine: String?): Boolean = engine == null || engine.uppercase() !in SNAPSHOT_ENGINES

    /**
     * The `ALGORITHM` of a view from the text of `SHOW CREATE VIEW` (`CREATE ALGORITHM=<a> DEFINER=...`), upper case;
     * `UNDEFINED` when the text does not say.
     */
    public fun viewAlgorithm(showCreateView: String): String =
        ALGORITHM.find(showCreateView.trimStart())?.groupValues?.get(1)?.uppercase() ?: "UNDEFINED"

    /**
     * One `CREATE VIEW` statement without `DEFINER` (the restoring account becomes the definer), ending with `;` and a
     * newline. [text] is the view text without the source database; [security] is `DEFINER` or `INVOKER` (null is
     * `DEFINER`); [checkOption] is `CASCADED`, `LOCAL` or null. The words come from the server and are checked.
     *
     * @throws IllegalArgumentException when [algorithm], [security] or [checkOption] is not one of its known words.
     */
    public fun createView(name: String, algorithm: String, security: String?, checkOption: String?, text: String): String {
        require(algorithm in ALGORITHMS) { "Unknown view algorithm" }
        val sqlSecurity = security ?: "DEFINER"
        require(sqlSecurity in SECURITIES) { "Unknown view security" }
        require(checkOption == null || checkOption in CHECK_OPTIONS) { "Unknown view check option" }
        val body = text.trim().removeSuffix(";").trimEnd()
        val check = checkOption?.let { " WITH $it CHECK OPTION" }.orEmpty()
        return "CREATE ALGORITHM=$algorithm SQL SECURITY $sqlSecurity VIEW ${MysqlIdentifiers.quote(name)} AS $body$check;\n"
    }

    /**
     * The views of [texts] (name to view text) in an order that runs on an empty database: a view comes after the
     * views whose names its text uses. MySQL cannot create a cycle of views; a name that only looks like a reference
     * (a column alias spelled like another view) is the one case where the given order wins.
     */
    public fun viewOrder(texts: Map<String, String>, ignoreCase: Boolean): List<String> {
        val names = texts.keys
        val refs = names.associateWith { TableRef(null, it) }
        val parents = texts.entries.associate { (name, text) ->
            refs.getValue(name) to MysqlViewText.references(text, names, ignoreCase)
                .filter { !it.equals(name, ignoreCase) }
                .map { refs.getValue(it) }.toSet()
        }
        return DataOrder.sort(names.map { refs.getValue(it) }, parents).order.map { it.name }
    }

    /**
     * The census lines that come from the structure model: tables whose engine is not InnoDB, MyISAM or MEMORY
     * (`<engine> table <name>`), the `unsupported` entries of the introspector (`<label> <table>`; the `triggers`
     * label is left out because [objectFindings] already names each trigger), a foreign key
     * towards another database (`foreign key to another database <table>.<constraint>`) and views that read another
     * database (`view reading another database <view>`; [viewForeign] maps a view to the other databases it names).
     */
    public fun modelFindings(
        tables: List<TableDef>,
        viewForeign: Map<String, Set<String>>,
        ignoreCase: Boolean,
    ): List<String> {
        val found = LinkedHashSet<String>()
        for (table in tables) {
            if (unsupportedEngine(table.engine)) found.add("${table.engine ?: "unknown engine"} table ${table.name}")
            for (label in table.unsupported) if (label != TRIGGERS_LABEL) found.add("$label ${table.name}")
            for (fk in table.foreignKeys) {
                if (!fk.refSchema.equals(table.schema, ignoreCase)) {
                    found.add("foreign key to another database ${table.name}.${fk.name}")
                }
            }
        }
        for ((view, foreign) in viewForeign) {
            if (foreign.isNotEmpty()) found.add("view reading another database $view")
        }
        return found.toList()
    }

    /** Routines, triggers, events and partitioned tables of [database], as `<kind> <name>` lines in a fixed order. */
    public fun objectFindings(session: DbSession, database: String): List<String> {
        val scope = MysqlLiterals.nameValue(database)
        val found = LinkedHashSet<String>()
        for (r in rows(session, "SELECT ROUTINE_TYPE, ROUTINE_NAME FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = $scope ORDER BY ROUTINE_TYPE, ROUTINE_NAME")) {
            found.add("${text(r[0])!!.lowercase()} ${text(r[1])}")
        }
        for (r in rows(session, "SELECT TRIGGER_NAME FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = $scope ORDER BY TRIGGER_NAME")) {
            found.add("trigger ${text(r[0])}")
        }
        for (r in rows(session, "SELECT EVENT_NAME FROM information_schema.EVENTS WHERE EVENT_SCHEMA = $scope ORDER BY EVENT_NAME")) {
            found.add("event ${text(r[0])}")
        }
        for (r in rows(session, "SELECT DISTINCT TABLE_NAME FROM information_schema.PARTITIONS WHERE TABLE_SCHEMA = $scope AND PARTITION_NAME IS NOT NULL ORDER BY TABLE_NAME")) {
            found.add("partitioned table ${text(r[0])}")
        }
        return found.toList()
    }

    /** The names of the other databases of the server, from `information_schema.SCHEMATA`. */
    public fun otherDatabases(session: DbSession, database: String, ignoreCase: Boolean): Set<String> =
        rows(session, "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA ORDER BY SCHEMA_NAME")
            .mapNotNull { text(it[0]) }
            .filterNot { it.equals(database, ignoreCase) }
            .toSet()

    /** True when the server compares table and database names without case (`lower_case_table_names` 1 or 2). */
    public fun ignoresCase(session: DbSession): Boolean =
        rows(session, "SELECT @@lower_case_table_names").single()[0].let { (it as Number).toInt() != 0 }

    /** The `ALGORITHM` of view [view] of [database], from `SHOW CREATE VIEW`. */
    public fun algorithm(session: DbSession, database: String, view: String): String {
        val sql = "SHOW CREATE VIEW ${MysqlIdentifiers.quote(database)}.${MysqlIdentifiers.quote(view)}"
        val row = rows(session, sql).singleOrNull() ?: return "UNDEFINED"
        return viewAlgorithm(text(row[1]).orEmpty())
    }

    /** `AUTO_INCREMENT` counter per base table of [database]; a table without one is absent. */
    public fun autoIncrements(session: DbSession, database: String): Map<String, Long> {
        val result = HashMap<String, Long>()
        for (r in rows(
            session,
            "SELECT TABLE_NAME, AUTO_INCREMENT FROM information_schema.TABLES " +
                "WHERE TABLE_SCHEMA = ${MysqlLiterals.nameValue(database)} AND TABLE_TYPE = 'BASE TABLE' AND AUTO_INCREMENT IS NOT NULL",
        )) {
            result[text(r[0])!!] = (r[1] as Number).toLong()
        }
        return result
    }

    private fun rows(session: DbSession, sql: String): List<List<Any?>> {
        val result = ArrayList<List<Any?>>()
        session.query(sql, sink = RowSink { result.add(it) })
        return result
    }

    private fun text(value: Any?): String? = when (value) {
        null -> null
        is ByteArray -> String(value, Charsets.UTF_8)
        else -> value.toString()
    }

    /** The introspector's label for a table with triggers; the census names each trigger itself. */
    private const val TRIGGERS_LABEL = "triggers"
}
