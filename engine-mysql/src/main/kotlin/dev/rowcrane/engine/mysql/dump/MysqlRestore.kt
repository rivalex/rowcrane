package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.ReplaceForeignKey
import dev.rowcrane.engine.core.dump.ReplacePlan
import dev.rowcrane.engine.core.dump.ReplacedTable
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.core.dump.RestoreBlocker
import dev.rowcrane.engine.core.dump.RestoreException
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreResult
import dev.rowcrane.engine.core.dump.RestoreStatementException
import dev.rowcrane.engine.core.dump.RestoreWarning
import dev.rowcrane.engine.core.dump.RestoreWarningKind
import dev.rowcrane.engine.core.dump.RestoreSwapUncertainException
import dev.rowcrane.engine.mysql.MysqlIdentifiers
import dev.rowcrane.engine.mysql.MysqlIntrospector
import dev.rowcrane.engine.mysql.dump.MysqlRestoreChecks.query
import dev.rowcrane.engine.mysql.dump.MysqlRestoreChecks.scalar
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.time.Clock
import java.util.concurrent.TimeUnit

/**
 * Restore of a Rowcrane MySQL dump. This object holds the checks that run before anything changes; every comparison of
 * a name of the dump with a name of the target goes through [MysqlNames.matcher].
 */
public object MysqlRestore {

    /**
     * Every reason [inventory] cannot be restored in [mode], all checks run and all blockers returned. [connection] is a
     * connection to the server with auto-commit on, to any database; [database] is the name of the new database in
     * [RestoreMode.NEW_DATABASE] and the target otherwise. A read-only connection, or a server with `read_only` or
     * `super_read_only` on, is a [BlockerKind.TARGET_READ_ONLY] blocker.
     *
     * For every mode: [BlockerKind.COLLATION_UNAVAILABLE] (a collation the dump names that the server lacks; `utf8_<x>`
     * counts as present when the server lists `utf8mb3_<x>`),
     * [BlockerKind.STATEMENT_TOO_LARGE] (the largest statement plus 1 KiB exceeds `max_allowed_packet`). New database:
     * [BlockerKind.INVALID_DATABASE_NAME], [BlockerKind.DATABASE_EXISTS]. New and empty database:
     * [BlockerKind.CONTENT_NOT_RESTORABLE_IN_MODE] (a data-only dump, named `DATA`),
     * [BlockerKind.OUTSIDE_FOREIGN_KEY] for every foreign key towards a table the dump does not create. Empty database:
     * [BlockerKind.DATABASE_MISSING] (the target is not in `information_schema.SCHEMATA`),
     * [BlockerKind.OBJECTS_PRESENT] (tables and views of the target), [BlockerKind.ROUTINE_OR_EVENT_PRESENT]. Empty
     * database and replace: [BlockerKind.STAGING_NOT_POSSIBLE] (the account cannot create and drop the scratch
     * databases, or one of their names exists). Replace mode adds the blockers of [replacePlan].
     *
     * @throws IllegalArgumentException when [connection] has auto-commit off; no query ran.
     */
    public fun precheck(connection: Connection, mode: RestoreMode, inventory: MysqlDumpInventory, database: String): List<RestoreBlocker> =
        precheck(connection, mode, inventory, database, MysqlRestoreChecks.scratchNames())

    internal fun precheck(
        connection: Connection,
        mode: RestoreMode,
        inventory: MysqlDumpInventory,
        database: String,
        scratch: MysqlRestoreChecks.ScratchNames,
    ): List<RestoreBlocker> {
        require(connection.autoCommit) { "The connection must have auto-commit on" }
        if (mode == RestoreMode.REPLACE_TABLES) return planReplace(connection, inventory, database, false, 0, scratch).blockers
        val matcher = MysqlNames.matcher(connection)
        val blockers = ArrayList<RestoreBlocker>()
        if (MysqlRestoreChecks.readOnly(connection)) blockers.add(RestoreBlocker(BlockerKind.TARGET_READ_ONLY, emptyList()))
        if (inventory.header.content == DumpContent.DATA) {
            blockers.add(RestoreBlocker(BlockerKind.CONTENT_NOT_RESTORABLE_IN_MODE, listOf(DumpContent.DATA.name)))
        }
        val schemas = MysqlRestoreChecks.schemaNames(connection)
        if (mode == RestoreMode.NEW_DATABASE) {
            if (MysqlRestoreChecks.invalidDatabaseName(database)) {
                blockers.add(RestoreBlocker(BlockerKind.INVALID_DATABASE_NAME, listOf(database)))
            } else if (MysqlRestoreChecks.existingDatabase(schemas, database, matcher) != null) {
                blockers.add(RestoreBlocker(BlockerKind.DATABASE_EXISTS, listOf(database)))
            }
        }
        MysqlRestoreChecks.collationBlocker(connection, inventory)?.let { blockers.add(it) }
        MysqlRestoreChecks.statementBlocker(connection, inventory)?.let { blockers.add(it) }
        val outside = inventory.foreignKeys.filter { it.outside }
        if (outside.isNotEmpty()) blockers.add(RestoreBlocker(BlockerKind.OUTSIDE_FOREIGN_KEY, outside.map { outsideName(it) }))
        if (mode == RestoreMode.EMPTY_DATABASE) {
            val target = MysqlRestoreChecks.existingDatabase(schemas, database, matcher)
            if (target == null) {
                blockers.add(RestoreBlocker(BlockerKind.DATABASE_MISSING, listOf(database)))
            } else {
                val present = query(
                    connection,
                    "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME",
                    listOf(target),
                ) { it.getString(1) }
                if (present.isNotEmpty()) blockers.add(RestoreBlocker(BlockerKind.OBJECTS_PRESENT, present))
                val routines = query(
                    connection,
                    "SELECT ROUTINE_TYPE, ROUTINE_NAME FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = ? ORDER BY ROUTINE_TYPE, ROUTINE_NAME",
                    listOf(target),
                ) { it.getString(1).lowercase() + " " + it.getString(2) }
                val events = query(
                    connection,
                    "SELECT EVENT_NAME FROM information_schema.EVENTS WHERE EVENT_SCHEMA = ? ORDER BY EVENT_NAME",
                    listOf(target),
                ) { "event " + it.getString(1) }
                if (routines.isNotEmpty() || events.isNotEmpty()) blockers.add(RestoreBlocker(BlockerKind.ROUTINE_OR_EVENT_PRESENT, routines + events))
            }
            MysqlRestoreChecks.stagingBlocker(connection, schemas, listOf(scratch.stage), matcher)?.let { blockers.add(it) }
        }
        return blockers
    }

    /** `table.name -> referenced` of an outside foreign key. */
    private fun outsideName(key: MysqlForeignKeyInfo): String = "${key.table.name}.${key.name} -> ${key.referenced.name}"

    /**
     * What replace mode would do with [inventory] on the database [database], and every blocker that stops it, from
     * read-only queries (nothing is changed). [connection] is a connection to the server with auto-commit on.
     *
     * The replaced set is the dump's tables that exist in the target as base tables (a data-only dump: the tables of
     * its `INSERT` statements, and each must exist in the target, else [BlockerKind.REPLACE_TABLE_MISSING]);
     * [ReplacePlan.created] are the tables of a dump with structure that do not exist. [ReplacePlan.foreignKeys] holds
     * every foreign key of the target with a replaced table on either side; it is added again when exactly one side is
     * replaced and, for a data-only dump, always.
     *
     * Blockers, all collected: the checks of [precheck] that apply to replace mode, [BlockerKind.DATABASE_MISSING] (the
     * target is not in `information_schema.SCHEMATA`), [BlockerKind.REPLACE_NOT_SUPPORTED] (server older than 8.0.13,
     * named with its `VERSION()`), [BlockerKind.NAME_TAKEN] (a dump table or view whose name is a view of the target, or a
     * dump view whose name is a table), [BlockerKind.VIEW_EXISTS] (a dump view that exists), [BlockerKind.DEPENDENT_OBJECTS]
     * (views of the target that use a replaced table, from `VIEW_TABLE_USAGE`, and foreign keys of another database
     * that reference a replaced table, named `<database>.<table>.<key>`), [BlockerKind.BACKUP_NOT_POSSIBLE] (the census
     * of the target that a dump makes, [MysqlDumpCatalog.objectFindings] and [MysqlDumpCatalog.modelFindings], when
     * something is replaced), [BlockerKind.TRIGGER_PRESENT],
     * [BlockerKind.OUTSIDE_FOREIGN_KEY] (the referenced table is missing from the target or created by the dump) and
     * [BlockerKind.TABLES_IN_USE].
     *
     * The row count of a table is the estimate of the server unless [exactCounts] is true: then a table whose estimate
     * is below 100,000 rows is counted exactly, each count waiting at most 5 seconds and all counts together at most 10;
     * the other tables keep the estimate with `exact = false`. With [lockWaitSeconds] above 0 no query of the plan waits
     * longer than that for a metadata lock; an exact count that runs out of lock wait keeps the estimate and gives
     * [BlockerKind.TABLES_IN_USE]. The session's `lock_wait_timeout` is put back afterwards.
     *
     * @throws IllegalArgumentException when [connection] has auto-commit off; no query ran.
     */
    public fun replacePlan(
        connection: Connection,
        inventory: MysqlDumpInventory,
        database: String,
        exactCounts: Boolean = false,
        lockWaitSeconds: Int = 0,
    ): ReplacePlan = planReplace(connection, inventory, database, exactCounts, lockWaitSeconds, MysqlRestoreChecks.scratchNames())

    private class TargetTable(val name: String, val estimate: Long)

    internal fun planReplace(
        connection: Connection,
        inventory: MysqlDumpInventory,
        database: String,
        exactCounts: Boolean,
        lockWaitSeconds: Int,
        scratch: MysqlRestoreChecks.ScratchNames,
        countSeconds: Int = COUNT_SECONDS,
        countTotalSeconds: Int = COUNT_TOTAL_SECONDS,
    ): ReplacePlan {
        require(connection.autoCommit) { "The connection must have auto-commit on" }
        val previousWait = if (lockWaitSeconds > 0 || exactCounts) scalar(connection, "SELECT @@session.lock_wait_timeout") else null
        if (previousWait != null && lockWaitSeconds > 0) execute(connection, "SET SESSION lock_wait_timeout = $lockWaitSeconds")
        try {
            val counts = CountLimits(
                exact = exactCounts,
                lockWaitSeconds = lockWaitSeconds,
                wait = if (lockWaitSeconds > 0) lockWaitSeconds.toString() else previousWait,
                perCountSeconds = countSeconds,
                end = System.nanoTime() + TimeUnit.SECONDS.toNanos(countTotalSeconds.toLong()),
            )
            return planReplaceLimited(connection, inventory, database, counts, scratch)
        } finally {
            if (previousWait != null) execute(connection, "SET SESSION lock_wait_timeout = $previousWait")
        }
    }

    /**
     * The limits of the exact counts of one plan: [exact] says whether to count, [lockWaitSeconds] is the wait of the
     * whole plan (0 for none), [wait] the value of `lock_wait_timeout` to put back after a count, [perCountSeconds] the
     * longest one count waits and [end] the `System.nanoTime` value when all the counts together are out of time.
     */
    private class CountLimits(val exact: Boolean, val lockWaitSeconds: Int, val wait: String?, val perCountSeconds: Int, val end: Long) {
        /** Whole seconds the next count may wait: at most [perCountSeconds] and the plan's wait; 0 when the total is spent. */
        fun secondsLeft(): Int {
            val left = end - System.nanoTime()
            if (left <= 0) return 0
            val seconds = minOf((left + 999_999_999L) / 1_000_000_000L, perCountSeconds.toLong()).toInt()
            return if (lockWaitSeconds > 0) minOf(seconds, lockWaitSeconds) else seconds
        }
    }

    private fun planReplaceLimited(
        connection: Connection,
        inventory: MysqlDumpInventory,
        database: String,
        counts: CountLimits,
        scratch: MysqlRestoreChecks.ScratchNames,
    ): ReplacePlan {
        val matcher = MysqlNames.matcher(connection)
        val dataOnly = inventory.header.content == DumpContent.DATA
        val blockers = ArrayList<RestoreBlocker>()
        fun block(kind: BlockerKind, names: List<String> = emptyList()) {
            blockers.add(RestoreBlocker(kind, names))
        }
        if (MysqlRestoreChecks.readOnly(connection)) block(BlockerKind.TARGET_READ_ONLY)
        val version = MysqlRestoreChecks.serverVersion(connection)
        val supported = MysqlRestoreChecks.replaceSupported(version.raw)
        if (!supported) block(BlockerKind.REPLACE_NOT_SUPPORTED, listOf(version.raw))
        val schemas = MysqlRestoreChecks.schemaNames(connection)
        MysqlRestoreChecks.collationBlocker(connection, inventory)?.let { blockers.add(it) }
        MysqlRestoreChecks.statementBlocker(connection, inventory)?.let { blockers.add(it) }
        MysqlRestoreChecks.stagingBlocker(connection, schemas, listOf(scratch.stage, scratch.old), matcher)?.let { blockers.add(it) }

        val target = MysqlRestoreChecks.existingDatabase(schemas, database, matcher)
        val tables = ArrayList<TargetTable>()
        val views = ArrayList<String>()
        if (target == null) block(BlockerKind.DATABASE_MISSING, listOf(database)) else {
            for ((name, type, rows) in query(
                connection,
                "SELECT TABLE_NAME, TABLE_TYPE, TABLE_ROWS FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME",
                listOf(target),
            ) { Triple(it.getString(1), it.getString(2), it.getLong(3)) }) {
                if (type == "BASE TABLE") tables.add(TargetTable(name, rows)) else views.add(name)
            }
        }

        // The replaced set: the dump's tables that exist in the target as base tables.
        val wanted = if (dataOnly) inventory.rowsPerTable.keys.toList() else inventory.tables
        var inUse = false
        val replaced = ArrayList<ReplacedTable>()
        val missing = ArrayList<String>()
        val created = ArrayList<TableRef>()
        val taken = LinkedHashSet<String>()
        for (ref in wanted) {
            val existing = tables.firstOrNull { matcher(ref.name, it.name) }
            if (existing != null) {
                var rows = existing.estimate
                var exact = false
                val seconds = if (counts.exact && existing.estimate < EXACT_COUNT_BELOW) counts.secondsLeft() else 0
                if (seconds > 0) {
                    try {
                        rows = countRows(connection, target!!, existing.name, seconds, counts.wait)
                        exact = true
                    } catch (failure: SQLException) {
                        // A count that ran out of lock wait is a table in use; one that ran out of time keeps the estimate.
                        if (failure.errorCode == MysqlRestoreChecks.LOCK_WAIT_TIMEOUT) inUse = true
                        else if (failure.errorCode != MysqlRestoreChecks.QUERY_TIMEOUT && failure !is SQLTimeoutException) throw failure
                    }
                }
                replaced.add(ReplacedTable(ref, rows, exact))
            } else {
                if (dataOnly) missing.add(ref.name)
                else if (views.none { matcher(ref.name, it) }) created.add(ref)
            }
            if (views.any { matcher(ref.name, it) }) taken.add(ref.name)
        }
        if (missing.isNotEmpty()) block(BlockerKind.REPLACE_TABLE_MISSING, missing)
        val replacedRefs = replaced.map { it.table }
        fun isReplaced(targetName: String): Boolean = replacedRefs.any { matcher(it.name, targetName) }

        // A dump view whose name is a table or a view of the target; a view that exists is also a [BlockerKind.VIEW_EXISTS].
        val viewExists = ArrayList<String>()
        for (view in inventory.views) {
            val isView = views.any { matcher(view.name, it) }
            if (isView) viewExists.add(view.name)
            if (isView || tables.any { matcher(view.name, it.name) }) taken.add(view.name)
        }
        if (taken.isNotEmpty()) block(BlockerKind.NAME_TAKEN, taken.toList())
        if (viewExists.isNotEmpty()) block(BlockerKind.VIEW_EXISTS, viewExists)

        if (target != null && replaced.isNotEmpty()) {
            // Views of the target that use a replaced table; the usage table exists from 8.0.13, and replace is refused below.
            val dependentViews = if (supported) {
                query(
                    connection,
                    "SELECT VIEW_SCHEMA, VIEW_NAME, TABLE_NAME FROM information_schema.VIEW_TABLE_USAGE WHERE TABLE_SCHEMA = ?",
                    listOf(target),
                ) { Triple(it.getString(1), it.getString(2), it.getString(3)) }
                    .filter { (_, _, table) -> isReplaced(table) }
                    .map { (schema, view, _) -> if (matcher(schema, target)) view else "$schema.$view" }
            } else {
                emptyList()
            }
            // Foreign keys of another database that reference a replaced table: they would follow the table into the old database.
            val dependentKeys = query(
                connection,
                "SELECT CONSTRAINT_SCHEMA, TABLE_NAME, CONSTRAINT_NAME, REFERENCED_TABLE_NAME FROM information_schema.REFERENTIAL_CONSTRAINTS " +
                    "WHERE UNIQUE_CONSTRAINT_SCHEMA = ? AND CONSTRAINT_SCHEMA <> ?",
                listOf(target, target),
            ) { listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
                .filter { isReplaced(it[3]) }
                .map { "${it[0]}.${it[1]}.${it[2]}" }
            val dependents = (dependentViews + dependentKeys).distinct().sorted()
            if (dependents.isNotEmpty()) block(BlockerKind.DEPENDENT_OBJECTS, dependents)
            val triggers = query(
                connection,
                "SELECT TRIGGER_NAME, EVENT_OBJECT_TABLE FROM information_schema.TRIGGERS WHERE EVENT_OBJECT_SCHEMA = ? ORDER BY TRIGGER_NAME",
                listOf(target),
            ) { it.getString(1) to it.getString(2) }.filter { (_, table) -> isReplaced(table) }.map { it.first }
            if (triggers.isNotEmpty()) block(BlockerKind.TRIGGER_PRESENT, triggers)
            // What the backup dump of the replaced tables would refuse: the census of the whole target.
            val census = try {
                census(connection, target)
            } catch (failure: SQLException) {
                if (failure.errorCode != MysqlRestoreChecks.LOCK_WAIT_TIMEOUT) throw failure
                inUse = true
                emptyList()
            }
            if (census.isNotEmpty()) block(BlockerKind.BACKUP_NOT_POSSIBLE, census)
        }

        // Foreign keys of the target with a replaced table on either side.
        val foreignKeys = ArrayList<ReplaceForeignKey>()
        if (target != null && replaced.isNotEmpty()) {
            for ((name, table, referenced, referencedSchema) in query(
                connection,
                "SELECT CONSTRAINT_NAME, TABLE_NAME, REFERENCED_TABLE_NAME, UNIQUE_CONSTRAINT_SCHEMA " +
                    "FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = ? ORDER BY TABLE_NAME, CONSTRAINT_NAME",
                listOf(target),
            ) { listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }) {
                val sameDatabase = matcher(referencedSchema, target)
                val childReplaced = isReplaced(table)
                val parentReplaced = sameDatabase && isReplaced(referenced)
                if (!childReplaced && !parentReplaced) continue
                val parent = TableRef(if (sameDatabase) null else referencedSchema, referenced)
                foreignKeys.add(ReplaceForeignKey(name, TableRef(null, table), parent, dataOnly || (childReplaced != parentReplaced)))
            }
        }

        if (inventory.foreignKeys.any { it.outside }) {
            val unrestorable = inventory.foreignKeys.filter { key ->
                key.outside && (tables.none { matcher(key.referenced.name, it.name) } || inventory.tables.any { matcher(key.referenced.name, it.name) })
            }
            if (unrestorable.isNotEmpty()) block(BlockerKind.OUTSIDE_FOREIGN_KEY, unrestorable.map { outsideName(it) })
        }
        if (inUse) block(BlockerKind.TABLES_IN_USE)
        return ReplacePlan(replaced, created, foreignKeys, blockers)
    }

    /**
     * The exact number of rows of [table], waiting at most [seconds] for a metadata lock (`lock_wait_timeout`, put back
     * to [restoreWait] afterwards) and, on the server, a little longer for the scan itself, so that a blocked table
     * fails with the lock wait error first.
     */
    private fun countRows(connection: Connection, database: String, table: String, seconds: Int, restoreWait: String?): Long {
        execute(connection, "SET SESSION lock_wait_timeout = $seconds")
        try {
            return connection.createStatement().use { st ->
                val sql = "SELECT /*+ MAX_EXECUTION_TIME(${(seconds + 1) * 1000}) */ COUNT(*) FROM " +
                    "${MysqlIdentifiers.quote(database)}.${MysqlIdentifiers.quote(table)}"
                st.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        } finally {
            if (restoreWait != null) execute(connection, "SET SESSION lock_wait_timeout = $restoreWait")
        }
    }

    /** The census a dump of [database] would make, from the live catalog (what [MysqlDump] checks before it writes). */
    private fun census(connection: Connection, database: String): List<String> {
        val target = Target(
            id = "rowcrane-restore",
            displayName = database,
            engine = Engine.MYSQL,
            safety = SafetyMetadata(readOnly = true),
            database = database,
        )
        // Never closed: closing the session closes the caller's connection.
        val session = JdbcDbSession(target, connection)
        val schema = MysqlIntrospector(session).introspect(setOf(database)).schemas.firstOrNull() ?: return emptyList()
        val ignoreCase = MysqlDumpCatalog.ignoresCase(session)
        val otherDatabases = MysqlDumpCatalog.otherDatabases(session, schema.name, ignoreCase)
        val viewTexts = schema.views.associate {
            it.name to MysqlViewText.stripDatabase(it.query, schema.name, otherDatabases, ignoreCase)
        }
        return (
            MysqlDumpCatalog.objectFindings(session, schema.name) +
                MysqlDumpCatalog.modelFindings(schema.tables, viewTexts.mapValues { it.value.foreign }, ignoreCase)
            ).distinct()
    }

    /** A table whose estimate is below this is counted exactly when the caller asks for it. */
    private const val EXACT_COUNT_BELOW = 100_000L

    /** The longest one exact count waits, in seconds. */
    private const val COUNT_SECONDS = 5

    /** The longest all the exact counts of one plan wait together, in seconds. */
    private const val COUNT_TOTAL_SECONDS = 10

    /** The seconds a check of the target waits for a metadata lock (the `lockWaitSeconds` the plugin passes to [replacePlan]). */
    public const val CHECK_LOCK_WAIT_SECONDS: Int = 5

    /**
     * Connection properties a restore connection must carry: the statements of a dump are sent as UTF-8 whatever the
     * server's `SET NAMES` says.
     */
    public val CONNECTION_PROPERTIES: Map<String, String> = mapOf("characterEncoding" to "UTF-8")

    private fun execute(connection: Connection, sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }

    // ---- new database and empty database ----

    private val MULTI_QUERIES_IN_URL = Regex("(?i)allowMultiQueries=(true|1|yes)")

    /**
     * The checks every load makes on [connection] before any statement: auto-commit on, and no `allowMultiQueries`.
     * The URL of the connection is read first; a property given another way is found by a probe of two harmless
     * `SELECT` statements in one call, which a connection without the option must refuse.
     *
     * @throws IllegalArgumentException when auto-commit is off or the connection accepts several statements in one call.
     */
    internal fun requireSafeConnection(connection: Connection) {
        require(connection.autoCommit) { "The connection must have auto-commit on" }
        val url = try {
            connection.metaData.url
        } catch (_: SQLException) {
            null
        }
        require(url == null || !MULTI_QUERIES_IN_URL.containsMatchIn(url)) { "The connection must not have allowMultiQueries" }
        val accepted = try {
            connection.createStatement().use { it.execute("SELECT 1; SELECT 2") }
            true
        } catch (_: SQLException) {
            false
        }
        require(!accepted) { "The connection must not have allowMultiQueries" }
    }

    /**
     * Restores [source] into a new database [name] created through [server] (`CREATE DATABASE ... CHARACTER SET
     * utf8mb4`), after [precheck] and without touching anything else. The foreign keys are added after the tables, the
     * data and the indexes; the ones existing rows violate go to [decider] once, then the views are created. A failure,
     * an abort or a cancel drops the new database; when the drop fails its error is suppressed on the thrown exception
     * and `leftOverDatabase` is [name].
     *
     * [server] belongs to the caller: its catalog, auto-commit and the session variables the load sets (`time_zone`,
     * `sql_mode`, `foreign_key_checks`, `unique_checks` and the `SET NAMES` group) are put back in every outcome, except
     * that a connection that had no catalog keeps the new database as its catalog (JDBC cannot unset it).
     *
     * @throws IllegalArgumentException when [server] has auto-commit off or allows several statements in one call (no
     *   restore query ran), or when [server] does not send statements as UTF-8 (checked right after the dump's
     *   `SET NAMES`; what the restore created is dropped and the target is unchanged).
     * @throws RestoreBlockedException when [precheck] finds a blocker; nothing was created.
     * @throws dev.rowcrane.engine.core.dump.RestoreException when the restore failed or was cancelled.
     */
    public fun intoNewDatabase(
        server: Connection,
        name: String,
        source: Path,
        inventory: MysqlDumpInventory,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
    ): RestoreResult {
        requireSafeConnection(server)
        progress.phase("checks")
        val blockers = precheck(server, RestoreMode.NEW_DATABASE, inventory, name)
        if (blockers.isNotEmpty()) throw RestoreBlockedException(blockers)
        MysqlRestoreRun.checkCancelled(cancel)
        val started = clock.millis()
        val saved = MysqlSessionState.save(server)
        var created = false
        try {
            createDatabase(server, name, cancel)
            created = true
            val matcher = MysqlNames.matcher(server)
            MysqlRestoreRun(server, name, inventory, progress, cancel, matcher).use { run ->
                run.load(source)
                val orphans = run.resolveKeys(decider)
                MysqlRestoreRun.checkCancelled(cancel)
                run.createViews()
                return RestoreResult(
                    name, run.statements, run.tableNames.size, run.rows, orphans, null, clock.millis() - started,
                    tablesWithData = run.loadedTables.size,
                )
            }
        } catch (failure: Throwable) {
            saved.restore(server)
            throw if (created) dropAfterFailure(server, name, failure) else failure
        } finally {
            saved.restore(server)
        }
    }

    /**
     * Restores [source] into the existing, empty database [database] through [server]. The dump is loaded into a stage
     * database (`rowcrane_stage_<hex>`, created like a new database); after the orphan rule, one `RENAME TABLE` moves
     * every table into [database], then the views are created there and the stage is dropped. [database] is not written
     * before the move. A failure, an abort or a cancel drops the stage; a failure after the move renames the tables back
     * and drops the views first, and when that fails too the outcome is a
     * [dev.rowcrane.engine.core.dump.RestoreSwapUncertainException] that names the stage. After the move a view that
     * cannot be created is a [RestoreWarningKind.VIEW_NOT_CREATED] warning of the result and a stage that cannot be
     * dropped a [RestoreWarningKind.SCRATCH_DATABASE_LEFT] warning. The session of [server] is put back as in [intoNewDatabase].
     *
     * @throws IllegalArgumentException when [server] has auto-commit off or allows several statements in one call (no
     *   restore query ran), or when [server] does not send statements as UTF-8 (checked right after the dump's
     *   `SET NAMES`; what the restore created is dropped and the target is unchanged).
     * @throws RestoreBlockedException when [precheck] finds a blocker (among them [BlockerKind.DATABASE_MISSING]);
     *   nothing was created.
     * @throws dev.rowcrane.engine.core.dump.RestoreException when the restore failed or was cancelled.
     */
    public fun intoEmptyDatabase(
        server: Connection,
        database: String,
        source: Path,
        inventory: MysqlDumpInventory,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
    ): RestoreResult = loadThroughStage(server, database, source, inventory, progress, cancel, decider, clock, MysqlRestoreChecks.scratchNames()) { }

    /**
     * [intoEmptyDatabase] with the scratch names of the checks, the drop of the stage after the views (tests make it
     * fail) and a step run right after the move (tests make it fail). A view that cannot be created and a stage that
     * cannot be dropped, both after the move, are warnings of the result.
     */
    internal fun loadThroughStage(
        server: Connection,
        database: String,
        source: Path,
        inventory: MysqlDumpInventory,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
        scratch: MysqlRestoreChecks.ScratchNames,
        dropStage: (String) -> Unit = { name -> server.createStatement().use { st -> st.execute("DROP DATABASE ${MysqlIdentifiers.quote(name)}") } },
        afterMove: () -> Unit,
    ): RestoreResult {
        requireSafeConnection(server)
        progress.phase("checks")
        val blockers = precheck(server, RestoreMode.EMPTY_DATABASE, inventory, database, scratch)
        if (blockers.isNotEmpty()) throw RestoreBlockedException(blockers)
        val matcher = MysqlNames.matcher(server)
        // The precheck found the database; one dropped since is the same blocker, and nothing was changed.
        val target = MysqlRestoreChecks.existingDatabase(MysqlRestoreChecks.schemaNames(server), database, matcher)
            ?: throw RestoreBlockedException(listOf(RestoreBlocker(BlockerKind.DATABASE_MISSING, listOf(database))))
        MysqlRestoreRun.checkCancelled(cancel)
        val started = clock.millis()
        val saved = MysqlSessionState.save(server)
        val stage = scratch.stage
        var created = false
        var moved = false
        var complete = false
        var run: MysqlRestoreRun? = null
        try {
            createDatabase(server, stage, cancel)
            created = true
            val loaded = MysqlRestoreRun(server, stage, inventory, progress, cancel, matcher)
            run = loaded
            loaded.use {
                it.load(source)
                val orphans = it.resolveKeys(decider)
                MysqlRestoreRun.checkCancelled(cancel)
                it.moveTables(stage, target)
                moved = true
                afterMove()
                it.useDatabase(target)
                // The tables are in place: a view the server refuses and a stage that stays are warnings, not a failure.
                val warnings = ArrayList<RestoreWarning>()
                it.createViews(true).mapTo(warnings) { view -> RestoreWarning(RestoreWarningKind.VIEW_NOT_CREATED, view) }
                complete = true
                try {
                    dropStage(stage)
                } catch (_: SQLException) {
                    warnings.add(RestoreWarning(RestoreWarningKind.SCRATCH_DATABASE_LEFT, stage))
                }
                return RestoreResult(
                    target, it.statements, it.tableNames.size, it.rows, orphans, null, clock.millis() - started, warnings,
                    it.loadedTables.size,
                )
            }
        } catch (failure: Throwable) {
            saved.restore(server)
            if (complete) throw failure
            if (moved) {
                val current = run!!
                try {
                    moveBack(server, stage, target, current.tableNames, current.viewNames)
                } catch (back: Exception) {
                    val uncertain = RestoreSwapUncertainException(current.tableNames.map { TableRef(target, it) }, listOf(stage))
                    uncertain.addSuppressed(failure)
                    uncertain.addSuppressed(back)
                    throw uncertain
                }
            }
            throw if (created) dropAfterFailure(server, stage, failure) else failure
        } finally {
            saved.restore(server)
        }
    }

    // ---- replace tables ----

    /**
     * Replaces the dump's tables in the database [database] through [server] (replace mode, MySQL 8.0 and later). In
     * order: [replacePlan] (any blocker, among them the version of a 5.7 server, is a [RestoreBlockedException]; nothing
     * changed); a backup dump of the replaced tables into the new file [backup] (with their foreign keys towards kept
     * tables), read to the end, when something is replaced; a stage database that receives the dump (a data-only dump
     * first copies the structure of each replaced table with `CREATE TABLE ... LIKE`); the orphan rule for every key
     * of the dump and every key of a kept table that has to be added again, with one [decider] call; then, under one
     * `LOCK TABLES` of the replaced tables, the kept tables that share a key with them and the staged tables: the row
     * count of each replaced table against the backup, the keys between kept and replaced tables dropped, one
     * `RENAME TABLE` that moves the replaced tables to an old database and the staged tables into [database], the kept
     * keys counted again (a count above the decided one aborts) and added; then the lock is released, the views of the
     * dump are created and the old and stage databases are dropped.
     *
     * Everything before the rename leaves [database] as it was: a failure or a cancel before the unlock drops the stage
     * database, and the old database only when it holds no table; when it holds one (a rename the server committed
     * whose answer was lost) the outcome is a [dev.rowcrane.engine.core.dump.RestoreSwapUncertainException] and both
     * scratch databases are kept. Under the lock, right before the rename, the keys with a replaced table on either
     * side, the triggers on the replaced tables and the views that use them are read again: any change since the plan
     * is a [dev.rowcrane.engine.core.dump.RestoreAbortedException] with nothing changed. A failure after the rename and
     * before the lock is released renames every table back and adds the dropped keys again, still under the lock; when
     * that fails the outcome is a [dev.rowcrane.engine.core.dump.RestoreSwapUncertainException] that names the scratch
     * databases, which are not dropped. After the lock is released the tables stay in place: a view the server refuses
     * is a [dev.rowcrane.engine.core.dump.RestoreWarningKind.VIEW_NOT_CREATED] warning and a scratch database that
     * cannot be dropped is a [dev.rowcrane.engine.core.dump.RestoreWarningKind.SCRATCH_DATABASE_LEFT] warning of the
     * result. From the moment the backup file exists every [RestoreException] thrown carries it in `backup`. The
     * session of [server] is put back as in [intoNewDatabase].
     *
     * @throws IllegalArgumentException when [server] has auto-commit off or allows several statements in one call (no
     *   restore query ran), or when [server] does not send statements as UTF-8 (checked right after the dump's
     *   `SET NAMES`; the backup was already written, what the restore created is dropped and the target is unchanged).
     * @throws java.nio.file.FileAlreadyExistsException when [backup] exists; nothing was changed.
     * @throws RestoreBlockedException when the plan has a blocker (among them [BlockerKind.DATABASE_MISSING]), or the
     *   backup does not hold every replaced table.
     * @throws dev.rowcrane.engine.core.dump.RestoreBackupMismatchException when a replaced table and the backup differ
     *   in rows under the lock; nothing was changed.
     * @throws dev.rowcrane.engine.core.dump.RestoreLockTimeoutException when the tables cannot be locked in 10 seconds.
     * @throws dev.rowcrane.engine.core.dump.RestoreAbortedException when the keys, triggers or dependent views of the
     *   replaced tables differ from the plan under the lock; nothing was changed.
     * @throws dev.rowcrane.engine.core.dump.RestoreSwapUncertainException when the tables cannot be put back, or the old
     *   database holds a table after a failure; both scratch databases are kept.
     * @throws RestoreException when the restore failed or was cancelled.
     */
    public fun replaceTables(
        server: Connection,
        database: String,
        source: Path,
        inventory: MysqlDumpInventory,
        backup: Path,
        producer: String,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
    ): RestoreResult =
        replaceThroughSwap(
            server, database, source, inventory, backup, producer, progress, cancel, decider, clock,
            MysqlRestoreChecks.scratchNames(), MysqlRestoreReplace.LOCK_WAIT_SECONDS, afterRename = { },
        )

    /**
     * [replaceTables] with the scratch names of the checks, the lock wait, a step run right after the rename
     * ([afterRename]), one right after the unlock ([afterUnlock]) and one before the tables are renamed back
     * ([beforeRenameBack]); tests make them fail.
     */
    internal fun replaceThroughSwap(
        server: Connection,
        database: String,
        source: Path,
        inventory: MysqlDumpInventory,
        backup: Path,
        producer: String,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
        scratch: MysqlRestoreChecks.ScratchNames,
        lockWaitSeconds: Int,
        afterRename: () -> Unit,
        afterUnlock: () -> Unit = {},
        beforeRenameBack: () -> Unit = {},
    ): RestoreResult =
        MysqlRestoreReplace(
            server, database, source, inventory, backup, producer, progress, cancel, decider, clock, scratch, lockWaitSeconds, afterRename,
            afterUnlock, beforeRenameBack,
        ).execute()

    internal fun createDatabase(server: Connection, name: String, cancel: CancelToken) {
        try {
            server.createStatement().use { it.execute("CREATE DATABASE ${MysqlIdentifiers.quote(name)} CHARACTER SET utf8mb4") }
        } catch (failure: SQLException) {
            throw MysqlRestoreErrors.stepFailure("CREATE_DATABASE", name, failure, cancel.cancelled)
        }
    }

    /** Drops the views the move's follow-up created in [target], then renames [tables] back from [target] to [stage]. */
    private fun moveBack(server: Connection, stage: String, target: String, tables: List<String>, views: List<String>) {
        server.createStatement().use { st ->
            // As in the load: the names come from the dump and may hold braces.
            st.setEscapeProcessing(false)
            for (view in views) st.execute("DROP VIEW IF EXISTS ${MysqlIdentifiers.quote(target)}.${MysqlIdentifiers.quote(view)}")
            if (tables.isNotEmpty()) {
                st.execute("SET FOREIGN_KEY_CHECKS=0")
                st.execute(
                    "RENAME TABLE " + tables.joinToString(", ") {
                        "${MysqlIdentifiers.quote(target)}.${MysqlIdentifiers.quote(it)} TO ${MysqlIdentifiers.quote(stage)}.${MysqlIdentifiers.quote(it)}"
                    },
                )
            }
        }
    }

    /**
     * Drops the database the restore created. A drop that fails is suppressed on [failure] and the database is named in
     * `leftOverDatabase`; a [failure] that is not a [RestoreException] is then wrapped so that it can carry it. An
     * [Error] is returned as it is, the drop's own failure suppressed on it.
     *
     * @return the exception to throw: [failure], or its wrapper.
     */
    internal fun dropAfterFailure(server: Connection, name: String, failure: Throwable): Throwable {
        try {
            server.createStatement().use { it.execute("DROP DATABASE ${MysqlIdentifiers.quote(name)}") }
            return failure
        } catch (dropError: Exception) {
            if (failure is Error) {
                failure.addSuppressed(dropError)
                return failure
            }
            val thrown = failure as? RestoreException
                ?: RestoreStatementException(0, "RESTORE", name, (failure as? SQLException)?.sqlState, null, "unexpected ${failure.javaClass.simpleName}")
                    .also { if (failure !is SQLException) it.initCause(failure) }
            thrown.leftOverDatabase = name
            thrown.addSuppressed(dropError)
            return thrown
        }
    }
}
