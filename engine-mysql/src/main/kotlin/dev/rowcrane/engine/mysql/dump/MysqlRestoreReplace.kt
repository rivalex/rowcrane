package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpCancelledException
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpProgress
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.ReplaceForeignKey
import dev.rowcrane.engine.core.dump.RestoreAbortedException
import dev.rowcrane.engine.core.dump.RestoreBackupMismatchException
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.core.dump.RestoreBlocker
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreException
import dev.rowcrane.engine.core.dump.RestoreLockTimeoutException
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreResult
import dev.rowcrane.engine.core.dump.RestoreStatementException
import dev.rowcrane.engine.core.dump.RestoreWarning
import dev.rowcrane.engine.core.dump.RestoreWarningKind
import dev.rowcrane.engine.core.dump.RestoreSwapUncertainException
import dev.rowcrane.engine.mysql.MysqlIdentifiers
import dev.rowcrane.engine.mysql.dump.MysqlRestoreChecks.query
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock

/**
 * One replace-mode restore, see [MysqlRestore.replaceTables] for the order of the steps. The state of the steps that
 * change the target (the keys dropped, the keys added, the rename) is kept here so that a failure puts back exactly
 * what was done. After the lock is released the tables stay in place whatever fails: a view that cannot be created or a
 * scratch database that cannot be dropped is a warning of the result, and any other failure still drops both scratch
 * databases. [afterUnlock] is a step run right after the unlock and [beforeRenameBack] a step run before the tables
 * are renamed back (tests make them fail).
 */
internal class MysqlRestoreReplace(
    private val server: Connection,
    private val database: String,
    private val source: Path,
    private val inventory: MysqlDumpInventory,
    private val backup: Path,
    private val producer: String,
    private val progress: RestoreProgress,
    private val cancel: CancelToken,
    private val decider: OrphanDecider,
    private val clock: Clock,
    private val scratch: MysqlRestoreChecks.ScratchNames,
    private val lockWaitSeconds: Int,
    private val afterRename: () -> Unit,
    private val afterUnlock: () -> Unit = {},
    private val beforeRenameBack: () -> Unit = {},
) {

    companion object {
        /** The longest a `LOCK TABLES` waits for another session, in seconds. */
        const val LOCK_WAIT_SECONDS = 10

        private val RULES = setOf("CASCADE", "SET NULL", "NO ACTION", "RESTRICT", "SET DEFAULT")

        private val NO_DUMP_PROGRESS = object : DumpProgress {
            override fun phase(name: String) {}
            override fun table(name: String, index: Int, total: Int) {}
            override fun rows(count: Long) {}
            override fun bytes(count: Long) {}
        }
    }

    /** A replaced table: its name in the dump (the name it gets in the target) and its stored name in the target. */
    private class Entry(val dump: String, val stored: String)

    /** A key of the target that is dropped before the move, added again after it, or both. */
    private class SavedKey(
        val key: ReplaceForeignKey,
        val child: Entry?,
        val parent: Entry?,
        val columns: List<String>,
        val referencedColumns: List<String>,
        val updateRule: String,
        val deleteRule: String,
    ) {
        /** One side is replaced and the other is kept: the key is dropped before the move. */
        val dropped: Boolean get() = (child != null) != (parent != null)
    }

    private var backupFile: Path? = null
    private var stageCreated = false
    private var oldCreated = false
    private var locked = false
    private var renamed = false
    private var unlocked = false
    private var dropping = false

    // What was done to the target, to put it back: SQL that re-adds a dropped key, SQL that drops an added key.
    private val dropped = ArrayList<String>()
    private val added = ArrayList<String>()
    private var staged: List<String> = emptyList()
    private var entries: List<Entry> = emptyList()
    private var targetName: String = database

    fun execute(): RestoreResult {
        MysqlRestore.requireSafeConnection(server)
        progress.phase("checks")
        val plan = MysqlRestore.planReplace(server, inventory, database, false, 0, scratch)
        if (plan.blockers.isNotEmpty()) throw RestoreBlockedException(plan.blockers)
        val matcher = MysqlNames.matcher(server)
        // The plan found the database; one dropped since is the same blocker, and nothing was changed.
        val target = MysqlRestoreChecks.existingDatabase(MysqlRestoreChecks.schemaNames(server), database, matcher)
            ?: throw RestoreBlockedException(listOf(RestoreBlocker(BlockerKind.DATABASE_MISSING, listOf(database))))
        targetName = target
        MysqlRestoreRun.checkCancelled(cancel)
        val started = clock.millis()
        val storedNames = query(
            server,
            "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME",
            listOf(target),
        ) { it.getString(1) }
        entries = plan.replaced.map { replaced -> Entry(replaced.table.name, storedNames.first { matcher(replaced.table.name, it) }) }

        try {
            val backupRows = if (entries.isEmpty()) emptyMap() else writeBackup(target, matcher)
            return swap(plan.foreignKeys, target, matcher, backupRows, started)
        } catch (failure: Throwable) {
            if (failure is RestoreException && backupFile != null) failure.backup = backupFile
            throw failure
        }
    }

    // ---- backup ----

    /** Writes and reads the backup of the replaced tables; the row count of each (stored name) is returned. */
    private fun writeBackup(target: String, matcher: (String, String) -> Boolean): Map<String, Long> {
        progress.phase("backup")
        try {
            val options = DumpOptions(
                DumpContent.STRUCTURE_AND_DATA,
                entries.map { TableRef(target, it.stored) }.toSet(),
                emptySet(),
                keepForeignKeysToUnselected = true,
            )
            MysqlDump.dump(server, target, options, backup, NO_DUMP_PROGRESS, cancel, clock, producer)
        } catch (_: DumpCancelledException) {
            throw RestoreCancelledException()
        } catch (failure: FileAlreadyExistsException) {
            // The caller named a file that exists: left alone, nothing changed.
            throw failure
        } catch (failure: Exception) {
            // The dump deleted its partial file and the target is untouched: there is no usable backup to name.
            throw backupFailure(failure)
        }
        backupFile = backup
        val read = MysqlDumpReader.inventory(backup, cancel)
        val missing = entries.filter { entry -> read.tables.none { matcher(it.name, entry.stored) } }
        if (missing.isNotEmpty()) {
            throw RestoreBlockedException(listOf(RestoreBlocker(BlockerKind.BACKUP_NOT_POSSIBLE, missing.map { it.stored })))
        }
        return entries.associate { entry ->
            entry.stored to (read.rowsPerTable.entries.firstOrNull { matcher(it.key.name, entry.stored) }?.value ?: 0L)
        }
    }

    /** A backup that could not be written. For SQLState classes 22 and 23 neither the server message nor the driver exception is kept. */
    private fun backupFailure(failure: Exception): RestoreException {
        if (failure is RestoreException) return failure
        val sqlState = (failure as? SQLException)?.sqlState
        val hidden = sqlState != null && (sqlState.startsWith("22") || sqlState.startsWith("23"))
        val exception = RestoreStatementException(0, "BACKUP", backup.fileName?.toString(), sqlState, if (hidden) null else failure.message)
        if (!hidden) exception.initCause(failure)
        return exception
    }

    // ---- stage, swap ----

    private fun swap(
        planKeys: List<ReplaceForeignKey>,
        target: String,
        matcher: (String, String) -> Boolean,
        backupRows: Map<String, Long>,
        started: Long,
    ): RestoreResult {
        val saved = MysqlSessionState.save(server)
        val stage = scratch.stage
        val old = scratch.old
        val dataOnly = inventory.header.content == DumpContent.DATA
        try {
            MysqlRestore.createDatabase(server, stage, cancel)
            stageCreated = true
            val loaded = MysqlRestoreRun(server, stage, inventory, progress, cancel, matcher, outsideTarget = target)
            loaded.use { run ->
                run.load(source) {
                    if (dataOnly) run.createLike(target, entries.map { it.dump to it.stored })
                }
                staged = run.tableNames.toList()
                val keys = savedKeys(planKeys, target, matcher)
                val resolution = run.resolve(decider, savedHeldKeys(keys, target, stage, matcher))
                MysqlRestoreRun.checkCancelled(cancel)

                progress.phase("lock")
                MysqlRestore.createDatabase(server, old, cancel)
                oldCreated = true
                val lockTables = lockSet(keys, run, target, stage, matcher)
                if (lockTables.isNotEmpty()) {
                    lock(run, lockTables)
                    MysqlRestoreRun.checkCancelled(cancel)
                    compareRows(run, target, backupRows)
                    verifyDependents(planKeys, target, matcher)
                    dropKeys(run, keys, target)
                    MysqlRestoreRun.checkCancelled(cancel)
                    run.moveTables(stage, target, entries.map { it.stored }, old, unwatched = true)
                    renamed = true
                    afterRename()
                    run.useDatabase(target)
                    for (pending in resolution.pending) {
                        MysqlRestoreRun.checkCancelled(cancel)
                        val held = pending.held
                        if (held.childDb != stage || held.parentDb != stage) {
                            if (run.countAfterMove(held, target) > pending.decided) throw RestoreAbortedException()
                        }
                        run.addAfterMove(held)
                        added.add(dropKeySql(target, held.info.table.name, held.info.name))
                    }
                    run.step("UNLOCK_TABLES", null) { run.run("UNLOCK TABLES") }
                    locked = false
                }
                unlocked = true
                afterUnlock()
                run.useDatabase(target)
                // The tables are in place: a view the server refuses and a scratch database that stays are warnings.
                val warnings = ArrayList<RestoreWarning>()
                run.createViews(true).mapTo(warnings) { RestoreWarning(RestoreWarningKind.VIEW_NOT_CREATED, it) }
                dropping = true
                warnings.addAll(dropScratch(stage, old))
                return RestoreResult(
                    target, run.statements, run.tableNames.size, run.rows, resolution.outcomes, backupFile, clock.millis() - started, warnings,
                    run.loadedTables.size,
                )
            }
        } catch (failure: Throwable) {
            saved.restore(server)
            if (unlocked) {
                // The tables are in place: nothing is rolled back. dropScratch has tried both drops; any other failure
                // still drops both scratch databases.
                if (dropping) throw failure
                var thrown = MysqlRestore.dropAfterFailure(server, old, failure)
                thrown = MysqlRestore.dropAfterFailure(server, stage, thrown)
                throw thrown
            }
            if (locked) {
                try {
                    recover(target, stage, old)
                } catch (back: Exception) {
                    throw uncertain(target, stage, old, failure, back)
                }
            }
            // The old database goes only when it holds no table: a rename the server committed whose answer was lost
            // leaves the original tables there, and they are the only copy.
            if (oldCreated && oldHoldsTables(old)) throw uncertain(target, stage, old, failure, null)
            var thrown = failure
            if (oldCreated) thrown = MysqlRestore.dropAfterFailure(server, old, thrown)
            if (stageCreated) thrown = MysqlRestore.dropAfterFailure(server, stage, thrown)
            throw thrown
        } finally {
            saved.restore(server)
        }
    }

    /** The outcome that names the tables that may be in either scratch database; both databases are kept. */
    private fun uncertain(target: String, stage: String, old: String, failure: Throwable, back: Throwable?): RestoreSwapUncertainException {
        val uncertain = RestoreSwapUncertainException(
            (entries.map { TableRef(target, it.stored) } + staged.map { TableRef(target, it) }).distinct(),
            listOf(stage, old),
        )
        uncertain.addSuppressed(failure)
        if (back != null) uncertain.addSuppressed(back)
        return uncertain
    }

    /** Whether [old] holds a table; a server that cannot answer counts as yes, so that nothing is dropped. */
    private fun oldHoldsTables(old: String): Boolean =
        try {
            query(
                server,
                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = ?",
                listOf(old),
            ) { it.getLong(1) }.single() > 0
        } catch (_: SQLException) {
            true
        }

    // ---- keys ----

    /**
     * Under the lock, before the rename: what the plan found about the replaced tables is read again. The keys with a
     * replaced table on either side must be the plan's keys, and no trigger on a replaced table, no view that uses one
     * and no key of another database towards one may exist (the plan refuses all of them). Any difference is a
     * [RestoreAbortedException] with nothing changed.
     */
    private fun verifyDependents(planKeys: List<ReplaceForeignKey>, target: String, matcher: (String, String) -> Boolean) {
        fun isReplaced(name: String): Boolean = entries.any { matcher(it.stored, name) }
        val keys = query(
            server,
            "SELECT CONSTRAINT_NAME, TABLE_NAME, REFERENCED_TABLE_NAME, UNIQUE_CONSTRAINT_SCHEMA " +
                "FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = ?",
            listOf(target),
        ) { listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
            .filter { isReplaced(it[1]) || (matcher(it[3], target) && isReplaced(it[2])) }
            .map { listOf(it[0], it[1], it[2], if (matcher(it[3], target)) null else it[3]) }
            .toSet()
        val expected = planKeys.map { listOf(it.name, it.table.name, it.referenced.name, it.referenced.schema) }.toSet()
        if (keys != expected) throw RestoreAbortedException()
        val otherKeys = query(
            server,
            "SELECT REFERENCED_TABLE_NAME FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE UNIQUE_CONSTRAINT_SCHEMA = ? AND CONSTRAINT_SCHEMA <> ?",
            listOf(target, target),
        ) { it.getString(1) }
        val triggers = query(
            server,
            "SELECT EVENT_OBJECT_TABLE FROM information_schema.TRIGGERS WHERE EVENT_OBJECT_SCHEMA = ?",
            listOf(target),
        ) { it.getString(1) }
        val views = query(
            server,
            "SELECT TABLE_NAME FROM information_schema.VIEW_TABLE_USAGE WHERE TABLE_SCHEMA = ?",
            listOf(target),
        ) { it.getString(1) }
        if ((otherKeys + triggers + views).any { isReplaced(it) }) throw RestoreAbortedException()
    }

    /** The keys of the target to drop before the move and to add again after it, with their definitions. */
    private fun savedKeys(planKeys: List<ReplaceForeignKey>, target: String, matcher: (String, String) -> Boolean): List<SavedKey> {
        val out = ArrayList<SavedKey>()
        for (key in planKeys) {
            val child = entries.firstOrNull { matcher(it.stored, key.table.name) }
            val parent = if (key.referenced.schema == null) entries.firstOrNull { matcher(it.stored, key.referenced.name) } else null
            val dropped = (child != null) != (parent != null)
            if (!dropped && !key.addedAgain) continue
            val rows = query(
                server,
                "SELECT k.COLUMN_NAME, k.REFERENCED_COLUMN_NAME, r.UPDATE_RULE, r.DELETE_RULE " +
                    "FROM information_schema.KEY_COLUMN_USAGE k JOIN information_schema.REFERENTIAL_CONSTRAINTS r " +
                    "ON r.CONSTRAINT_SCHEMA = k.CONSTRAINT_SCHEMA AND r.CONSTRAINT_NAME = k.CONSTRAINT_NAME AND r.TABLE_NAME = k.TABLE_NAME " +
                    "WHERE k.CONSTRAINT_SCHEMA = ? AND k.TABLE_NAME = ? AND k.CONSTRAINT_NAME = ? AND k.REFERENCED_TABLE_NAME IS NOT NULL ORDER BY k.ORDINAL_POSITION",
                listOf(target, key.table.name, key.name),
            ) { listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
            check(rows.isNotEmpty()) { "A foreign key of the target is gone" }
            val update = rows.first()[2]
            val delete = rows.first()[3]
            check(update in RULES && delete in RULES) { "A foreign key of the target has an action that is not known" }
            out.add(SavedKey(key, child, parent, rows.map { it[0] }, rows.map { it[1] }, update, delete))
        }
        return out
    }

    private fun addSql(
        target: String,
        child: String,
        name: String,
        columns: List<String>,
        parentDb: String,
        parent: String,
        referencedColumns: List<String>,
        update: String,
        delete: String,
    ): String =
        "ALTER TABLE ${MysqlIdentifiers.quote(target)}.${MysqlIdentifiers.quote(child)} ADD CONSTRAINT ${MysqlIdentifiers.quote(name)} " +
            "FOREIGN KEY (${columns.joinToString(", ") { MysqlIdentifiers.quote(it) }}) " +
            "REFERENCES ${MysqlIdentifiers.quote(parentDb)}.${MysqlIdentifiers.quote(parent)} " +
            "(${referencedColumns.joinToString(", ") { MysqlIdentifiers.quote(it) }}) ON DELETE $delete ON UPDATE $update"

    private fun dropKeySql(target: String, table: String, name: String): String =
        "ALTER TABLE ${MysqlIdentifiers.quote(target)}.${MysqlIdentifiers.quote(table)} DROP FOREIGN KEY ${MysqlIdentifiers.quote(name)}"

    /**
     * The keys that come back after the move as held keys: every saved key that is added again, except a key the dump
     * itself brings (an outside key of the dump with the same name on the same table). Names are those the tables have
     * after the move: the dump's name for a replaced table, the stored name for a kept one.
     */
    private fun savedHeldKeys(
        keys: List<SavedKey>,
        target: String,
        stage: String,
        matcher: (String, String) -> Boolean,
    ): List<MysqlRestoreRun.HeldKey> =
        keys.filter { it.key.addedAgain }.filter { saved ->
            inventory.foreignKeys.none { it.outside && matcher(it.table.name, saved.key.table.name) && matcher(it.name, saved.key.name) }
        }.map { saved ->
            val childName = saved.child?.dump ?: saved.key.table.name
            val parentName = saved.parent?.dump ?: saved.key.referenced.name
            val parentSchema = saved.key.referenced.schema
            val text = addSql(
                target, childName, saved.key.name, saved.columns, parentSchema ?: target, parentName, saved.referencedColumns,
                saved.updateRule, saved.deleteRule,
            )
            val info = MysqlForeignKeyInfo(
                saved.key.name, TableRef(null, childName), saved.columns, TableRef(parentSchema, parentName), saved.referencedColumns, false,
            )
            val statement = MysqlStatement(MysqlStatementKind.ADD_FOREIGN_KEY, 0, childName, text, null, null, null)
            MysqlRestoreRun.HeldKey(
                statement,
                info,
                if (saved.child != null) stage else target,
                parentSchema ?: if (saved.parent != null) stage else target,
                deferred = true,
            )
        }

    /** The keys dropped before the move: one side replaced, one kept. */
    private fun dropKeys(run: MysqlRestoreRun, keys: List<SavedKey>, target: String) {
        run.step("DROP_FOREIGN_KEY", null) { run.run("SET FOREIGN_KEY_CHECKS=0") }
        for (saved in keys.filter { it.dropped }) {
            MysqlRestoreRun.checkCancelled(cancel)
            val childStored = saved.child?.stored ?: saved.key.table.name
            val parentStored = saved.parent?.stored ?: saved.key.referenced.name
            val restore = addSql(
                target, childStored, saved.key.name, saved.columns, saved.key.referenced.schema ?: target, parentStored,
                saved.referencedColumns, saved.updateRule, saved.deleteRule,
            )
            run.step("DROP_FOREIGN_KEY", saved.key.name) { run.run(dropKeySql(target, childStored, saved.key.name)) }
            dropped.add(restore)
        }
    }

    // ---- lock, count ----

    /** The tables of the lock as `database`.`table` pairs: replaced and kept ones in the target, staged ones in the stage. */
    private fun lockSet(
        keys: List<SavedKey>,
        run: MysqlRestoreRun,
        target: String,
        stage: String,
        matcher: (String, String) -> Boolean,
    ): List<Pair<String, String>> {
        val inTarget = ArrayList<String>()
        fun addTarget(name: String) {
            if (inTarget.none { matcher(it, name) }) inTarget.add(name)
        }
        entries.forEach { addTarget(it.stored) }
        for (saved in keys.filter { it.dropped }) {
            if (saved.child == null) addTarget(saved.key.table.name)
            if (saved.parent == null && saved.key.referenced.schema == null) addTarget(saved.key.referenced.name)
        }
        // The kept parent of a key the dump itself brings.
        for (key in inventory.foreignKeys.filter { it.outside }) addTarget(key.referenced.name)
        return inTarget.map { target to it } + run.tableNames.map { stage to it }
    }

    private fun lock(run: MysqlRestoreRun, tables: List<Pair<String, String>>) {
        run.step("LOCK_TABLES", null) { run.run("SET SESSION lock_wait_timeout = $lockWaitSeconds") }
        locked = true
        val sql = "LOCK TABLES " + tables.joinToString(", ") { "${MysqlIdentifiers.quote(it.first)}.${MysqlIdentifiers.quote(it.second)} WRITE" }
        try {
            run.run(sql)
        } catch (failure: SQLException) {
            if (failure.errorCode == MysqlRestoreChecks.LOCK_WAIT_TIMEOUT && !cancel.cancelled) {
                throw RestoreLockTimeoutException(tables.filter { it.first == targetName }.map { TableRef(null, it.second) })
            }
            throw MysqlRestoreErrors.stepFailure("LOCK_TABLES", null, failure, cancel.cancelled)
        }
    }

    /** Each replaced table must hold as many rows as its backup; a difference stops the restore with nothing changed. */
    private fun compareRows(run: MysqlRestoreRun, target: String, backupRows: Map<String, Long>) {
        for (entry in entries) {
            val actual = run.step("COUNT_ROWS", entry.stored) {
                run.count("SELECT COUNT(*) FROM ${MysqlIdentifiers.quote(target)}.${MysqlIdentifiers.quote(entry.stored)}")
            }
            val expected = backupRows.getValue(entry.stored)
            if (actual != expected) throw RestoreBackupMismatchException(TableRef(null, entry.stored), expected, actual)
        }
    }

    // ---- recovery, cleanup ----

    /**
     * Puts the target back, still under the lock: drops the keys added after the move, renames every table back and
     * adds the dropped keys again; then releases the lock. Outside the cancel watcher, with escape processing off (the
     * names come from the dump and may hold braces). A failure is for the caller to turn into the uncertain outcome.
     */
    private fun recover(target: String, stage: String, old: String) {
        try {
            server.createStatement().use { st ->
                st.setEscapeProcessing(false)
                st.execute("SET FOREIGN_KEY_CHECKS=0")
                for (sql in added.asReversed()) st.execute(sql)
                if (renamed) {
                    beforeRenameBack()
                    val back = entries.map { "${MysqlIdentifiers.quote(old)}.${MysqlIdentifiers.quote(it.stored)} TO ${MysqlIdentifiers.quote(target)}.${MysqlIdentifiers.quote(it.stored)}" }
                    val away = staged.map { "${MysqlIdentifiers.quote(target)}.${MysqlIdentifiers.quote(it)} TO ${MysqlIdentifiers.quote(stage)}.${MysqlIdentifiers.quote(it)}" }
                    st.execute("RENAME TABLE " + (away + back).joinToString(", "))
                }
                for (sql in dropped.asReversed()) st.execute(sql)
            }
        } finally {
            try {
                server.createStatement().use { it.execute("UNLOCK TABLES") }
            } catch (_: SQLException) {
                // The connection that cannot unlock is gone, and its locks with it.
            }
        }
    }

    /** Drops the old and the stage databases after a restore that went through; a database that cannot be dropped is a warning. */
    private fun dropScratch(stage: String, old: String): List<RestoreWarning> {
        val warnings = ArrayList<RestoreWarning>()
        for (name in listOf(old, stage)) {
            try {
                server.createStatement().use { it.execute("DROP DATABASE ${MysqlIdentifiers.quote(name)}") }
            } catch (_: SQLException) {
                warnings.add(RestoreWarning(RestoreWarningKind.SCRATCH_DATABASE_LEFT, name))
            }
        }
        return warnings
    }
}
