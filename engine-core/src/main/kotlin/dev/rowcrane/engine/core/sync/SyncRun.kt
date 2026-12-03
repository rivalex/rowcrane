package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.sync.SyncStopException.Reason
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Statement
import java.time.Clock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPOutputStream

/** Insert, update and delete counts of one table. */
public data class TableCounts(
    public val inserts: Int,
    public val updates: Int,
    public val deletes: Int,
)

/**
 * Foreign key values of the inserts and updates of a table that have no parent row on the target, for a parent
 * table that is not part of the sync.
 *
 * @property columns the foreign key columns of the child table.
 * @property refTable the parent table.
 * @property count how many distinct value tuples have no parent.
 */
public data class MissingParent(
    public val columns: List<String>,
    public val refTable: String,
    public val count: Int,
)

/**
 * The outcome of comparing one table, after the operations that are off and the excluded keys are removed.
 *
 * @property changes the changes in key order.
 * @property missingParents the foreign keys whose parent is not a request table and has no row for some value.
 */
public data class TablePreview(
    public val table: String,
    public val changes: List<Change>,
    public val counts: TableCounts,
    public val unchanged: Int,
    public val sourceNullKeys: Int,
    public val targetNullKeys: Int,
    public val missingParents: List<MissingParent> = emptyList(),
)

/**
 * The result of [SyncRun.compare].
 *
 * @property tables one entry per table, parents before children.
 * @property fingerprint the [Fingerprint] of the request with these changes: the approval of an apply is bound to it.
 */
public data class Preview(
    public val tables: List<TablePreview>,
    public val fingerprint: String,
)

public sealed interface ApplyResult {

    /** The changes were written and committed; running [undoFile] restores the target. */
    public data class Applied(
        public val counts: Map<String, TableCounts>,
        public val undoFile: Path,
        public val millis: Long,
    ) : ApplyResult

    /**
     * The commit of the target threw: the target may or may not hold the changes. [undoPath] is kept, and running it
     * restores the target if the changes were committed.
     */
    public data class CommitUncertain(public val undoPath: Path) : ApplyResult

    /** The target or the source changed since the approved preview: nothing was written. */
    public data class Changed(public val preview: Preview) : ApplyResult

    /** The target tables could not be locked in time: nothing was written. */
    public data object LockTimeout : ApplyResult
}

/**
 * Compares and applies a data sync. All engine specifics are behind [dialect].
 *
 * @param lockTimeoutMillis how long [apply] waits for the lock on the target; the default is 10 s.
 */
public class SyncRun(
    private val dialect: SyncDialect,
    private val lockTimeoutMillis: Long = DEFAULT_LOCK_TIMEOUT_MILLIS,
) {

    public companion object {
        public const val DEFAULT_LOCK_TIMEOUT_MILLIS: Long = 10_000
        private const val BATCH_SIZE = 500
        private val FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }

    /** A request table with the same table seen from the target: the target's schema and columns in the request's order. */
    private class Plan(val request: SyncTable, val target: SyncTable)

    private class Read(val plan: Plan, val diff: TableDiff, val changes: List<Change>)

    /**
     * Reads both sides in snapshots and returns the changes and their fingerprint. Nothing is written; both read
     * transactions end with a rollback.
     *
     * @param targetTables the tables of the target, built with [SyncDialect.syncTable] like `request.tables`.
     */
    public fun compare(
        source: Connection,
        target: Connection,
        request: SyncRequest,
        targetTables: List<SyncTable>,
        readOnlyTarget: Boolean,
    ): Preview {
        val plans = plan(request, targetTables, readOnlyTarget)
        return restoring(source) {
            restoring(target) {
                try {
                    dialect.beginSnapshot(source)
                    dialect.beginSnapshot(target)
                    val reads = readAll(source, target, request, plans, forApply = false)
                    checkKept(reads)
                    checkUniqueKeys(target, reads)
                    preview(request, reads, missingParents(target, request, reads))
                } finally {
                    runCatching { dialect.endSnapshot(source) }
                    runCatching { dialect.endSnapshot(target) }
                }
            }
        }
    }

    /**
     * Writes the changes of the approved preview in one transaction on [target], or nothing. The diff is computed
     * again under the lock; a fingerprint other than [approvedFingerprint] gives [ApplyResult.Changed].
     * A [SyncStopException] or any other exception before the commit is called rolls back, removes the undo file and
     * is rethrown. An exception thrown by the commit itself keeps the undo file, tries a rollback and gives
     * [ApplyResult.CommitUncertain]: the target may or may not hold the changes, and the undo script is the way back.
     */
    public fun apply(
        source: Connection,
        target: Connection,
        request: SyncRequest,
        targetTables: List<SyncTable>,
        readOnlyTarget: Boolean,
        approvedFingerprint: String,
        undoDir: Path,
        clock: Clock,
    ): ApplyResult {
        val plans = plan(request, targetTables, readOnlyTarget)
        val started = System.nanoTime()
        return restoring(source) {
            restoring(target) {
                var undoFile: Path? = null
                var committing = false
                try {
                    dialect.beginApply(target, lockTimeoutMillis)
                    dialect.lock(target, plans.map { it.target })
                    dialect.beginSnapshot(source)
                    val reads = readAll(source, target, request, plans, forApply = true)
                    checkKept(reads)
                    checkUniqueKeys(target, reads)
                    val current = preview(request, reads, missingParents(target, request, reads))
                    if (current.fingerprint != approvedFingerprint) {
                        target.rollback()
                        return@restoring ApplyResult.Changed(current)
                    }
                    checkParents(current)
                    checkCollisions(target, reads)
                    val ops = writeOrder(reads)
                    val written = writeUndo(undoDir, request, clock, ops)
                    undoFile = written
                    write(target, ops)
                    for (read in reads) {
                        if (read.changes.any { it is Insert }) dialect.afterInsert(target, read.plan.target)
                    }
                    committing = true
                    target.commit()
                    ApplyResult.Applied(
                        reads.associate { it.plan.request.name to counts(it.changes) },
                        written,
                        (System.nanoTime() - started) / 1_000_000,
                    )
                } catch (e: Throwable) {
                    runCatching { target.rollback() }
                    val kept = undoFile
                    if (committing && kept != null) return@restoring ApplyResult.CommitUncertain(kept)
                    kept?.let { runCatching { Files.deleteIfExists(it) } }
                    if (isLockTimeout(e)) ApplyResult.LockTimeout else throw e
                } finally {
                    runCatching { dialect.endApply(target) }
                    runCatching { dialect.endSnapshot(source) }
                }
            }
        }
    }

    // Validation

    private fun plan(request: SyncRequest, targetTables: List<SyncTable>, readOnlyTarget: Boolean): List<Plan> {
        if (readOnlyTarget) throw SyncStopException(Reason.READ_ONLY_TARGET, request.targetId)
        request.tables.firstOrNull { it.key.isEmpty() }?.let { throw SyncStopException(Reason.NO_KEY, it.name) }
        return TableOrder.order(request.tables).map { table ->
            val target = targetTables.firstOrNull { it.name == table.name }
                ?: throw SyncStopException(Reason.STRUCTURE, table.name)
            val byName = target.columns.associateBy { it.name }
            val bad = table.columns.firstOrNull {
                val other = byName[it.name]
                other == null || other.kind != it.kind || other.writable != it.writable
            }
            if (bad != null) throw SyncStopException(Reason.STRUCTURE, "${table.name}.${bad.name}")
            if (target.key != table.key) {
                throw SyncStopException(
                    Reason.STRUCTURE,
                    "${table.name} key ${table.key.joinToString(",")} vs ${target.key.joinToString(",")}",
                )
            }
            // A self reference to columns the sync does not write would point at the source values (key translation).
            selfKeys(table).firstOrNull { fk -> fk.refColumns.any { it in omitted(table) } }?.let { fk ->
                throw SyncStopException(
                    Reason.STRUCTURE,
                    "${table.name}.${fk.columns.joinToString(",")} -> ${table.name}.${fk.refColumns.joinToString(",")} not written by the sync",
                )
            }
            Plan(
                table,
                target.copy(
                    columns = table.columns.map { byName.getValue(it.name) },
                    compare = table.compare,
                    naturalKey = table.naturalKey,
                    keepTarget = table.keepTarget,
                ),
            )
        }
    }

    // Reading

    private fun readAll(source: Connection, target: Connection, request: SyncRequest, plans: List<Plan>, forApply: Boolean): List<Read> =
        plans.map { plan ->
            val table = plan.request
            val result = rows(source, dialect.orderedRead(table, false), table) { sourceRows ->
                rows(target, dialect.orderedRead(plan.target, forApply), table) { targetRows ->
                    diff(table, sourceRows, targetRows)
                }
            }
            if (result.idDrift > 0) {
                throw SyncStopException(Reason.ID_DRIFT, table.naturalKey?.joinToString(", "))
            }
            Read(plan, result, kept(request, table, result.changes))
        }

    /** Drops the changes of operations that are off and the excluded keys, the same way before fingerprint and write. */
    private fun kept(request: SyncRequest, table: SyncTable, changes: List<Change>): List<Change> {
        val excluded = (request.excluded[table.name] ?: emptySet()).map { keyId(it) }.toSet()
        return changes.filter { change ->
            val operation = when (change) {
                is Insert -> Operation.INSERT
                is Update -> Operation.UPDATE
                is Delete -> Operation.DELETE
            }
            operation in request.operations && keyId(change.key) !in excluded
        }
    }

    private fun keyId(key: List<Any?>): List<Any?> = key.map {
        when (it) {
            null -> null
            is ByteArray -> "b:" + it.joinToString("") { b -> "%02x".format(b) }
            is Number -> "n:" + toBigDecimal(it).let { d -> if (d.signum() == 0) BigDecimal.ZERO else d.stripTrailingZeros() }.toPlainString()
            else -> "s:$it"
        }
    }

    private fun preview(request: SyncRequest, reads: List<Read>, missing: Map<String, List<MissingParent>>): Preview = Preview(
        reads.map {
            TablePreview(
                it.plan.request.name, it.changes, counts(it.changes), it.diff.unchanged,
                it.diff.sourceNullKeys, it.diff.targetNullKeys, missing[it.plan.request.name] ?: emptyList(),
            )
        },
        Fingerprint.compute(request, reads.associate { it.plan.request.name to it.changes }),
    )

    private fun counts(changes: List<Change>) = TableCounts(
        changes.count { it is Insert }, changes.count { it is Update }, changes.count { it is Delete },
    )

    // Kept columns and missing parents

    /** An insert leaves a kept column to the target: it must have a value without one (nullable, default, identity). */
    private fun checkKept(reads: List<Read>) {
        for (read in reads) {
            if (read.changes.none { it is Insert }) continue
            val table = read.plan.target
            val bad = table.columns.firstOrNull { it.name in table.keepTarget && !it.optional } ?: continue
            throw SyncStopException(
                Reason.STRUCTURE,
                "${table.name}.${bad.name} kept on the target has no default and is NOT NULL",
            )
        }
    }

    /**
     * For each foreign key whose parent is not a request table, the distinct non-null value tuples of the inserts and
     * updates that have no parent row on the target.
     */
    private fun missingParents(target: Connection, request: SyncRequest, reads: List<Read>): Map<String, List<MissingParent>> {
        val result = LinkedHashMap<String, List<MissingParent>>()
        for (read in reads) {
            val table = read.plan.request
            val index = rowIndex(table)
            val kinds = table.columns.associate { it.name to it.kind }
            val missing = ArrayList<MissingParent>()
            for (fk in table.foreignKeys) {
                if (request.tables.any { it.schema == fk.refSchema && it.name == fk.refTable }) continue
                val tuples = LinkedHashMap<List<Any?>, List<Any?>>()
                for (change in read.changes) {
                    val after = when (change) {
                        is Insert -> change.after
                        is Update -> change.after
                        is Delete -> continue
                    }
                    val tuple = fk.columns.map { after[index.getValue(it)] }
                    if (tuple.any { it == null }) continue
                    tuples.putIfAbsent(keyId(tuple), tuple)
                }
                if (tuples.isEmpty()) continue
                val parentSchema = if (fk.refSchema == request.sourceSchema) request.targetSchema else fk.refSchema
                val found = HashSet<List<Any?>>()
                for (chunk in tuples.values.chunked(BATCH_SIZE)) {
                    target.prepareStatement(dialect.refLookup(parentSchema, fk.refTable, fk.refColumns, chunk.size)).use { ps ->
                        var position = 1
                        for (tuple in chunk) tuple.forEachIndexed { i, v -> bind(ps, position++, v, kinds.getValue(fk.columns[i])) }
                        ps.executeQuery().use { rs ->
                            while (rs.next()) found.add(keyId(List(fk.refColumns.size) { rs.getObject(it + 1) }))
                        }
                    }
                }
                val count = tuples.keys.count { it !in found }
                if (count > 0) missing.add(MissingParent(fk.columns, fk.refTable, count))
            }
            if (missing.isNotEmpty()) result[table.name] = missing
        }
        return result
    }

    private fun checkParents(preview: Preview) {
        for (table in preview.tables) {
            val missing = table.missingParents.firstOrNull() ?: continue
            throw SyncStopException(Reason.MISSING_PARENT, "${table.table} -> ${missing.refTable}")
        }
    }

    // Collisions

    /**
     * Looks up on the target the values of every other unique key of the inserts, so that no insert reaches the
     * database to fail on a unique key. A key with a NULL value is skipped (NULLs never collide), and so is a key with
     * a column the insert leaves out. A hit on the natural key of a table matched by its primary key is an
     * [Reason.ID_DRIFT]; any other hit is a [Reason.COLLISION]. The detail names the columns, never the values.
     */
    private fun checkUniqueKeys(target: Connection, reads: List<Read>) {
        for (read in reads) {
            val table = read.plan.target
            val inserts = read.changes.filterIsInstance<Insert>()
            if (inserts.isEmpty()) continue
            val index = rowIndex(table)
            val kinds = table.columns.associate { it.name to it.kind }
            val omit = omitted(table)
            // The natural key is looked up first, so a drift that also hits other unique keys reports ID_DRIFT.
            val natural = if (table.key.toSet() == table.primaryKey.toSet()) read.plan.request.naturalKey else null
            val ordered = if (natural == null) table.uniqueKeys
            else listOf(natural) + table.uniqueKeys.filter { it.toSet() != natural.toSet() }
            for (unique in ordered) {
                if (unique.any { it in omit || it !in kinds }) continue
                val tuples = LinkedHashMap<List<Any?>, List<Any?>>()
                for (insert in inserts) {
                    val tuple = unique.map { insert.after[index.getValue(it)] }
                    if (tuple.any { it == null }) continue
                    tuples.putIfAbsent(keyId(tuple), tuple)
                }
                var found = false
                for (chunk in tuples.values.chunked(BATCH_SIZE)) {
                    target.prepareStatement(dialect.refLookup(table.schema, table.name, unique, chunk.size)).use { ps ->
                        var position = 1
                        for (tuple in chunk) tuple.forEachIndexed { i, v -> bind(ps, position++, v, kinds.getValue(unique[i])) }
                        ps.executeQuery().use { rs -> if (rs.next()) found = true }
                    }
                    if (found) break
                }
                if (!found) continue
                val columns = unique.joinToString(", ")
                if (table.key.toSet() == table.primaryKey.toSet() && unique.toSet() == read.plan.request.naturalKey?.toSet()) {
                    throw SyncStopException(Reason.ID_DRIFT, columns)
                }
                throw SyncStopException(Reason.COLLISION, "${read.plan.request.name}: $columns")
            }
        }
    }

    private fun checkCollisions(target: Connection, reads: List<Read>) {
        for (read in reads) {
            val table = read.plan.target
            val keys = read.changes.filterIsInstance<Insert>().map { it.key }
            if (keys.isEmpty()) continue
            val kinds = table.key.map { name -> table.columns.first { it.name == name }.kind }
            var found = 0
            for (chunk in keys.chunked(BATCH_SIZE)) {
                target.prepareStatement(dialect.keyLookup(table, chunk.size)).use { ps ->
                    var index = 1
                    for (key in chunk) key.forEachIndexed { i, v -> bind(ps, index++, v, kinds[i]) }
                    ps.executeQuery().use { rs -> while (rs.next()) found++ }
                }
            }
            if (found > 0) throw SyncStopException(Reason.COLLISION, "${read.plan.request.name}: $found")
        }
    }

    // Writing

    /** One write: inserts and updates of the tables parents first, then the deletes of the tables children first. */
    private class Op(val plan: Plan, val change: Change)

    /**
     * Tables parents first for inserts and updates, children first for deletes. Inside a table that references itself
     * the inserts put a referenced row before the rows that reference it and the deletes do the reverse, so every
     * statement finds its parent; the undo script, written in the reverse order, stays valid too.
     */
    private fun writeOrder(reads: List<Read>): List<Op> {
        val ops = ArrayList<Op>()
        for (read in reads) {
            val table = read.plan.request
            selfOrder(table, read.changes.filterIsInstance<Insert>(), { it.after }, parentsFirst = true)
                .forEach { ops.add(Op(read.plan, it)) }
            read.changes.filterIsInstance<Update>().forEach { ops.add(Op(read.plan, it)) }
        }
        for (read in reads.asReversed()) {
            val table = read.plan.request
            selfOrder(table, read.changes.filterIsInstance<Delete>(), { it.before }, parentsFirst = false)
                .forEach { ops.add(Op(read.plan, it)) }
        }
        return ops
    }

    /** The foreign keys of [table] whose parent is [table] itself. */
    private fun selfKeys(table: SyncTable): List<SyncForeignKey> =
        table.foreignKeys.filter { it.refSchema == table.schema && it.refTable == table.name }

    /**
     * Orders [rows] of one table along its self-referencing foreign keys: a row whose key values another row of
     * [rows] references comes before it when [parentsFirst], after it otherwise. Rows without such a link keep their
     * order. A row that references itself needs no order. Rows that reference each other in a loop cannot be written
     * one statement at a time and stop with FK_CYCLE naming the table.
     */
    private fun <C : Change> selfOrder(table: SyncTable, rows: List<C>, values: (C) -> List<Any?>, parentsFirst: Boolean): List<C> {
        val fks = selfKeys(table)
        if (fks.isEmpty() || rows.size < 2) return rows
        val index = rowIndex(table)
        // after[x]: the rows that may be written only once row x is written.
        val after = Array(rows.size) { ArrayList<Int>(0) }
        val waiting = IntArray(rows.size)
        for (fk in fks) {
            if ((fk.columns + fk.refColumns).any { it !in index }) continue
            val byRef = HashMap<List<Any?>, Int>()
            rows.forEachIndexed { i, row ->
                val ref = fk.refColumns.map { values(row)[index.getValue(it)] }
                if (ref.none { it == null }) byRef.putIfAbsent(keyId(ref), i)
            }
            rows.forEachIndexed { child, row ->
                val tuple = fk.columns.map { values(row)[index.getValue(it)] }
                if (tuple.any { it == null }) return@forEachIndexed
                val parent = byRef[keyId(tuple)] ?: return@forEachIndexed
                if (parent == child) return@forEachIndexed
                if (parentsFirst) after[parent].add(child) else after[child].add(parent)
            }
        }
        // waiting[y]: how many rows y still waits for.
        for (released in after) for (y in released) waiting[y]++
        val ready = java.util.PriorityQueue<Int>()
        rows.indices.filter { waiting[it] == 0 }.forEach { ready.add(it) }
        val order = ArrayList<C>(rows.size)
        while (ready.isNotEmpty()) {
            val x = ready.poll()
            order.add(rows[x])
            for (y in after[x]) if (--waiting[y] == 0) ready.add(y)
        }
        if (order.size < rows.size) throw SyncStopException(Reason.FK_CYCLE, "${table.schema}.${table.name}")
        return order
    }

    private fun write(target: Connection, ops: List<Op>) {
        val batch = Batcher(target)
        for (op in ops) {
            val table = op.plan.target
            val change = op.change
            val index = rowIndex(table)
            val kinds = table.columns.associate { it.name to it.kind }
            when (change) {
                is Insert -> {
                    val omit = omitted(table)
                    val written = table.columns.filter { it.writable && it.name !in omit }
                    batch.add(table, dialect.insert(table, omit), written.map { change.after[index.getValue(it.name)] to it.kind })
                }
                is Update -> {
                    val columns = change.changed + carried(table, change.changed)
                    batch.add(
                        table,
                        dialect.update(table, columns),
                        columns.map { change.after[index.getValue(it)] to kinds.getValue(it) } +
                            table.key.mapIndexed { i, name -> change.key[i] to kinds.getValue(name) },
                    )
                }
                is Delete -> batch.add(
                    table,
                    dialect.delete(table),
                    table.key.mapIndexed { i, name -> change.key[i] to kinds.getValue(name) },
                )
            }
        }
        batch.flush()
    }

    /**
     * The columns an insert does not write: the primary key columns, which are left to the target when the match key
     * is another one, and the columns kept on the target.
     */
    private fun omitted(table: SyncTable): Set<String> =
        (if (table.key.toSet() == table.primaryKey.toSet()) emptySet() else table.primaryKey.toSet()) + table.keepTarget

    /**
     * The writable columns an update writes with the source values besides the changed ones: not in the key, not
     * compared and not omitted (for example the timestamps left out of the comparison).
     */
    private fun carried(table: SyncTable, changed: List<String>): List<String> {
        val omit = omitted(table)
        return table.columns
            .filter { it.writable && it.name !in table.key && it.name !in table.compare && it.name !in omit }
            .map { it.name }
            .filter { it !in changed }
    }

    /** JDBC batches of [BATCH_SIZE] consecutive statements with the same SQL; every statement must hit one row. */
    private inner class Batcher(private val connection: Connection) {
        private var sql: String? = null
        private var table: SyncTable? = null
        private var statement: PreparedStatement? = null
        private var pending = 0

        fun add(table: SyncTable, sql: String, values: List<Pair<Any?, ColumnKind>>) {
            if (sql != this.sql) flush()
            if (statement == null) {
                statement = connection.prepareStatement(sql)
                this.sql = sql
                this.table = table
            }
            val ps = statement!!
            values.forEachIndexed { i, (value, kind) -> bind(ps, i + 1, value, kind) }
            ps.addBatch()
            if (++pending >= BATCH_SIZE) flush()
        }

        fun flush() {
            val ps = statement ?: return
            try {
                if (pending > 0) {
                    val counts = ps.executeBatch()
                    if (counts.any { it != 1 && it != Statement.SUCCESS_NO_INFO }) {
                        throw IllegalStateException("A write on ${table!!.name} did not hit exactly one row")
                    }
                }
            } finally {
                ps.close()
                statement = null
                sql = null
                pending = 0
            }
        }
    }

    private fun bind(ps: PreparedStatement, index: Int, value: Any?, kind: ColumnKind) = dialect.bind(ps, index, value, kind)

    /** Index of each column in a row: the JSON columns point at their appended original text. */
    private fun rowIndex(table: SyncTable): Map<String, Int> {
        val json = table.columns.filter { it.kind == ColumnKind.JSON }.map { it.name }
        return table.columns.mapIndexed { i, c ->
            c.name to if (c.kind == ColumnKind.JSON) table.columns.size + json.indexOf(c.name) else i
        }.toMap()
    }

    // Undo

    private fun writeUndo(undoDir: Path, request: SyncRequest, clock: Clock, ops: List<Op>): Path {
        // Every statement is built before the file exists, so a literal that cannot be rendered leaves no file.
        val statements = ops.asReversed().map { undoStatement(it) }
        val posix = "posix" in undoDir.fileSystem.supportedFileAttributeViews()
        if (posix) {
            Files.createDirectories(undoDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } else {
            Files.createDirectories(undoDir)
        }
        val name = LocalDateTime.now(clock).format(FILE_STAMP) + "_" +
            request.targetId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".sql.gz"
        val path = undoDir.resolve(name)
        if (posix) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } else {
            Files.createFile(path)
        }
        try {
            BufferedWriter(OutputStreamWriter(GZIPOutputStream(Files.newOutputStream(path)), Charsets.UTF_8)).use { out ->
                val header = dialect.undoScriptHeader()
                if (header.isNotEmpty()) out.write(header + "\n")
                for (statement in statements) out.write(statement + ";\n")
                val footer = dialect.undoScriptFooter()
                if (footer.isNotEmpty()) out.write(footer + "\n")
                out.flush()
            }
        } catch (e: Throwable) {
            runCatching { Files.deleteIfExists(path) }
            throw e
        }
        return path
    }

    private fun undoStatement(op: Op): String {
        val table = op.plan.target
        val index = rowIndex(table)
        val kinds = table.columns.associate { it.name to it.kind }
        fun key(change: Change) = table.key.mapIndexed { i, name -> dialect.literal(change.key[i], kinds.getValue(name)) }
        return when (val change = op.change) {
            is Insert -> inline(dialect.delete(table), key(change))
            is Update -> inline(
                dialect.update(table, change.changed + carried(table, change.changed)),
                (change.changed + carried(table, change.changed)).map { dialect.literal(change.before[index.getValue(it)], kinds.getValue(it)) } + key(change),
            )
            is Delete -> inline(
                dialect.insert(table, emptySet()),
                table.columns.filter { it.writable }.map { dialect.literal(change.before[index.getValue(it.name)], it.kind) },
            )
        }
    }

    /** Replaces the `?` markers of [sql] in order, skipping any inside a quoted identifier or string. */
    private fun inline(sql: String, literals: List<String>): String {
        val out = StringBuilder()
        var quote: Char? = null
        var next = 0
        for (c in sql) {
            when {
                quote != null -> {
                    out.append(c)
                    if (c == quote) quote = null
                }
                c == '"' || c == '`' || c == '\'' -> {
                    quote = c
                    out.append(c)
                }
                c == '?' -> out.append(literals[next++])
                else -> out.append(c)
            }
        }
        check(next == literals.size) { "The statement has $next markers for ${literals.size} values" }
        return out.toString()
    }

    // Connection handling

    private fun isLockTimeout(e: Throwable): Boolean {
        var cause: Throwable? = e
        var depth = 0
        while (cause != null && depth++ < 10) {
            if (cause is SQLException && dialect.isLockTimeout(cause)) return true
            cause = cause.cause
        }
        return false
    }
}
