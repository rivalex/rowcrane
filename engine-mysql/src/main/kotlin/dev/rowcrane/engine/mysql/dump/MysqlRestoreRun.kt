package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.OrphanForeignKey
import dev.rowcrane.engine.core.dump.OrphanOutcome
import dev.rowcrane.engine.core.dump.RestoreAbortedException
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreFormatException
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreStatementException
import dev.rowcrane.engine.mysql.MysqlIdentifiers
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement

/**
 * One load of a dump into the database [database] of [connection]: the statements of the file in order, with the
 * foreign keys and the views held back, then the orphan rule for the keys. Every statement goes through one
 * [Statement] at a time, with escape processing off, inside the cancel watcher; the connection never has several statements in
 * one call. Nothing here is thrown with a value of the dump or of the server: the failures are mapped by
 * [MysqlRestoreErrors].
 *
 * With [outsideTarget] (replace mode) a foreign key of the dump towards a table that the dump does not create is not
 * refused: its parent is a kept table of the database [outsideTarget], and the key is held for after the move.
 */
internal class MysqlRestoreRun(
    private val connection: Connection,
    private val database: String,
    private val inventory: MysqlDumpInventory,
    private val progress: RestoreProgress,
    private val cancel: CancelToken,
    private val matcher: (String, String) -> Boolean,
    private val outsideTarget: String? = null,
) : AutoCloseable {

    // The driver remembers the catalog a statement was created in and runs the statement there: a new statement is
    // made each time the catalog changes (see [useDatabase]).
    private var statement: Statement = newStatement()
    private val watcher = MysqlCancelWatcher(cancel, "rowcrane-restore-cancel").also { it.start() }

    var statements = 0
        private set
    var rows = 0L
        private set

    /** The tables the dump created, in file order. */
    val tableNames = ArrayList<String>()

    /** The views this run created, in file order. */
    val viewNames = ArrayList<String>()

    /** The tables that received at least one row: a dump writes INSERT lines only for rows. */
    val loadedTables = LinkedHashSet<String>()
    private val heldKeys = ArrayList<HeldKey>()
    private val heldViews = ArrayList<MysqlStatement>()
    private var phase = 0

    /**
     * A foreign key to add. [childDb] and [parentDb] are the databases its two tables are in while the key is counted
     * (the load database, or the target for a kept table). A [deferred] key is not added in the load database: it is
     * added after the move, with the count [PendingKey.decided] checked again.
     */
    class HeldKey(
        val statement: MysqlStatement,
        val info: MysqlForeignKeyInfo,
        val childDb: String,
        val parentDb: String,
        val deferred: Boolean = false,
    )

    /** A deferred key with the number of orphan rows it was decided with. */
    class PendingKey(val held: HeldKey, val decided: Long)

    /** What [resolve] decided: the outcomes asked about and the keys left to add after the move. */
    class Resolution(val outcomes: List<OrphanOutcome>, val pending: List<PendingKey>)

    override fun close() {
        watcher.stop()
        try {
            statement.close()
        } catch (_: SQLException) {
            // The outcome of the restore is the one reported.
        }
    }

    /**
     * Switches to the load database and runs the file; the keys and the views are held back. [beforeRead] runs in the
     * load database before the first statement of the file.
     */
    fun load(source: Path, beforeRead: () -> Unit = {}) {
        useDatabase(database)
        progress.phase(PHASE_STRUCTURE)
        beforeRead()
        MysqlDumpReader.read(source, inventory, cancel, { read, total -> progress.read(read, total) }) { onStatement(it) }
        checkCancelled(cancel)
    }

    /** Makes [name] the current database of the connection (`USE`) and the one the statements of this run use. */
    fun useDatabase(name: String) {
        step("USE", name) {
            connection.catalog = name
            val old = statement
            statement = newStatement()
            try {
                old.close()
            } catch (_: SQLException) {
                // The old statement is not used again.
            }
        }
    }

    private fun newStatement(): Statement = connection.createStatement().also { it.setEscapeProcessing(false) }

    private fun onStatement(s: MysqlStatement) {
        checkCancelled(cancel)
        when (s.kind) {
            // The reader accepted these lines byte for byte; they pin the session the rest of the file runs in.
            MysqlStatementKind.SET -> {
                exec(s)
                if (s.text == SET_NAMES) checkTransport()
            }
            MysqlStatementKind.ADD_FOREIGN_KEY -> {
                val info = checkNotNull(s.foreignKey) { "the reader gives the key of every foreign key statement" }
                if (info.outside && outsideTarget == null) throw RestoreFormatException(s.line, FormatReason.REFERENCE_OUTSIDE_DUMP, null)
                heldKeys.add(HeldKey(s, info, database, if (info.outside) outsideTarget!! else database, info.outside))
            }
            MysqlStatementKind.CREATE_VIEW -> heldViews.add(s)
            else -> {
                enter(s.kind)
                progress.statement(s.kind.name, s.table)
                if (s.kind == MysqlStatementKind.INSERT && loadedTables.add(s.table!!)) {
                    progress.table(s.table, loadedTables.size, inventory.rowsPerTable.values.count { it > 0 })
                }
                exec(s)
                statements++
                if (s.kind == MysqlStatementKind.CREATE_TABLE) tableNames.add(s.table!!)
                if (s.kind == MysqlStatementKind.INSERT) {
                    rows += s.rows!!
                    progress.rows(s.rows.toLong())
                }
            }
        }
    }

    /**
     * The statements travel as UTF-8 only when the driver encodes them that way: a probe of two non-ASCII characters
     * must reach the server as their UTF-8 bytes. Any other connection encoding would store altered text.
     */
    private fun checkTransport() {
        val hex = step("TRANSPORT_CHECK", null) {
            watcher.running(statement) {
                statement.executeQuery("SELECT HEX('$TRANSPORT_PROBE')").use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }
        require(hex == TRANSPORT_HEX) { "The connection must send statements as UTF-8 (characterEncoding=UTF-8)" }
    }

    private fun enter(kind: MysqlStatementKind) {
        val next = when (kind) {
            MysqlStatementKind.INSERT, MysqlStatementKind.AUTO_INCREMENT -> 1
            MysqlStatementKind.ADD_INDEXES, MysqlStatementKind.ADD_FOREIGN_KEY, MysqlStatementKind.CREATE_VIEW -> 2
            else -> 0
        }
        if (next > phase) {
            phase = next
            progress.phase(if (next == 1) PHASE_DATA else PHASE_CONSTRAINTS)
        }
    }

    private fun exec(s: MysqlStatement) {
        try {
            watcher.running(statement) { statement.execute(s.text) }
        } catch (failure: SQLException) {
            throw if (s.kind == MysqlStatementKind.INSERT) {
                MysqlRestoreErrors.dataFailure(s, failure, cancel.cancelled)
            } else {
                MysqlRestoreErrors.statementFailure(s, failure, cancel.cancelled)
            }
        }
    }

    /** Runs [sql], a statement of this class and not of the file, inside the cancel watcher. */
    fun run(sql: String) {
        watcher.running(statement) { statement.execute(sql) }
    }

    /** The first column of the single row [sql] returns, as a number, inside the cancel watcher. */
    fun count(sql: String): Long =
        watcher.running(statement) {
            statement.executeQuery(sql).use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    fun <T> step(kind: String, objectName: String?, action: () -> T): T =
        try {
            action()
        } catch (failure: SQLException) {
            throw MysqlRestoreErrors.stepFailure(kind, objectName, failure, cancel.cancelled)
        }

    // ---- foreign keys ----

    /**
     * The orphan rule for the held foreign keys. Counts the child rows of each key that have no parent row (one query
     * per key), asks [decider] once about the keys that have some, and only then adds any key. A key without orphans
     * and a key chosen [OrphanChoice.NOT_VALID] is added with foreign key checks off, [OrphanChoice.DELETE_ROWS] deletes
     * the orphan rows and adds the key, [OrphanChoice.SKIP_FOREIGN_KEY] leaves it out. `ABORT`, a choice the key does
     * not allow and a key without a choice are a [RestoreAbortedException] before anything is applied.
     *
     * Every deletion runs with the checks off and before any key is added, so no action of a key can reach a row that
     * was not decided about; then every key is counted again, and a key with more orphans than its decision allows (a
     * deletion left a child of a deleted row) is a [RestoreAbortedException].
     */
    fun resolveKeys(decider: OrphanDecider): List<OrphanOutcome> = resolve(decider, emptyList()).outcomes

    /**
     * [resolveKeys] for the held keys and the [extra] keys together (one decider call). A [HeldKey.deferred] key is not
     * added here: a `DELETE_ROWS` choice deletes its orphan rows now (the child table is in the load database), and the
     * key comes back in [Resolution.pending] with the count it was decided with; a skipped key is dropped.
     */
    fun resolve(decider: OrphanDecider, extra: List<HeldKey>): Resolution {
        val all = heldKeys + extra
        if (all.isEmpty()) return Resolution(emptyList(), emptyList())
        if (phase < 2) {
            phase = 2
            progress.phase(PHASE_CONSTRAINTS)
        }
        val counts = all.map { held ->
            checkCancelled(cancel)
            countOrphans(held)
        }
        val orphans = all.indices.filter { counts[it] > 0 }.map { i ->
            val info = all[i].info
            OrphanForeignKey(info.name, info.table, info.referenced, counts[i], allowedChoices(info))
        }
        val choices = if (orphans.isEmpty()) emptyMap() else decider.decide(orphans)
        if (orphans.any { key -> choices[key].let { it == null || it == OrphanChoice.ABORT || it !in key.allowedChoices } }) {
            throw RestoreAbortedException()
        }
        val decided = all.map { held ->
            orphans.firstOrNull { it.name == held.info.name && it.table == held.info.table }?.let { choices.getValue(it) }
        }

        // The deletions first, with the checks off: no key is in place yet and none of its actions runs.
        foreignKeyStep(all.first()) { run("SET FOREIGN_KEY_CHECKS=0") }
        val deleted = LongArray(all.size)
        for (i in all.indices) {
            if (decided[i] != OrphanChoice.DELETE_ROWS) continue
            checkCancelled(cancel)
            deleted[i] = foreignKeyStep(all[i]) { deleteOrphans(all[i]) }
        }
        // Every key is counted again: a deletion may have left a child of a deleted row without a parent.
        for (i in all.indices) {
            checkCancelled(cancel)
            val allowed = when (decided[i]) {
                OrphanChoice.SKIP_FOREIGN_KEY -> Long.MAX_VALUE
                OrphanChoice.DELETE_ROWS, null -> 0L
                OrphanChoice.NOT_VALID -> counts[i]
                OrphanChoice.ABORT -> 0L
            }
            if (countOrphans(all[i]) > allowed) throw RestoreAbortedException()
        }

        val outcomes = ArrayList<OrphanOutcome>()
        val pending = ArrayList<PendingKey>()
        for (i in all.indices) {
            val held = all[i]
            checkCancelled(cancel)
            val choice = decided[i]
            progress.statement(MysqlStatementKind.ADD_FOREIGN_KEY.name, "${held.info.table.name}.${held.info.name}")
            if (choice != OrphanChoice.SKIP_FOREIGN_KEY) {
                if (held.deferred) {
                    pending.add(PendingKey(held, if (choice == OrphanChoice.DELETE_ROWS) 0 else counts[i]))
                } else {
                    addKey(held)
                }
            }
            if (choice != null) {
                val orphan = orphans.first { it.name == held.info.name && it.table == held.info.table }
                outcomes.add(OrphanOutcome(orphan, choice, deleted[i]))
            }
        }
        return Resolution(outcomes, pending)
    }

    /**
     * The orphan rows of [held] counted after the move, under `LOCK TABLES`: both of its tables are in [target] and
     * are locked by their own names, so the query uses no alias (a table locked without an alias cannot be read
     * through one). Same rule as the count before the move: all key columns set and no parent row.
     */
    fun countAfterMove(held: HeldKey, target: String): Long = foreignKeyStep(held) {
        val info = held.info
        val child = "${MysqlIdentifiers.quote(target)}.${MysqlIdentifiers.quote(info.table.name)}"
        val parent = "${MysqlIdentifiers.quote(target)}.${MysqlIdentifiers.quote(info.referenced.name)}"
        val set = info.columns.joinToString(" AND ") { "$child.${MysqlIdentifiers.quote(it)} IS NOT NULL" }
        val on = info.columns.indices.joinToString(" AND ") { i ->
            "$parent.${MysqlIdentifiers.quote(info.referencedColumns[i])} = $child.${MysqlIdentifiers.quote(info.columns[i])}"
        }
        count("SELECT COUNT(*) FROM $child WHERE $set AND NOT EXISTS (SELECT 1 FROM $parent WHERE $on)")
    }

    /** Adds the deferred key [held] with foreign key checks off, in the current database of the connection. */
    fun addAfterMove(held: HeldKey) {
        progress.statement(MysqlStatementKind.ADD_FOREIGN_KEY.name, "${held.info.table.name}.${held.info.name}")
        foreignKeyStep(held) { run("SET FOREIGN_KEY_CHECKS=0") }
        addKey(held)
    }

    /**
     * Creates in the load database one table per [tables] pair (name in the load database, table of [from] it copies)
     * with `CREATE TABLE ... LIKE`, for a data-only dump: the structure is the one of the replaced table, without its
     * foreign keys. The tables count as created by this run.
     */
    fun createLike(from: String, tables: List<Pair<String, String>>) {
        for ((name, source) in tables) {
            checkCancelled(cancel)
            progress.statement(MysqlStatementKind.CREATE_TABLE.name, name)
            step("CREATE_TABLE", name) {
                run("CREATE TABLE ${qualified(name)} LIKE ${MysqlIdentifiers.quote(from)}.${MysqlIdentifiers.quote(source)}")
            }
            statements++
            tableNames.add(name)
        }
    }

    private fun allowedChoices(info: MysqlForeignKeyInfo): Set<OrphanChoice> {
        val created = tableNames.any { matcher(it, info.table.name) }
        return if (created) OrphanChoice.entries.toSet() else OrphanChoice.entries.toSet() - OrphanChoice.DELETE_ROWS
    }

    private fun addKey(held: HeldKey) {
        exec(held.statement)
        statements++
    }

    /** Runs [action] for [held]; a failure of the server is mapped as a failure of the key's own statement. */
    private fun <T> foreignKeyStep(held: HeldKey, action: () -> T): T =
        try {
            action()
        } catch (failure: SQLException) {
            throw MysqlRestoreErrors.statementFailure(held.statement, failure, cancel.cancelled)
        }

    private fun orphanJoin(held: HeldKey): String {
        val info = held.info
        val on = info.columns.indices.joinToString(" AND ") { i ->
            "c.${MysqlIdentifiers.quote(info.columns[i])} = p.${MysqlIdentifiers.quote(info.referencedColumns[i])}"
        }
        return "${qualified(held.childDb, info.table.name)} AS c LEFT JOIN ${qualified(held.parentDb, info.referenced.name)} AS p ON $on"
    }

    /** Child rows whose key columns are all set and that have no parent row: the match is on the whole key. */
    private fun orphanWhere(info: MysqlForeignKeyInfo): String =
        info.columns.joinToString(" AND ") { "c.${MysqlIdentifiers.quote(it)} IS NOT NULL" } +
            " AND p.${MysqlIdentifiers.quote(info.referencedColumns.first())} IS NULL"

    private fun qualified(table: String): String = qualified(database, table)

    private fun qualified(db: String, table: String): String = "${MysqlIdentifiers.quote(db)}.${MysqlIdentifiers.quote(table)}"

    private fun countOrphans(held: HeldKey): Long = foreignKeyStep(held) {
        val sql = "SELECT COUNT(*) FROM ${orphanJoin(held)} WHERE ${orphanWhere(held.info)}"
        watcher.running(statement) {
            statement.executeQuery(sql).use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
    }

    private fun deleteOrphans(held: HeldKey): Long {
        val sql = "DELETE c FROM ${orphanJoin(held)} WHERE ${orphanWhere(held.info)}"
        return watcher.running(statement) {
            statement.execute(sql)
            statement.largeUpdateCount
        }
    }

    // ---- views, move ----

    /** Runs the held views in the current database of the connection. */
    fun createViews() {
        createViews(false)
    }

    /**
     * Runs the held views in the current database of the connection. With [lenient] (the tables are already in place)
     * a view the server refuses is not an exception: its name is returned and the next view runs; a cancel then stops
     * only the views, and every view not created is returned, because the restore itself already happened. Without
     * [lenient] a cancel is never swallowed.
     */
    fun createViews(lenient: Boolean): List<String> {
        val failed = ArrayList<String>()
        for (view in heldViews) {
            if (lenient && cancel.cancelled) {
                failed.add(view.table!!)
                continue
            }
            checkCancelled(cancel)
            enter(view.kind)
            progress.statement(view.kind.name, view.table)
            try {
                exec(view)
            } catch (failure: RestoreStatementException) {
                if (!lenient) throw failure
                failed.add(view.table!!)
                continue
            } catch (cancelled: RestoreCancelledException) {
                if (!lenient) throw cancelled
                failed.add(view.table!!)
                continue
            }
            statements++
            viewNames.add(view.table!!)
        }
        return failed
    }

    /**
     * Moves every table the dump created from [from] to [to] with one `RENAME TABLE`. In replace mode [replaced] (the
     * stored names of the tables in [to] that the dump replaces) go to [old] first, in the same statement. With
     * [unwatched] the `RENAME TABLE` runs outside the cancel watcher, so that a cancel cannot break the client side of
     * a rename the server may have committed; the cancel is checked before it.
     */
    fun moveTables(from: String, to: String, replaced: List<String> = emptyList(), old: String? = null, unwatched: Boolean = false) {
        if (tableNames.isEmpty() && replaced.isEmpty()) return
        progress.phase(PHASE_MOVE)
        progress.statement("MOVE_TABLES", null)
        val away = replaced.map {
            "${MysqlIdentifiers.quote(to)}.${MysqlIdentifiers.quote(it)} TO ${MysqlIdentifiers.quote(old!!)}.${MysqlIdentifiers.quote(it)}"
        }
        val pairs = (away + tableNames.map {
            "${MysqlIdentifiers.quote(from)}.${MysqlIdentifiers.quote(it)} TO ${MysqlIdentifiers.quote(to)}.${MysqlIdentifiers.quote(it)}"
        }).joinToString(", ")
        step("MOVE_TABLES", null) {
            run("SET FOREIGN_KEY_CHECKS=0")
            if (unwatched) {
                checkCancelled(cancel)
                statement.execute("RENAME TABLE $pairs")
            } else {
                run("RENAME TABLE $pairs")
            }
        }
    }

    companion object {
        const val PHASE_STRUCTURE = "structure"
        const val PHASE_DATA = "data"
        const val PHASE_CONSTRAINTS = "constraints"
        const val PHASE_MOVE = "move"

        private const val SET_NAMES = "SET NAMES utf8mb4"
        private const val TRANSPORT_PROBE = "é中"
        private const val TRANSPORT_HEX = "C3A9E4B8AD"

        fun checkCancelled(cancel: CancelToken) {
            if (cancel.cancelled) throw RestoreCancelledException()
        }
    }
}
