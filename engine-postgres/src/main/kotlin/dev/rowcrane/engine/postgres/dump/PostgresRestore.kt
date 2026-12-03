package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpCancelledException
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpProgress
import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.OrphanForeignKey
import dev.rowcrane.engine.core.dump.OrphanOutcome
import dev.rowcrane.engine.core.dump.RestoreAbortedException
import dev.rowcrane.engine.core.dump.RestoreBackupMismatchException
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.core.dump.RestoreBlocker
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreCommitUncertainException
import dev.rowcrane.engine.core.dump.RestoreException
import dev.rowcrane.engine.core.dump.RestoreFormatException
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.core.dump.ReplaceForeignKey
import dev.rowcrane.engine.core.dump.ReplacePlan
import dev.rowcrane.engine.core.dump.ReplacedTable
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreResult
import dev.rowcrane.engine.core.dump.RestoreStatementException
import dev.rowcrane.engine.postgres.PostgresCopy
import dev.rowcrane.engine.postgres.PostgresIdentifiers
import dev.rowcrane.engine.postgres.PostgresIntrospector
import org.postgresql.copy.CopyManager
import org.postgresql.core.BaseConnection
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock

/**
 * Restores a Rowcrane PostgreSQL dump into a new database, into an empty database, or over the same tables of an
 * existing database (replace mode, after a verified backup), in one transaction, through the driver and not through
 * `psql`. The file is read once by [PostgresDumpReader.inventory] before anything runs and
 * every statement is checked again when it runs.
 */
public object PostgresRestore {

    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val MAX_DATABASE_NAME_BYTES = 63
    private const val PG_CATALOG = "pg_catalog"
    private const val PUBLIC_SCHEMA = "public"
    private const val FOREIGN_KEY_VIOLATION = "23503"
    private const val FOREIGN_KEY_SAVEPOINT = "rowcrane_fk"

    /** Settings the restore transaction pins (`set_config(..., true)`); the same values as the SET lines of the dump. */
    private val TRANSACTION_PINS = listOf(
        "search_path" to "",
        "DateStyle" to "ISO",
        "IntervalStyle" to "postgres",
        "statement_timeout" to "0",
        "lock_timeout" to "10s",
        "idle_in_transaction_session_timeout" to "0",
        "standard_conforming_strings" to "on",
        "check_function_bodies" to "off",
    )

    /**
     * Every reason [inventory] cannot be restored in [mode], all checks run and all blockers returned. For
     * [RestoreMode.NEW_DATABASE] [connection] is a connection to any database of the server and [newDatabase] the
     * name to create; for [RestoreMode.EMPTY_DATABASE] it is a connection to the target, and a read-only one is a
     * [BlockerKind.TARGET_READ_ONLY] blocker. For [RestoreMode.REPLACE_TABLES] [connection] is a connection to the
     * target and the result is [replacePlan]'s blockers.
     *
     * @throws IllegalArgumentException for a new database without a name, or, in replace mode, when [connection] has
     *   auto-commit off.
     */
    public fun precheck(
        connection: Connection,
        mode: RestoreMode,
        inventory: PostgresDumpInventory,
        newDatabase: String? = null,
    ): List<RestoreBlocker> {
        if (mode == RestoreMode.REPLACE_TABLES) return replacePlan(connection, inventory).blockers
        require(mode != RestoreMode.NEW_DATABASE || newDatabase != null) { "A new database needs a name" }
        val blockers = ArrayList<RestoreBlocker>()
        fun block(kind: BlockerKind, names: List<String> = emptyList()) {
            blockers.add(RestoreBlocker(kind, names))
        }
        if (inventory.header.ownersAndGrants) block(BlockerKind.OWNERS_AND_GRANTS_NOT_SUPPORTED)
        if (inventory.header.content == DumpContent.DATA) block(BlockerKind.CONTENT_NOT_RESTORABLE_IN_MODE, listOf(DumpContent.DATA.name))

        blockers.addAll(environmentBlockers(connection, inventory))

        if (mode == RestoreMode.NEW_DATABASE) {
            val name = newDatabase!!
            if (invalidDatabaseName(name)) {
                block(BlockerKind.INVALID_DATABASE_NAME, listOf(name))
            } else if (strings(connection, "SELECT datname FROM pg_database WHERE datname = ANY (?::text[])", listOf(name)).isNotEmpty()) {
                block(BlockerKind.DATABASE_EXISTS, listOf(name))
            }
        } else {
            if (connection.isReadOnly) block(BlockerKind.TARGET_READ_ONLY)
            val existing = strings(connection, "SELECT nspname FROM pg_namespace WHERE nspname = ANY (?::text[])", inventory.schemas)
            if (existing.isNotEmpty()) block(BlockerKind.SCHEMA_EXISTS, existing.sorted())
            val present = objectsPresent(connection, inventory.usedSchemas.toList())
            if (present.isNotEmpty()) block(BlockerKind.OBJECTS_PRESENT, present)
            val elsewhere = extensionsInOtherSchema(connection, inventory)
            if (elsewhere.isNotEmpty()) block(BlockerKind.EXTENSION_IN_OTHER_SCHEMA, elsewhere)
        }
        if (inventory.outsideForeignKeys.isNotEmpty()) block(BlockerKind.OUTSIDE_FOREIGN_KEY, inventory.outsideForeignKeys.map { outsideName(it) })
        return blockers
    }

    /** The checks every mode shares: extension availability and schema, and the client encoding. */
    private fun environmentBlockers(connection: Connection, inventory: PostgresDumpInventory): List<RestoreBlocker> {
        val blockers = ArrayList<RestoreBlocker>()
        val wanted = inventory.extensions.map { it.name }
        val available = strings(connection, "SELECT name FROM pg_available_extensions WHERE name = ANY (?::text[])", wanted).toSet()
        val unavailable = wanted.filter { it !in available }
        if (unavailable.isNotEmpty()) blockers.add(RestoreBlocker(BlockerKind.EXTENSION_UNAVAILABLE, unavailable))
        val notAllowed = inventory.extensions.filter { it.schema == PG_CATALOG && it.name in available && !fixedInCatalog(connection, it.name) }
        if (notAllowed.isNotEmpty()) blockers.add(RestoreBlocker(BlockerKind.EXTENSION_SCHEMA_NOT_ALLOWED, notAllowed.map { it.name }))

        val encoding = scalar(connection, "SELECT current_setting('client_encoding')")
        if (!"UTF8".equals(encoding, ignoreCase = true)) blockers.add(RestoreBlocker(BlockerKind.CLIENT_ENCODING_NOT_UTF8, emptyList()))
        return blockers
    }

    /** `schema.table.name -> schema.table` of an outside foreign key. */
    private fun outsideName(key: ForeignKeyInfo): String =
        "${key.table.schema}.${key.table.name}.${key.name} -> ${key.referenced.schema}.${key.referenced.name}"

    // ---- replace plan ----

    /**
     * What replace mode would do with [inventory] on the database [connection] is connected to, and every blocker that
     * stops it, from read-only queries (nothing is changed). The replaced set is the dump's tables that exist in the
     * target as ordinary tables (a data-only dump: the tables of its `COPY` blocks, a missing one is a
     * [BlockerKind.REPLACE_TABLE_MISSING] blocker); [ReplacePlan.created] are the tables of a dump with structure that do
     * not exist. [ReplacePlan.foreignKeys] holds every foreign key of the target with a replaced table on either side:
     * with structure a key is added again when exactly one side is replaced, in a data-only dump always.
     *
     * Blockers, all collected: the common checks, [BlockerKind.TARGET_READ_ONLY], [BlockerKind.NAME_TAKEN] (a dump view,
     * sequence or index whose name a relation uses that the drop does not remove; a view over a view is also
     * [BlockerKind.VIEW_EXISTS] and a sequence over a sequence also [BlockerKind.SEQUENCE_EXISTS]),
     * [BlockerKind.DEPENDENT_OBJECTS] (`pg_describe_object` of what depends on a replaced table apart from its own
     * parts and its foreign keys, and of the defaults of kept tables that use a sequence a replaced table owns),
     * [BlockerKind.BACKUP_NOT_POSSIBLE] (the dump census of the target, when something is replaced),
     * [BlockerKind.OUTSIDE_FOREIGN_KEY] (the referenced table is missing from the target or created by the dump) and, for
     * a data-only dump, [BlockerKind.SEQUENCE_OUTSIDE_RESTORE] (the sequence, or for the identity form the table that
     * owns it). Dependent objects are never dropped implicitly: the restore uses the restricting form of the drop.
     *
     * The row count of a table is the server's estimate (`exact = false`) unless [exactCounts] is true: then a table
     * whose estimate is negative or below 100,000 is counted exactly, within a time limit of 5 seconds per table and
     * 10 seconds for all the counts of one plan; a count that fails (time limit, lock wait, permission) and every table
     * left when the total limit is spent keep the estimate with `exact = false`.
     *
     * With [lockWaitSeconds] above 0 (the check shown to the user) no query of the plan waits longer than that for a
     * lock held by another session: the backup census, which reads column defaults with functions that lock the
     * table, gives [BlockerKind.TABLES_IN_USE] instead of waiting. The session's `lock_timeout` is put back afterwards.
     *
     * @throws IllegalArgumentException when [connection] has auto-commit off; no query ran.
     */
    public fun replacePlan(
        connection: Connection,
        inventory: PostgresDumpInventory,
        exactCounts: Boolean = false,
        lockWaitSeconds: Int = 0,
    ): ReplacePlan = replacePlanWithLimits(connection, inventory, exactCounts, COUNT_TIMEOUT_SECONDS, lockWaitSeconds)

    /** The time a lock may be waited for by the check shown to the user, in seconds. */
    public const val CHECK_LOCK_WAIT_SECONDS: Int = 5

    /**
     * [replacePlan] with the time limit of one exact count, in seconds, chosen by the caller (tests lower it), and the
     * longest lock wait ([lockWaitSeconds], 0 for no limit).
     */
    internal fun replacePlanWithLimits(
        connection: Connection,
        inventory: PostgresDumpInventory,
        exactCounts: Boolean,
        countTimeoutSeconds: Int,
        lockWaitSeconds: Int = 0,
    ): ReplacePlan {
        require(connection.autoCommit) { "The connection must have auto-commit on" }
        if (lockWaitSeconds <= 0) return planReplace(connection, inventory, exactCounts, countTimeoutSeconds, false)
        val previous = setting(connection, "lock_timeout")
        setSetting(connection, "lock_timeout", "${lockWaitSeconds}s")
        try {
            return planReplace(connection, inventory, exactCounts, countTimeoutSeconds, true)
        } finally {
            setSetting(connection, "lock_timeout", previous)
        }
    }

    private fun setting(connection: Connection, name: String): String =
        connection.prepareStatement("SELECT current_setting(?)").use { s ->
            s.setString(1, name)
            s.executeQuery().use { rs -> rs.next(); rs.getString(1) }
        }

    private fun setSetting(connection: Connection, name: String, value: String) {
        connection.prepareStatement("SELECT set_config(?, ?, false)").use { s ->
            s.setString(1, name)
            s.setString(2, value)
            s.executeQuery().use { }
        }
    }

    /** True when [failure] or one of its causes is a lock wait that ran out (`55P03`). */
    private fun lockNotAvailable(failure: Throwable): Boolean {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            if (current is SQLException && current.sqlState == PostgresRestoreErrors.LOCK_NOT_AVAILABLE) return true
            current = current.cause
        }
        return false
    }

    private fun planReplace(
        connection: Connection,
        inventory: PostgresDumpInventory,
        exactCounts: Boolean,
        countTimeoutSeconds: Int,
        lockLimited: Boolean,
    ): ReplacePlan {
        val dataOnly = inventory.header.content == DumpContent.DATA
        val blockers = ArrayList<RestoreBlocker>()
        fun block(kind: BlockerKind, names: List<String> = emptyList()) {
            blockers.add(RestoreBlocker(kind, names))
        }
        if (inventory.header.ownersAndGrants) block(BlockerKind.OWNERS_AND_GRANTS_NOT_SUPPORTED)
        blockers.addAll(environmentBlockers(connection, inventory))
        if (connection.isReadOnly) block(BlockerKind.TARGET_READ_ONLY)
        val elsewhere = extensionsInOtherSchema(connection, inventory)
        if (elsewhere.isNotEmpty()) block(BlockerKind.EXTENSION_IN_OTHER_SCHEMA, elsewhere)

        // The replaced set.
        val wanted = if (dataOnly) inventory.copies.map { it.table }.distinct() else inventory.tables
        val existing = ordinaryTables(connection, wanted)
        // One limit for all the counts: several locked tables never add up their waits.
        val countsEnd = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(countTimeoutSeconds * COUNT_TOTAL_FACTOR)
        val replaced = wanted.filter { it in existing }.map { table ->
            val estimate = existing.getValue(table)
            val left = countSecondsLeft(countsEnd, countTimeoutSeconds)
            val counted = if (exactCounts && estimate < EXACT_COUNT_BELOW && left > 0) countRows(connection, table, left) else null
            if (counted != null) ReplacedTable(table, counted, exact = true) else ReplacedTable(table, estimate)
        }
        val replacedRefs = replaced.map { it.table }.toSet()
        val created = if (dataOnly) emptyList() else wanted.filter { it !in existing }
        if (dataOnly) {
            val missing = wanted.filter { it !in existing }
            if (missing.isNotEmpty()) block(BlockerKind.REPLACE_TABLE_MISSING, missing.map { displayName(it) })
        }
        val rep = listOf(replacedRefs.map { it.schema.orEmpty() }, replacedRefs.map { it.name })

        // Foreign keys of the target with a replaced table on either side.
        val foreignKeys = query(connection, FOREIGN_KEYS_SQL, rep) { rs ->
            val table = TableRef(rs.getString(2), rs.getString(3))
            val referenced = TableRef(rs.getString(4), rs.getString(5))
            val added = dataOnly || ((table in replacedRefs) != (referenced in replacedRefs))
            ReplaceForeignKey(rs.getString(1), table, referenced, added)
        }

        // Names the dump creates that the drop does not free.
        // A dump table that is not replaced must not land on a name the target uses for another kind of relation.
        val relations = created.map { it to 'r' } + inventory.views.map { it to 'v' } + inventory.sequences.map { it to 'S' } +
            inventory.indexes.map { it to 'i' }
        val found = HashMap<TableRef, Relation>()
        query(
            connection,
            RELATIONS_SQL,
            rep + listOf(relations.map { it.first.schema.orEmpty() }, relations.map { it.first.name }),
        ) { rs -> TableRef(rs.getString(1), rs.getString(2)) to Relation(rs.getString(3)[0], rs.getBoolean(4), rs.getBoolean(5)) }
            .forEach { (ref, relation) -> found[ref] = relation }
        val taken = ArrayList<String>()
        val viewExists = ArrayList<String>()
        val sequenceExists = ArrayList<String>()
        for ((ref, kind) in relations) {
            val relation = found[ref] ?: continue
            if (relation.replaced || relation.owned) continue
            taken.add(displayName(ref))
            if (kind == 'v' && relation.kind == 'v') viewExists.add(displayName(ref))
            if (kind == 'S' && relation.kind == 'S') sequenceExists.add(displayName(ref))
        }
        if (taken.isNotEmpty()) block(BlockerKind.NAME_TAKEN, taken)
        if (viewExists.isNotEmpty()) block(BlockerKind.VIEW_EXISTS, viewExists)
        if (sequenceExists.isNotEmpty()) block(BlockerKind.SEQUENCE_EXISTS, sequenceExists)

        val dependents = (query(connection, DEPENDENTS_SQL, rep) { it.getString(1) } + query(connection, KEPT_DEFAULTS_SQL, rep) { it.getString(1) })
            .distinct()
            .sorted()
        if (dependents.isNotEmpty()) block(BlockerKind.DEPENDENT_OBJECTS, dependents)

        if (replaced.isNotEmpty()) {
            val census = try {
                census(connection)
            } catch (failure: Exception) {
                if (!lockLimited || !lockNotAvailable(failure)) throw failure
                block(BlockerKind.TABLES_IN_USE)
                emptyList()
            }
            if (census.isNotEmpty()) block(BlockerKind.BACKUP_NOT_POSSIBLE, census)
        }

        if (inventory.outsideForeignKeys.isNotEmpty()) {
            val referenced = inventory.outsideForeignKeys.map { it.referenced }.distinct()
            val inTarget = existingTables(connection, referenced)
            val unrestorable = inventory.outsideForeignKeys.filter { it.referenced !in inTarget || it.referenced in inventory.tables }
            if (unrestorable.isNotEmpty()) block(BlockerKind.OUTSIDE_FOREIGN_KEY, unrestorable.map { outsideName(it) })
        }

        if (dataOnly) {
            val named = inventory.sequenceValues.mapNotNull { it.sequence }.distinct()
            val usable = query(connection, RESTORABLE_SEQUENCES_SQL, rep + listOf(named.map { it.schema.orEmpty() }, named.map { it.name })) {
                TableRef(it.getString(1), it.getString(2))
            }.toSet()
            val outside = inventory.sequenceValues.mapNotNull { value ->
                val sequence = value.sequence
                val owner = value.ownerTable
                when {
                    sequence != null && sequence !in usable -> sequence
                    owner != null && owner !in replacedRefs -> owner
                    else -> null
                }
            }.distinct()
            if (outside.isNotEmpty()) block(BlockerKind.SEQUENCE_OUTSIDE_RESTORE, outside.map { displayName(it) })
        }
        return ReplacePlan(replaced, created, foreignKeys, blockers)
    }

    /** What a relation of the target is, relative to the replaced tables. */
    private class Relation(val kind: Char, val replaced: Boolean, val owned: Boolean)

    private fun displayName(ref: TableRef): String = (ref.schema?.let { "$it." } ?: "") + ref.name

    /**
     * The exact number of rows of [table], or null when the count fails (time limit of [timeoutSeconds], lock wait,
     * permission). Without auto-commit the count runs in a savepoint, rolled back after a failure so that the
     * transaction stays usable, and released after a success.
     */
    internal fun countRows(connection: Connection, table: TableRef, timeoutSeconds: Int): Long? {
        var savepoint: java.sql.Savepoint? = null
        try {
            if (!connection.autoCommit) savepoint = connection.setSavepoint()
            val rows = connection.createStatement().use { statement ->
                statement.queryTimeout = timeoutSeconds
                statement.executeQuery("SELECT count(*) FROM ${PostgresIdentifiers.qualified(table)}").use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
            savepoint?.let { connection.releaseSavepoint(it) }
            return rows
        } catch (_: SQLException) {
            savepoint?.let {
                try {
                    connection.rollback(it)
                } catch (_: SQLException) {
                    // The estimate is used either way.
                }
            }
            return null
        }
    }

    /** The ordinary tables among [tables] with the row estimate of the server (negative when it never analysed one). */
    private fun ordinaryTables(connection: Connection, tables: List<TableRef>): Map<TableRef, Long> =
        query(connection, ORDINARY_TABLES_SQL, listOf(tables.map { it.schema.orEmpty() }, tables.map { it.name })) {
            TableRef(it.getString(1), it.getString(2)) to it.getLong(3)
        }.toMap()

    /** The ordinary and partitioned tables among [tables]. */
    private fun existingTables(connection: Connection, tables: List<TableRef>): Set<TableRef> =
        query(connection, EXISTING_TABLES_SQL, listOf(tables.map { it.schema.orEmpty() }, tables.map { it.name })) {
            TableRef(it.getString(1), it.getString(2))
        }.toSet()

    /** The dump census of the whole target: what a backup of the replaced tables could not reproduce. */
    private fun census(connection: Connection): List<String> {
        val target = Target(
            id = "rowcrane-restore",
            displayName = connection.catalog.orEmpty(),
            engine = Engine.POSTGRESQL,
            safety = SafetyMetadata(readOnly = true),
            database = connection.catalog.orEmpty(),
        )
        // Never closed: closing the session closes the caller's connection.
        val session = JdbcDbSession(target, connection)
        val model = PostgresDumpCatalog.withoutExtensionMembers(session, PostgresIntrospector(session).introspect())
        return PostgresDumpCatalog.census(session, model)
    }

    /** Runs [sql], whose parameters are all `text[]`, and maps every row with [read]. */
    private fun <T> query(connection: Connection, sql: String, arrays: List<List<String>>, read: (ResultSet) -> T): List<T> =
        connection.prepareStatement(sql).use { statement ->
            arrays.forEachIndexed { index, values -> statement.setArray(index + 1, connection.createArrayOf("text", values.toTypedArray())) }
            statement.executeQuery().use { rs ->
                val out = ArrayList<T>()
                while (rs.next()) out.add(read(rs))
                out
            }
        }

    /** The replaced tables of the target: two `text[]` parameters, the schemas and the names, in that order. */
    private const val REPLACED_CTE = """
        rep AS (
            SELECT c.oid, c.reltype
              FROM pg_class c
              JOIN pg_namespace n ON n.oid = c.relnamespace
              JOIN unnest(?::text[], ?::text[]) AS w(s, t) ON n.nspname = w.s AND c.relname = w.t
             WHERE c.relkind = 'r'
        )"""

    private const val ORDINARY_TABLES_SQL = """
        SELECT n.nspname, c.relname, c.reltuples::bigint
          FROM pg_class c
          JOIN pg_namespace n ON n.oid = c.relnamespace
          JOIN unnest(?::text[], ?::text[]) AS w(s, t) ON n.nspname = w.s AND c.relname = w.t
         WHERE c.relkind = 'r'"""

    private const val EXISTING_TABLES_SQL = """
        SELECT n.nspname, c.relname
          FROM pg_class c
          JOIN pg_namespace n ON n.oid = c.relnamespace
          JOIN unnest(?::text[], ?::text[]) AS w(s, t) ON n.nspname = w.s AND c.relname = w.t
         WHERE c.relkind IN ('r', 'p')"""

    private const val FOREIGN_KEYS_SQL = """
        WITH $REPLACED_CTE
        SELECT con.conname, n1.nspname, c1.relname, n2.nspname, c2.relname
          FROM pg_constraint con
          JOIN pg_class c1 ON c1.oid = con.conrelid
          JOIN pg_namespace n1 ON n1.oid = c1.relnamespace
          JOIN pg_class c2 ON c2.oid = con.confrelid
          JOIN pg_namespace n2 ON n2.oid = c2.relnamespace
         WHERE con.contype = 'f'
           AND (con.conrelid IN (SELECT oid FROM rep) OR con.confrelid IN (SELECT oid FROM rep))
         ORDER BY n1.nspname, c1.relname, con.conname"""

    private const val RELATIONS_SQL = """
        WITH $REPLACED_CTE
        SELECT w.s, w.t, c.relkind::text,
               c.oid IN (SELECT oid FROM rep),
               EXISTS (SELECT 1 FROM pg_index i WHERE i.indexrelid = c.oid AND i.indrelid IN (SELECT oid FROM rep))
               OR EXISTS (
                   SELECT 1 FROM pg_depend d
                    WHERE d.classid = 'pg_class'::regclass AND d.objid = c.oid
                      AND d.refclassid = 'pg_class'::regclass AND d.refobjid IN (SELECT oid FROM rep)
                      AND d.deptype IN ('a', 'i'))
          FROM unnest(?::text[], ?::text[]) AS w(s, t)
          JOIN pg_namespace ns ON ns.nspname = w.s
          JOIN pg_class c ON c.relnamespace = ns.oid AND c.relname = w.t"""

    /**
     * Normal dependents of a replaced table or of its row type, except its own parts (constraints, indexes, defaults,
     * the sequences it owns, its row type) and the foreign keys that point at it.
     */
    private const val DEPENDENTS_SQL = """
        WITH $REPLACED_CTE,
        owned AS (
            SELECT d.objid
              FROM pg_depend d
             WHERE d.classid = 'pg_class'::regclass AND d.refclassid = 'pg_class'::regclass
               AND d.refobjid IN (SELECT oid FROM rep) AND d.deptype IN ('a', 'i')
        ),
        targets AS (
            SELECT oid, 'pg_class'::regclass AS cls FROM rep
            UNION ALL
            SELECT reltype, 'pg_type'::regclass FROM rep
        )
        SELECT DISTINCT pg_describe_object(d.classid, d.objid, d.objsubid)
          FROM pg_depend d
          JOIN targets t ON d.refclassid = t.cls AND d.refobjid = t.oid
         WHERE d.deptype = 'n'
           AND NOT (d.classid = 'pg_constraint'::regclass AND EXISTS (
                SELECT 1 FROM pg_constraint k
                 WHERE k.oid = d.objid
                   AND (k.conrelid IN (SELECT oid FROM rep) OR (k.contype = 'f' AND k.confrelid IN (SELECT oid FROM rep)))))
           AND NOT (d.classid = 'pg_class'::regclass AND EXISTS (
                SELECT 1 FROM pg_index i WHERE i.indexrelid = d.objid AND i.indrelid IN (SELECT oid FROM rep)))
           AND NOT (d.classid = 'pg_class'::regclass AND d.objid IN (SELECT objid FROM owned))
           AND NOT (d.classid = 'pg_attrdef'::regclass AND EXISTS (
                SELECT 1 FROM pg_attrdef a WHERE a.oid = d.objid AND a.adrelid IN (SELECT oid FROM rep)))
           AND NOT (d.classid = 'pg_type'::regclass AND d.objid IN (SELECT reltype FROM rep))"""

    /** Defaults of kept tables that use a sequence a replaced table owns: dropping the table would drop the sequence. */
    private const val KEPT_DEFAULTS_SQL = """
        WITH $REPLACED_CTE,
        owned AS (
            SELECT d.objid
              FROM pg_depend d
             WHERE d.classid = 'pg_class'::regclass AND d.refclassid = 'pg_class'::regclass
               AND d.refobjid IN (SELECT oid FROM rep) AND d.deptype IN ('a', 'i')
        )
        SELECT DISTINCT pg_describe_object('pg_attrdef'::regclass, a.oid, 0)
          FROM pg_attrdef a
          JOIN pg_depend d ON d.classid = 'pg_attrdef'::regclass AND d.objid = a.oid
                          AND d.refclassid = 'pg_class'::regclass AND d.deptype = 'n'
         WHERE a.adrelid NOT IN (SELECT oid FROM rep)
           AND d.refobjid IN (SELECT objid FROM owned)"""

    /** The sequences among the parameters that a replaced table owns or that a default of a replaced table uses. */
    private const val RESTORABLE_SEQUENCES_SQL = """
        WITH $REPLACED_CTE
        SELECT w.s, w.t
          FROM unnest(?::text[], ?::text[]) AS w(s, t)
          JOIN pg_namespace ns ON ns.nspname = w.s
          JOIN pg_class q ON q.relnamespace = ns.oid AND q.relname = w.t AND q.relkind = 'S'
         WHERE EXISTS (
                SELECT 1 FROM pg_depend d
                 WHERE d.classid = 'pg_class'::regclass AND d.objid = q.oid
                   AND d.refclassid = 'pg_class'::regclass AND d.refobjid IN (SELECT oid FROM rep)
                   AND d.deptype IN ('a', 'i'))
            OR EXISTS (
                SELECT 1 FROM pg_depend d
                  JOIN pg_attrdef a ON a.oid = d.objid
                 WHERE d.classid = 'pg_attrdef'::regclass AND d.refclassid = 'pg_class'::regclass
                   AND d.refobjid = q.oid AND a.adrelid IN (SELECT oid FROM rep))"""

    /**
     * Restores [source] into the database [connection] is connected to, which must be empty (see [precheck]), in one
     * transaction. The connection belongs to the caller, must have auto-commit on and no open transaction; its
     * auto-commit and isolation are restored at the end and its read-only flag is never changed (a read-only connection
     * is a blocker). A foreign key that existing rows violate is added `NOT VALID`; after the last statement [decider]
     * is asked once what to do with every such key.
     *
     * @throws IllegalArgumentException when [connection] has auto-commit off; no query ran.
     * @throws RestoreBlockedException when [precheck] finds a blocker; nothing ran.
     * @throws RestoreException when the restore failed or was cancelled; everything was rolled back.
     */
    public fun intoEmptyDatabase(
        connection: Connection,
        source: Path,
        inventory: PostgresDumpInventory,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
    ): RestoreResult {
        require(connection.autoCommit) { "The connection must have auto-commit on" }
        progress.phase("checks")
        val blockers = precheck(connection, RestoreMode.EMPTY_DATABASE, inventory)
        if (blockers.isNotEmpty()) throw RestoreBlockedException(blockers)
        return restore(connection, connection.catalog, source, inventory, progress, cancel, decider, clock)
    }

    /**
     * Creates the database [name] (`TEMPLATE template0 ENCODING 'UTF8'`) through [server], opens it with [open], restores
     * [source] into it and closes the opened connection. When the restore fails or is cancelled the database is
     * dropped; when the drop fails its error is suppressed on the thrown exception and `leftOverDatabase` is [name].
     * An error of the final close of the opened connection is thrown as it is and the database is kept: the restore
     * had committed. Foreign keys that existing rows violate go to [decider] once, after the last statement.
     *
     * [server] and the connection [open] returns must have auto-commit on, and the opened connection must not be
     * read-only; the second and third are checked right after [open], before any statement, and the new database is
     * dropped when they do not hold.
     *
     * @throws IllegalArgumentException when [server] has auto-commit off (no query ran), or the opened connection has.
     * @throws RestoreBlockedException when [precheck] finds a blocker, when the database already exists, or when the
     *   opened connection is read-only ([BlockerKind.TARGET_READ_ONLY]); a database created by the call is dropped.
     * @throws RestoreException when the restore failed or was cancelled.
     */
    public fun intoNewDatabase(
        server: Connection,
        name: String,
        open: (String) -> Connection,
        source: Path,
        inventory: PostgresDumpInventory,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
    ): RestoreResult {
        require(server.autoCommit) { "The connection must have auto-commit on" }
        progress.phase("checks")
        val blockers = precheck(server, RestoreMode.NEW_DATABASE, inventory, name)
        if (blockers.isNotEmpty()) throw RestoreBlockedException(blockers)
        checkCancelled(cancel)
        try {
            withAutoCommit(server) {
                server.createStatement().use { it.execute("CREATE DATABASE ${PostgresIdentifiers.quote(name)} TEMPLATE template0 ENCODING 'UTF8'") }
            }
        } catch (failure: SQLException) {
            throw PostgresRestoreErrors.createDatabaseFailure(name, failure)
        }
        val opened = try {
            open(name)
        } catch (failure: Throwable) {
            throw dropAfterFailure(server, name, failure)
        }
        val result = try {
            require(opened.autoCommit) { "The connection must have auto-commit on" }
            if (opened.isReadOnly) throw RestoreBlockedException(listOf(RestoreBlocker(BlockerKind.TARGET_READ_ONLY, emptyList())))
            restore(opened, name, source, inventory, progress, cancel, decider, clock)
        } catch (failure: Throwable) {
            try {
                opened.close()
            } catch (closeError: Throwable) {
                failure.addSuppressed(closeError)
            }
            throw dropAfterFailure(server, name, failure)
        }
        opened.close()
        return result
    }

    /**
     * Replaces the dump's tables in the database [connection] is connected to (replace mode). In order: [replacePlan]
     * (any blocker is a [RestoreBlockedException]); when something is replaced, a backup dump of the replaced tables
     * into the new file [backup], read to the end and holding one `COPY` block per replaced table; then, in one
     * transaction, an exclusive lock on the replaced tables and on the kept tables that share a foreign key with them,
     * a check that each replaced table has as many rows as its backup block, the saved foreign keys dropped, the
     * replaced tables dropped (a data-only dump: truncated) with the restricting form and never implicitly together
     * with other objects, the statements of the dump, the saved keys added again through the orphan rule and one
     * [decider] call for every orphan. A choice the key does not allow is a [RestoreAbortedException].
     *
     * Everything after the backup is one transaction: a failure or a cancel rolls it back and the target is as it
     * was. From the moment the backup file exists, every [RestoreException] thrown carries it in
     * [RestoreException.backup]. The connection belongs to the caller and must have auto-commit on.
     *
     * @throws IllegalArgumentException when [connection] has auto-commit off; no query ran.
     * @throws java.nio.file.FileAlreadyExistsException when [backup] exists; nothing was changed.
     * @throws RestoreBlockedException when the plan has a blocker, or the backup does not hold every replaced table.
     * @throws RestoreBackupMismatchException when a replaced table and its backup block differ in rows under the lock.
     * @throws RestoreException when the restore failed or was cancelled; everything was rolled back.
     */
    public fun replaceTables(
        connection: Connection,
        database: String,
        source: Path,
        inventory: PostgresDumpInventory,
        backup: Path,
        producer: String,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
    ): RestoreResult {
        require(connection.autoCommit) { "The connection must have auto-commit on" }
        progress.phase("checks")
        val plan = replacePlan(connection, inventory)
        if (plan.blockers.isNotEmpty()) throw RestoreBlockedException(plan.blockers)
        checkCancelled(cancel)
        val dataOnly = inventory.header.content == DumpContent.DATA
        val replaced = plan.replaced.map { it.table }
        if (replaced.isEmpty()) {
            progress.phase("lock")
            return restore(connection, database, source, inventory, progress, cancel, decider, clock, ReplaceContext(plan, emptyMap(), dataOnly), null)
        }

        progress.phase("backup")
        try {
            val options = DumpOptions(DumpContent.STRUCTURE_AND_DATA, replaced.toSet(), emptySet(), keepForeignKeysToUnselected = true)
            PostgresDump.dump(connection, database, options, backup, NO_DUMP_PROGRESS, cancel, clock, producer)
        } catch (_: DumpCancelledException) {
            throw RestoreCancelledException()
        } catch (failure: java.nio.file.FileAlreadyExistsException) {
            // The caller named a file that exists: left alone, nothing changed.
            throw failure
        } catch (failure: Exception) {
            // The dump deleted its partial file; the target is untouched. No backup path: there is no usable backup.
            throw backupFailure(backup, failure)
        }
        try {
            val backupRows = verifiedBackup(backup, replaced)
            progress.phase("lock")
            return restore(connection, database, source, inventory, progress, cancel, decider, clock, ReplaceContext(plan, backupRows, dataOnly), backup)
        } catch (failure: RestoreException) {
            failure.backup = backup
            throw failure
        }
    }

    /**
     * A backup that could not be written (database error, disk, an object the census now refuses). For SQLState
     * classes 22 and 23 neither the server message nor the driver exception is kept, as for the other errors.
     */
    private fun backupFailure(backup: Path, failure: Exception): RestoreException {
        if (failure is RestoreException) return failure
        val sqlState = (failure as? SQLException)?.sqlState
        val hidden = sqlState != null && (sqlState.startsWith("22") || sqlState.startsWith("23"))
        val exception = RestoreStatementException(0, "BACKUP", backup.fileName?.toString(), sqlState, if (hidden) null else failure.message)
        if (!hidden) exception.initCause(failure)
        return exception
    }

    /** Reads the backup file to the end and returns the row count of the one `COPY` block of each of [replaced]. */
    private fun verifiedBackup(backup: Path, replaced: List<TableRef>): Map<TableRef, Long> {
        val copies = PostgresDumpReader.inventory(backup).copies
        val rows = HashMap<TableRef, Long>()
        val missing = ArrayList<TableRef>()
        for (table in replaced) {
            val blocks = copies.filter { it.table == table }
            if (blocks.size == 1) rows[table] = blocks.single().rows else missing.add(table)
        }
        if (missing.isNotEmpty()) {
            throw RestoreBlockedException(listOf(RestoreBlocker(BlockerKind.BACKUP_NOT_POSSIBLE, missing.map { displayName(it) })))
        }
        return rows
    }

    private val NO_DUMP_PROGRESS = object : DumpProgress {
        override fun phase(name: String) {}
        override fun table(name: String, index: Int, total: Int) {}
        override fun rows(count: Long) {}
        override fun bytes(count: Long) {}
    }

    // ---- the restore ----

    /**
     * The shared restore transaction. With [replace] it first locks, checks the backup counts and drops the saved keys
     * and the replaced tables, skips the `CREATE SCHEMA` of a schema that exists, and after the file adds the saved
     * keys again; [backup] is then the file reported in the result.
     */
    private fun restore(
        connection: Connection,
        database: String,
        source: Path,
        inventory: PostgresDumpInventory,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
        replace: ReplaceContext? = null,
        backup: Path? = null,
    ): RestoreResult {
        val started = clock.millis()
        val savedAutoCommit = connection.autoCommit
        val savedIsolation = connection.transactionIsolation
        val watcher = CancelWatcher(connection, cancel, "rowcrane-restore-cancel")
        try {
            connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
            connection.autoCommit = false
            for ((setting, value) in TRANSACTION_PINS) {
                connection.prepareStatement("SELECT set_config(?, ?, true)").use { statement ->
                    statement.setString(1, setting)
                    statement.setString(2, value)
                    statement.execute()
                }
            }
            watcher.start()
            val run = Run(
                connection, watcher, progress, cancel, inventory.copies.size,
                skipExistingSchemas = replace != null,
                outsideAllowed = if (replace != null) inventory.outsideForeignKeys.toSet() else emptySet(),
            )
            val saved = if (replace != null) run.prepareReplace(replace) else emptyList()
            progress.phase(PHASE_STRUCTURE)
            PostgresDumpReader.read(
                source,
                inventory,
                onStatement = { run.statement(it) },
                onCopy = { statement, stream -> run.copy(statement, stream) },
                onRead = { read, total -> progress.read(read, total) },
            )
            checkCancelled(cancel)
            if (replace != null) run.addSavedForeignKeys(saved, replace)
            val orphans = run.resolveOrphans(decider)
            checkCancelled(cancel)
            try {
                connection.commit()
            } catch (_: SQLException) {
                // The error is not attached: a deferred constraint error names the offending value.
                throw RestoreCommitUncertainException()
            }
            return RestoreResult(
                database, run.statements, run.tables, run.rows, orphans, backup, clock.millis() - started,
                tablesWithData = run.tablesWithData,
            )
        } catch (failure: Throwable) {
            try {
                connection.rollback()
            } catch (_: SQLException) {
                // The failure that is thrown is the one that matters; a dead connection has nothing to roll back.
            }
            throw failure
        } finally {
            watcher.stop()
            val steps = listOf<() -> Unit>(
                { connection.autoCommit = savedAutoCommit },
                { connection.transactionIsolation = savedIsolation },
            )
            for (step in steps) {
                try {
                    step()
                } catch (_: SQLException) {
                    // The outcome of the restore is reported; a connection that cannot be restored fails for its owner.
                }
            }
        }
    }

    /** The state of one restore while the reader hands over statements. */
    private class Run(
        private val connection: Connection,
        private val watcher: CancelWatcher,
        private val progress: RestoreProgress,
        private val cancel: CancelToken,
        private val totalTables: Int,
        private val skipExistingSchemas: Boolean = false,
        private val outsideAllowed: Set<ForeignKeyInfo> = emptySet(),
    ) {
        var statements = 0
        private val createdTables = HashSet<TableRef>()
        private val skippedSchemas = HashSet<String>()
        var tables = 0
        /** The tables whose data block held at least one row. */
        var tablesWithData = 0
        var rows = 0L
        private var phase = 0
        private val pending = ArrayList<PendingOrphan>()

        fun statement(statement: DumpStatement) {
            checkCancelled(cancel)
            // The reader checked the SET lines; the pins hold the same values.
            if (statement.kind == StatementKind.SET) return
            if (skipExistingSchemas && statement.kind == StatementKind.CREATE_SCHEMA && schemaExists(statement.schema!!)) {
                skippedSchemas.add(statement.schema)
                return
            }
            // Replace mode keeps the comment of a schema that existed before the restore.
            if (skipExistingSchemas && statement.kind == StatementKind.COMMENT && statement.commentOn == CommentTarget.SCHEMA &&
                (statement.targetSchema == PUBLIC_SCHEMA || statement.targetSchema in skippedSchemas)
            ) {
                return
            }
            // Checked here too, not only in the inventory: a key towards a table this run did not create is restored only
            // when the mode allows outside keys and the inventory the caller checked lists exactly that key.
            if (statement.kind == StatementKind.ADD_FOREIGN_KEY && statement.referenced !in createdTables &&
                ForeignKeyInfo(statement.constraint!!, statement.table!!, statement.referenced!!) !in outsideAllowed
            ) {
                throw RestoreFormatException(statement.line, FormatReason.REFERENCE_OUTSIDE_DUMP, statement.text)
            }
            enter(statement.kind)
            progress.statement(statement.kind.name, PostgresRestoreErrors.objectName(statement))
            try {
                if (statement.kind == StatementKind.ADD_FOREIGN_KEY) {
                    addForeignKey(statement.text, statement.table!!, statement.referenced!!, statement.constraint!!, statement.line, ALL_CHOICES)
                } else {
                    execute(statement.text)
                }
            } catch (failure: SQLException) {
                throw PostgresRestoreErrors.statementFailure(statement, failure, cancel.cancelled)
            }
            if (statement.kind == StatementKind.CREATE_TABLE) createdTables.add(statement.table!!)
            statements++
        }

        private fun execute(sql: String): Long =
            connection.createStatement().use { jdbc ->
                jdbc.setEscapeProcessing(false)
                // `execute`, not `executeUpdate`: a `SELECT setval(...)` of the dump returns a result set.
                watcher.running { if (jdbc.execute(sql)) 0L else jdbc.largeUpdateCount }
            }

        /**
         * Adds a foreign key inside a savepoint. When existing rows violate it (23503) the key is added again `NOT VALID`,
         * its orphan rows are counted and the key is recorded for [resolveOrphans]. The server detail of the violation
         * names values and is never read.
         */
        private fun addForeignKey(
            text: String,
            table: TableRef,
            referenced: TableRef,
            name: String,
            line: Long,
            allowedChoices: Set<OrphanChoice>,
        ) {
            execute("SAVEPOINT $FOREIGN_KEY_SAVEPOINT")
            try {
                execute(text)
            } catch (failure: SQLException) {
                if (failure.sqlState != FOREIGN_KEY_VIOLATION) throw failure
                execute("ROLLBACK TO SAVEPOINT $FOREIGN_KEY_SAVEPOINT")
                // A new line, not a blank: the statement may end in a line comment.
                execute(text + "\nNOT VALID")
                pending.add(pendingOrphan(table, referenced, name, line, allowedChoices))
            }
            execute("RELEASE SAVEPOINT $FOREIGN_KEY_SAVEPOINT")
        }

        /** Reads the key just added `NOT VALID` from `pg_constraint` and counts its orphan rows. */
        private fun pendingOrphan(table: TableRef, referenced: TableRef, name: String, line: Long, allowedChoices: Set<OrphanChoice>): PendingOrphan {
            val sql = """
                SELECT con.confmatchtype::text,
                       (SELECT array_agg(a.attname::text ORDER BY k.ord)
                          FROM unnest(con.conkey) WITH ORDINALITY AS k(attnum, ord)
                          JOIN pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = k.attnum),
                       (SELECT array_agg(a.attname::text ORDER BY k.ord)
                          FROM unnest(con.confkey) WITH ORDINALITY AS k(attnum, ord)
                          JOIN pg_attribute a ON a.attrelid = con.confrelid AND a.attnum = k.attnum),
                       (SELECT array_agg(n.nspname::text ORDER BY k.ord)
                          FROM unnest(con.conpfeqop) WITH ORDINALITY AS k(oid, ord)
                          JOIN pg_catalog.pg_operator o ON o.oid = k.oid
                          JOIN pg_catalog.pg_namespace n ON n.oid = o.oprnamespace),
                       (SELECT array_agg(o.oprname::text ORDER BY k.ord)
                          FROM unnest(con.conpfeqop) WITH ORDINALITY AS k(oid, ord)
                          JOIN pg_catalog.pg_operator o ON o.oid = k.oid)
                  FROM pg_constraint con
                  JOIN pg_class c ON c.oid = con.conrelid
                  JOIN pg_namespace n ON n.oid = c.relnamespace
                 WHERE n.nspname = ? AND c.relname = ? AND con.conname = ? AND con.contype = 'f'
            """.trimIndent()
            var matchType = ' '
            var columns = emptyList<String>()
            var referencedColumns = emptyList<String>()
            var operators = emptyList<OrphanQueries.Operator>()
            connection.prepareStatement(sql).use { query ->
                query.setString(1, table.schema)
                query.setString(2, table.name)
                query.setString(3, name)
                watcher.running {
                    query.executeQuery().use { rs ->
                        check(rs.next()) { "The foreign key just added is not in the catalog" }
                        matchType = rs.getString(1)[0]
                        columns = (rs.getArray(2).array as Array<*>).map { it as String }
                        referencedColumns = (rs.getArray(3).array as Array<*>).map { it as String }
                        val schemas = (rs.getArray(4).array as Array<*>).map { it as String }
                        val names = (rs.getArray(5).array as Array<*>).map { it as String }
                        operators = schemas.indices.map { OrphanQueries.Operator(schemas[it], names[it]) }
                    }
                }
            }
            var orphanRows = 0L
            connection.createStatement().use { count ->
                watcher.running {
                    count.executeQuery(OrphanQueries.count(table, referenced, columns, referencedColumns, operators, matchType)).use { rs ->
                        rs.next()
                        orphanRows = rs.getLong(1)
                    }
                }
            }
            return PendingOrphan(OrphanForeignKey(name, table, referenced, orphanRows, allowedChoices), line, columns, referencedColumns, operators, matchType)
        }

        /**
         * Asks [decider] once about every foreign key recorded as an orphan and applies the choices. `ABORT`, a choice the
         * key does not allow, or a key the decider gave no choice for, aborts the whole restore before any choice is applied.
         */
        fun resolveOrphans(decider: OrphanDecider): List<OrphanOutcome> {
            if (pending.isEmpty()) return emptyList()
            val choices = decider.decide(pending.map { it.key })
            if (pending.any { choices[it.key].let { choice -> choice == null || choice == OrphanChoice.ABORT || choice !in it.key.allowedChoices } }) throw RestoreAbortedException()
            return pending.map { orphan ->
                checkCancelled(cancel)
                val choice = choices.getValue(orphan.key)
                OrphanOutcome(orphan.key, choice, apply(orphan, choice))
            }
        }

        /** Applies [choice] to [orphan] and returns the number of rows it deleted. */
        private fun apply(orphan: PendingOrphan, choice: OrphanChoice): Long {
            val key = orphan.key
            val table = PostgresIdentifiers.qualified(key.table)
            val constraint = PostgresIdentifiers.quote(key.name)
            val objectName = (key.table.schema?.let { "$it." } ?: "") + key.table.name
            var kind = "DELETE_ORPHAN_ROWS"
            try {
                return when (choice) {
                    OrphanChoice.DELETE_ROWS -> {
                        val deleted = execute(
                            OrphanQueries.delete(key.table, key.referenced, orphan.columns, orphan.referencedColumns, orphan.operators, orphan.matchType),
                        )
                        kind = "VALIDATE_FOREIGN_KEY"
                        execute("ALTER TABLE $table VALIDATE CONSTRAINT $constraint")
                        deleted
                    }
                    OrphanChoice.SKIP_FOREIGN_KEY -> {
                        kind = "DROP_FOREIGN_KEY"
                        execute("ALTER TABLE $table DROP CONSTRAINT $constraint")
                        0L
                    }
                    OrphanChoice.NOT_VALID, OrphanChoice.ABORT -> 0L
                }
            } catch (failure: SQLException) {
                throw PostgresRestoreErrors.orphanFailure(orphan.line, kind, objectName, listOf(key.table), failure, cancel.cancelled)
            }
        }

        private fun schemaExists(schema: String): Boolean =
            connection.prepareStatement("SELECT 1 FROM pg_namespace WHERE nspname = ?").use { query ->
                query.setString(1, schema)
                query.executeQuery().use { it.next() }
            }

        /**
         * Runs the steps of replace mode that come before the dump's statements: lock, backup row counts, dropping the
         * saved foreign keys and dropping (or, for a data-only dump, truncating) the replaced tables. Returns the saved
         * keys. A failure of the server is mapped like a failed statement; only the restricting form is ever used.
         */
        fun prepareReplace(replace: ReplaceContext): List<SavedKey> {
            val replaced = replace.plan.replaced.map { it.table }
            if (replaced.isEmpty()) return emptyList()
            val kept = replace.plan.foreignKeys.flatMap { listOf(it.table, it.referenced) }.filter { it !in replaced }
            val locked = (replaced + kept).distinct().sortedWith(compareBy({ it.schema.orEmpty() }, { it.name }))
            step("LOCK_TABLE", null, locked) {
                execute("LOCK TABLE ${locked.joinToString(", ") { PostgresIdentifiers.qualified(it) }} IN ACCESS EXCLUSIVE MODE")
            }
            for (table in replaced) {
                checkCancelled(cancel)
                val backupRows = replace.backupRows.getValue(table)
                val targetRows = step("COUNT_ROWS", displayName(table), listOf(table)) {
                    connection.createStatement().use { count ->
                        watcher.running { count.executeQuery("SELECT count(*) FROM ${PostgresIdentifiers.qualified(table)}").use { rs -> rs.next(); rs.getLong(1) } }
                    }
                }
                if (targetRows != backupRows) throw RestoreBackupMismatchException(table, backupRows, targetRows)
            }
            val saved = replace.plan.foreignKeys.mapNotNull { key ->
                checkCancelled(cancel)
                step("SAVE_FOREIGN_KEY", key.name, listOf(key.table)) { saveForeignKey(key) }
            }
            for (key in saved) {
                checkCancelled(cancel)
                step("DROP_FOREIGN_KEY", key.key.name, listOf(key.key.table)) {
                    execute("ALTER TABLE ${PostgresIdentifiers.qualified(key.key.table)} DROP CONSTRAINT ${PostgresIdentifiers.quote(key.key.name)}")
                }
            }
            checkCancelled(cancel)
            val list = replaced.joinToString(", ") { PostgresIdentifiers.qualified(it) }
            val names = replaced.joinToString(", ") { displayName(it) }
            if (replace.dataOnly) {
                step("TRUNCATE_TABLE", names, replaced) { execute("TRUNCATE TABLE $list RESTRICT") }
            } else {
                step("DROP_TABLE", names, replaced) { execute("DROP TABLE $list RESTRICT") }
            }
            return saved
        }

        /** The definition and validity of [key] as the server has them now, or null when the key is gone. */
        private fun saveForeignKey(key: ReplaceForeignKey): SavedKey? =
            connection.prepareStatement(
                """
                SELECT pg_get_constraintdef(con.oid), con.convalidated
                  FROM pg_constraint con
                  JOIN pg_class c ON c.oid = con.conrelid
                  JOIN pg_namespace n ON n.oid = c.relnamespace
                 WHERE n.nspname = ? AND c.relname = ? AND con.conname = ? AND con.contype = 'f'
                """.trimIndent(),
            ).use { query ->
                query.setString(1, key.table.schema)
                query.setString(2, key.table.name)
                query.setString(3, key.name)
                watcher.running {
                    query.executeQuery().use { rs ->
                        if (rs.next()) SavedKey(key, rs.getString(1), rs.getBoolean(2)) else null
                    }
                }
            }

        private fun keyExists(table: TableRef, name: String): Boolean =
            connection.prepareStatement(
                """
                SELECT 1
                  FROM pg_constraint con
                  JOIN pg_class c ON c.oid = con.conrelid
                  JOIN pg_namespace n ON n.oid = c.relnamespace
                 WHERE n.nspname = ? AND c.relname = ? AND con.conname = ? AND con.contype = 'f'
                """.trimIndent(),
            ).use { query ->
                query.setString(1, table.schema)
                query.setString(2, table.name)
                query.setString(3, name)
                watcher.running { query.executeQuery().use { it.next() } }
            }

        /**
         * Adds each saved key that is to be added again and has no key of its name on its table. A key that was valid
         * goes through the orphan rule; a key that was `NOT VALID` is added as it was, without an orphan check. When the
         * referencing table is not restored by the dump the key may not delete rows.
         */
        fun addSavedForeignKeys(saved: List<SavedKey>, replace: ReplaceContext) {
            val replaced = replace.plan.replaced.map { it.table }.toSet()
            for (saving in saved.filter { it.key.addedAgain }) {
                checkCancelled(cancel)
                val table = saving.key.table
                val name = saving.key.name
                if (step("CHECK_FOREIGN_KEY", name, listOf(table)) { keyExists(table, name) }) continue
                progress.statement(StatementKind.ADD_FOREIGN_KEY.name, "${displayName(table)}.$name")
                val text = "ALTER TABLE ${PostgresIdentifiers.qualified(table)} ADD CONSTRAINT ${PostgresIdentifiers.quote(name)} ${saving.definition}"
                val allowed = if (table in replaced) ALL_CHOICES else ALL_CHOICES - OrphanChoice.DELETE_ROWS
                step("ADD_FOREIGN_KEY", name, listOf(table)) {
                    if (saving.validated) addForeignKey(text, table, saving.key.referenced, name, 0, allowed) else execute(text)
                }
                statements++
            }
        }

        /** Runs [action]; a failure of the server becomes the exception of a failed step on [objectName]. */
        private fun <T> step(kind: String, objectName: String?, tables: List<TableRef>, action: () -> T): T =
            try {
                action()
            } catch (failure: SQLException) {
                throw PostgresRestoreErrors.stepFailure(kind, objectName, tables, failure, cancel.cancelled)
            }

        fun copy(statement: DumpStatement, data: InputStream) {
            checkCancelled(cancel)
            val table = statement.table!!
            val name = "${table.schema}.${table.name}"
            enter(statement.kind)
            progress.statement(statement.kind.name, name)
            progress.table(name, tables + 1, totalTables)
            val sql = "COPY ${PostgresCopy.target(table, statement.columns)} FROM STDIN"
            val copied = try {
                watcher.running {
                    CopyManager(connection.unwrap(BaseConnection::class.java)).copyIn(sql, CancellableStream(data, cancel), COPY_BUFFER_BYTES)
                }
            } catch (_: CancelledStream) {
                throw RestoreCancelledException()
            } catch (failure: SQLException) {
                throw PostgresRestoreErrors.copyFailure(table, statement.columns, statement.line, failure, cancel.cancelled)
            }
            progress.rows(copied)
            statements++
            tables++
            if (copied > 0) tablesWithData++
            rows += copied
        }

        /** Announces the phase of [kind] when it is later than the current one; phases only move forward. */
        private fun enter(kind: StatementKind) {
            val next = when (kind) {
                StatementKind.COPY, StatementKind.SET_SEQUENCE_VALUE -> 1
                StatementKind.CREATE_INDEX, StatementKind.ADD_FOREIGN_KEY, StatementKind.CREATE_VIEW, StatementKind.COMMENT -> 2
                else -> 0
            }
            if (next > phase) {
                phase = next
                progress.phase(if (next == 1) PHASE_DATA else PHASE_CONSTRAINTS)
            }
        }
    }

    /** What replace mode carries into the shared transaction: the plan, the row count of each backup block, the content. */
    private class ReplaceContext(val plan: ReplacePlan, val backupRows: Map<TableRef, Long>, val dataOnly: Boolean)

    /** A foreign key of the target as it was before the replace: its definition text and whether it was validated. */
    private class SavedKey(val key: ReplaceForeignKey, val definition: String, val validated: Boolean)

    private val ALL_CHOICES: Set<OrphanChoice> = OrphanChoice.entries.toSet()

    /** A foreign key added `NOT VALID`: its line in the file, its column lists in key order and its match type code. */
    private class PendingOrphan(
        val key: OrphanForeignKey,
        val line: Long,
        val columns: List<String>,
        val referencedColumns: List<String>,
        val operators: List<OrphanQueries.Operator>,
        val matchType: Char,
    )

    /** The `IOException` of [CancellableStream]: the user cancelled while the driver was reading the data. */
    private class CancelledStream : IOException("Restore cancelled")

    /** Passes the data of a `COPY` block through, and fails as soon as [cancel] is cancelled. */
    private class CancellableStream(private val delegate: InputStream, private val cancel: CancelToken) : InputStream() {
        private val single = ByteArray(1)

        override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (cancel.cancelled) throw CancelledStream()
            return delegate.read(b, off, len)
        }
    }

    /** A table whose estimate is below this (or negative: never analysed) is counted exactly when the caller asks for it. */
    private const val EXACT_COUNT_BELOW = 100_000L

    /** The time limit of one exact count in [replacePlan]. */
    internal const val COUNT_TIMEOUT_SECONDS = 5

    /** All the exact counts of one plan share a limit of this many single limits. */
    internal const val COUNT_TOTAL_FACTOR = 2L

    /** Whole seconds left before [end] (a `System.nanoTime` value), at most [perCount]; 0 when the limit is spent. */
    internal fun countSecondsLeft(end: Long, perCount: Int): Int {
        val left = end - System.nanoTime()
        if (left <= 0) return 0
        val seconds = (left + 999_999_999L) / 1_000_000_000L
        return minOf(seconds, perCount.toLong()).toInt()
    }

    private const val PHASE_STRUCTURE = "structure"
    private const val PHASE_DATA = "data"
    private const val PHASE_CONSTRAINTS = "constraints"

    private fun checkCancelled(cancel: CancelToken) {
        if (cancel.cancelled) throw RestoreCancelledException()
    }

    // ---- new database ----

    private fun <T> withAutoCommit(connection: Connection, action: () -> T): T {
        val saved = connection.autoCommit
        connection.autoCommit = true
        try {
            return action()
        } finally {
            try {
                connection.autoCommit = saved
            } catch (_: SQLException) {
                // The error of the action, if any, is the one reported.
            }
        }
    }

    /**
     * Drops the database the restore created, without `FORCE`: a session of someone else on it stops the drop. The
     * server itself waits a few seconds for a session that is just ending. A drop that fails is suppressed on [failure]
     * and the database is named in `leftOverDatabase`. A [failure] that is not a [RestoreException] is then wrapped (see
     * [PostgresRestoreErrors.newDatabaseFailure]) so that it can carry `leftOverDatabase`.
     *
     * A [failure] that is an [Error] is returned as it is (never wrapped), the drop's own failure suppressed on it.
     *
     * @return the exception to throw: [failure], or its wrapper.
     */
    private fun dropAfterFailure(server: Connection, name: String, failure: Throwable): Throwable {
        try {
            withAutoCommit(server) { server.createStatement().use { it.execute("DROP DATABASE ${PostgresIdentifiers.quote(name)}") } }
            return failure
        } catch (dropError: Exception) {
            if (failure is Error) {
                failure.addSuppressed(dropError)
                return failure
            }
            val thrown = failure as? RestoreException ?: PostgresRestoreErrors.newDatabaseFailure(name, failure)
            thrown.leftOverDatabase = name
            thrown.addSuppressed(dropError)
            return thrown
        }
    }

    /** Blank, longer than 63 bytes of UTF-8, or with a control character. */
    private fun invalidDatabaseName(name: String): Boolean =
        name.isBlank() || name.toByteArray(Charsets.UTF_8).size > MAX_DATABASE_NAME_BYTES || name.any { Character.isISOControl(it) }

    // ---- precheck queries ----

    private fun scalar(connection: Connection, sql: String): String? =
        connection.createStatement().use { it.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null } }

    /** The first column of [sql], which has one `?::text[]` parameter filled with [values]. */
    private fun strings(connection: Connection, sql: String, values: List<String>): List<String> =
        connection.prepareStatement(sql).use { statement ->
            statement.setArray(1, connection.createArrayOf("text", values.toTypedArray()))
            statement.executeQuery().use { rs ->
                val out = ArrayList<String>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }

    /** True when the control file of the default version of [extension] puts it in `pg_catalog` itself. */
    private fun fixedInCatalog(connection: Connection, extension: String): Boolean =
        connection.prepareStatement(
            "SELECT v.schema FROM pg_available_extension_versions v " +
                "JOIN pg_available_extensions a ON a.name = v.name AND a.default_version = v.version WHERE v.name = ?",
        ).use { statement ->
            statement.setString(1, extension)
            statement.executeQuery().use { rs -> rs.next() && rs.getString(1) == PG_CATALOG }
        }

    /** `kind schema.name` of the objects in [schemas] that no extension owns. `pg_catalog` is never in [schemas]. */
    private fun objectsPresent(connection: Connection, schemas: List<String>): List<String> {
        if (schemas.isEmpty()) return emptyList()
        val sql = """
            WITH ns AS (SELECT oid, nspname FROM pg_namespace WHERE nspname = ANY (?::text[]))
            SELECT kind, schema_name, object_name FROM (
                SELECT CASE c.relkind WHEN 'r' THEN 'table' WHEN 'p' THEN 'table' WHEN 'v' THEN 'view'
                           WHEN 'm' THEN 'materialized view' WHEN 'S' THEN 'sequence' WHEN 'f' THEN 'foreign table'
                           ELSE 'composite type' END AS kind,
                       ns.nspname AS schema_name, c.relname AS object_name, 'pg_class'::regclass AS catalog, c.oid AS object_oid
                  FROM pg_class c JOIN ns ON ns.oid = c.relnamespace
                 WHERE c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f', 'c')
                UNION ALL
                SELECT 'routine', ns.nspname, p.proname, 'pg_proc'::regclass, p.oid
                  FROM pg_proc p JOIN ns ON ns.oid = p.pronamespace
                UNION ALL
                SELECT CASE t.typtype WHEN 'e' THEN 'enum' WHEN 'd' THEN 'domain' WHEN 'r' THEN 'range' ELSE 'multirange' END,
                       ns.nspname, t.typname, 'pg_type'::regclass, t.oid
                  FROM pg_type t JOIN ns ON ns.oid = t.typnamespace
                 WHERE t.typtype IN ('e', 'd', 'r', 'm')
            ) objects
            WHERE NOT EXISTS (
                SELECT 1 FROM pg_depend d
                 WHERE d.classid = objects.catalog AND d.objid = objects.object_oid AND d.deptype = 'e'
            )
            ORDER BY schema_name, object_name, kind
        """.trimIndent()
        return connection.prepareStatement(sql).use { statement ->
            statement.setArray(1, connection.createArrayOf("text", schemas.toTypedArray()))
            statement.executeQuery().use { rs ->
                val out = ArrayList<String>()
                while (rs.next()) out.add(rs.getString(1) + " " + rs.getString(2) + "." + rs.getString(3))
                out
            }
        }
    }

    /** The extensions the dump installs that are already installed in a schema other than the dump's. */
    private fun extensionsInOtherSchema(connection: Connection, inventory: PostgresDumpInventory): List<String> {
        if (inventory.extensions.isEmpty()) return emptyList()
        val installed = HashMap<String, String>()
        connection.prepareStatement(
            "SELECT e.extname, n.nspname FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace " +
                "WHERE e.extname = ANY (?::text[])",
        ).use { statement ->
            statement.setArray(1, connection.createArrayOf("text", inventory.extensions.map { it.name }.toTypedArray()))
            statement.executeQuery().use { rs -> while (rs.next()) installed[rs.getString(1)] = rs.getString(2) }
        }
        return inventory.extensions.filter { installed[it.name]?.let { schema -> schema != it.schema } == true }.map { it.name }
    }
}
