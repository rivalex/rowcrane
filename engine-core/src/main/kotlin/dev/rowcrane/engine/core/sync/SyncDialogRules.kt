package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.direct.DirectAccessPolicy
import dev.rowcrane.engine.core.model.TableDef

/** The kinds of node of the Database tree that a sync can start from. */
public enum class TreeNodeKind { DATA_SOURCE, DATABASE, SCHEMA, TABLE }

/**
 * A selected node of the Database tree.
 *
 * @property database the database the node is in (or is), when the tree shows one.
 * @property schema the schema the node is in (or is), when the tree shows one.
 */
public data class TreeNode(
    public val kind: TreeNodeKind,
    public val dataSourceId: String,
    public val database: String?,
    public val schema: String?,
    public val name: String,
)

/** What a tree selection stands for: one data source, optionally a database, a schema and tables of that schema. */
public data class SelectionScope(
    public val dataSourceId: String,
    public val database: String?,
    public val schema: String?,
    public val tables: List<String>,
)

/** The rules of the sync dialog that do not depend on the IDE. */
public object SyncDialogRules {

    /**
     * The scope of a tree selection, or null when the selection is empty or does not stand for one scope: nodes of
     * several data sources, databases or schemas, or tables without a schema. In MySQL a database is a schema and a
     * session keeps its default database: a DATABASE node is read as the schema and the database is null.
     */
    public fun scope(engine: Engine, nodes: List<TreeNode>): SelectionScope? {
        if (nodes.isEmpty()) return null
        val normal = nodes.map { node ->
            when {
                engine == Engine.MYSQL ->
                    node.copy(database = null, schema = if (node.kind == TreeNodeKind.DATABASE) node.name else node.schema)
                node.kind == TreeNodeKind.DATABASE -> node.copy(database = node.name)
                else -> node
            }
        }
        val dataSource = normal.map { it.dataSourceId }.distinct().singleOrNull() ?: return null
        val databases = normal.mapNotNull { it.database }.distinct()
        val schemas = normal.mapNotNull { it.schema }.distinct()
        if (databases.size > 1 || schemas.size > 1) return null
        val tables = normal.filter { it.kind == TreeNodeKind.TABLE }
        if (tables.isNotEmpty() && schemas.isEmpty()) return null
        return SelectionScope(dataSource, databases.singleOrNull(), schemas.singleOrNull(), tables.map { it.name }.distinct())
    }

    /** The tables of [all] that start checked: the [selected] ones, only while the dialog is still on the selected scope. */
    public fun preselected(all: List<String>, selected: List<String>, onSelectedScope: Boolean): Set<String> =
        if (onSelectedScope) all.filterTo(LinkedHashSet()) { it in selected } else emptySet()

    /** The names of the tables of [defs] that "Select all" checks: the ones with a usable match key (see [SyncChoices.matchKeys]). */
    public fun checkable(defs: List<TableDef>): Set<String> =
        defs.filterTo(ArrayList()) { SyncChoices.matchKeys(it).isNotEmpty() }.mapTo(LinkedHashSet()) { it.name }

    /** The entry of [options] to preset: the first of [preferred] that is listed, else the first option, else null. */
    public fun preset(options: List<String>, vararg preferred: String?): String? =
        preferred.firstOrNull { it != null && it in options } ?: options.firstOrNull()

    /** The target database to preset: the database of the target URL, else the [source] database, else the first entry. */
    public fun presetTargetDatabase(options: List<String>, urlDatabase: String?, source: String?): String? =
        preset(options, urlDatabase, source)

    /**
     * The target schema to preset among [schemas]. PostgreSQL: as [presetSchema] with the [source] schema. MySQL (a schema is
     * a database): the database of the target URL, else the [source] schema, else the first entry.
     */
    public fun presetTargetSchema(engine: Engine, schemas: List<String>, urlDatabase: String?, source: String?): String? = when (engine) {
        Engine.POSTGRESQL -> presetSchema(engine, schemas, source)
        Engine.MYSQL -> preset(schemas, urlDatabase, source)
    }

    /**
     * The schema to preset among [schemas]. PostgreSQL: the [wanted] one, else `public`, else the first. MySQL (a schema
     * is a database): the [wanted] one, else the first, never `public`.
     */
    public fun presetSchema(engine: Engine, schemas: List<String>, wanted: String?): String? = when (engine) {
        Engine.POSTGRESQL -> preset(schemas, wanted, "public")
        Engine.MYSQL -> preset(schemas, wanted)
    }

    /**
     * The database or schema names the dialog lists. [fromModel] are the objects DataGrip shows under the data
     * source; when it holds none (never introspected) the list holds [fallback] (the database of the data source URL), if any.
     * The names the server holds ([server], read only when [showAll] is set) are added after them, without duplicates.
     */
    public fun listed(fromModel: List<String>, fallback: String?, showAll: Boolean, server: () -> List<String>): List<String> {
        val base = fromModel.distinct().ifEmpty { listOfNotNull(fallback) }
        return if (showAll) (base + server()).distinct() else base
    }

    /** The names DataGrip shows, else the ones the server holds ([server] is read only when the model has none). */
    public fun modelOrServer(fromModel: List<String>, server: () -> List<String>): List<String> =
        fromModel.distinct().ifEmpty { server().distinct() }

    /**
     * The database named in a JDBC [url] (`jdbc:postgresql://host:5432/app?x=y` gives `app`), or null when the URL names none
     * or is not of that shape. The name is taken as written: it is not percent-decoded.
     */
    public fun urlDatabase(url: String?): String? =
        url?.let { URL_DATABASE.find(it)?.groupValues?.get(1) }?.takeIf { it.isNotBlank() }

    private val URL_DATABASE = Regex("^jdbc:[A-Za-z0-9:]+://[^/?;]*/([^/?;#]+)")

    /** A data source offered as target. */
    public data class TargetOption(public val id: String, public val name: String, public val readOnly: Boolean)

    /** The targets in the order shown: by name (case-insensitive), then by id. */
    public fun orderTargets(options: List<TargetOption>): List<TargetOption> =
        options.sortedWith(compareBy<TargetOption> { it.name.lowercase() }.thenBy { it.id })

    private val URL_HOSTS = Regex("^jdbc:[A-Za-z0-9:]+://([^/?;]*)")

    /**
     * The physical server a JDBC [url] names, as a key: the host list (see [DirectAccessPolicy.hostKey]) and the ports, the
     * default port of [engine] where the URL gives none. Null when the URL names no host. Two data sources with the same key
     * reach the same server.
     */
    public fun serverKey(engine: Engine, url: String?): String? {
        val authority = url?.let { URL_HOSTS.find(it)?.groupValues?.get(1) }?.substringAfterLast('@') ?: return null
        val defaultPort = when (engine) {
            Engine.POSTGRESQL -> "5432"
            Engine.MYSQL -> "3306"
        }
        val entries = authority.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (entries.isEmpty()) return null
        val hosts = ArrayList<String>()
        val ports = ArrayList<String>()
        for (entry in entries) {
            val close = entry.lastIndexOf(']')
            val colon = entry.lastIndexOf(':')
            if (colon > close) {
                hosts += entry.substring(0, colon)
                ports += entry.substring(colon + 1).ifEmpty { defaultPort }
            } else {
                hosts += entry
                ports += defaultPort
            }
        }
        return DirectAccessPolicy.hostKey(hosts) + ":" + ports.sorted().joinToString(",")
    }

    /**
     * Where one side of the sync is. [schema] is null while none is chosen. [server] is the key of the physical server (see
     * [serverKey]), or null when unknown.
     */
    public data class Endpoint(
        public val dataSourceId: String,
        public val database: String?,
        public val schema: String?,
        public val server: String? = null,
    )

    /** What stops the dialog from being confirmed. */
    public enum class Problem { NO_SOURCE_SCHEMA, NO_TABLE, NO_TARGET, TARGET_READ_ONLY, NO_TARGET_SCHEMA, SAME_TARGET, NO_OPERATION, NO_KEY }

    /** @property detail the names the [problem] is about (the read-only target, the keyless tables), when it has any. */
    public data class Blocked(public val problem: Problem, public val detail: String? = null)

    /** The message key of each [Problem], so that every problem has its own text. */
    public fun messageKey(problem: Problem): String = when (problem) {
        Problem.NO_SOURCE_SCHEMA -> "dialog.sync.error.no.source.schema"
        Problem.NO_TABLE -> "dialog.sync.error.no.table"
        Problem.NO_TARGET -> "dialog.sync.error.no.target"
        Problem.TARGET_READ_ONLY -> "dialog.sync.error.read.only.target"
        Problem.NO_TARGET_SCHEMA -> "dialog.sync.error.no.schema"
        Problem.SAME_TARGET -> "dialog.sync.error.same.target"
        Problem.NO_OPERATION -> "dialog.sync.error.no.operation"
        Problem.NO_KEY -> "error.sync.table.no.key"
    }

    /**
     * The first reason the dialog cannot be confirmed, or null. [target] is null while none is chosen; [checked] are the
     * tables the user ticked; a ticked table needs a usable match key (see [SyncChoices.matchKeys]).
     */
    public fun blocked(
        engine: Engine,
        source: Endpoint,
        target: Endpoint?,
        targetName: String?,
        targetReadOnly: Boolean,
        checked: List<TableDef>,
        operationCount: Int,
    ): Blocked? = blockedAll(engine, source, target, targetName, targetReadOnly, checked, operationCount).firstOrNull()

    /**
     * Every reason the dialog cannot be confirmed, in the order [blocked] checks them. A reason that depends on an
     * earlier missing choice (the same target without a target schema) is left out.
     */
    public fun blockedAll(
        engine: Engine,
        source: Endpoint,
        target: Endpoint?,
        targetName: String?,
        targetReadOnly: Boolean,
        checked: List<TableDef>,
        operationCount: Int,
    ): List<Blocked> = buildList {
        val sourceSchema = source.schema
        if (sourceSchema == null) add(Blocked(Problem.NO_SOURCE_SCHEMA))
        if (checked.isEmpty()) add(Blocked(Problem.NO_TABLE))
        if (target == null) {
            add(Blocked(Problem.NO_TARGET))
        } else {
            if (targetReadOnly) add(Blocked(Problem.TARGET_READ_ONLY, targetName))
            val targetSchema = target.schema
            if (targetSchema == null) {
                add(Blocked(Problem.NO_TARGET_SCHEMA))
            } else if (sourceSchema != null && (
                    SyncChoices.sameTarget(
                        engine, source.dataSourceId, source.database, sourceSchema, target.dataSourceId, target.database, targetSchema,
                    ) || sameServerTarget(engine, source, sourceSchema, target, targetSchema)
                    )
            ) {
                add(Blocked(Problem.SAME_TARGET))
            }
        }
        if (operationCount == 0) add(Blocked(Problem.NO_OPERATION))
        val keyless = checked.filter { SyncChoices.matchKeys(it).isEmpty() }
        if (keyless.isNotEmpty()) add(Blocked(Problem.NO_KEY, keyless.joinToString(", ") { it.name }))
    }

    /** True when two data sources reach the same server and [target] names the same database and schema as [source]. */
    private fun sameServerTarget(engine: Engine, source: Endpoint, sourceSchema: String, target: Endpoint, targetSchema: String): Boolean {
        if (source.server == null || source.server != target.server || sourceSchema != targetSchema) return false
        return engine == Engine.MYSQL || (target.database ?: source.database) == source.database
    }
}
