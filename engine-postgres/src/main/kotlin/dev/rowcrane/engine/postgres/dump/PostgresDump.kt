package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.Completeness
import dev.rowcrane.engine.core.dump.DataOrder
import dev.rowcrane.engine.core.dump.DumpCancelledException
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpFile
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpProgress
import dev.rowcrane.engine.core.dump.DumpResult
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.ExtensionDef
import dev.rowcrane.engine.core.model.SchemaDef
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.postgres.PostgresCopy
import dev.rowcrane.engine.postgres.PostgresDdlRenderer
import dev.rowcrane.engine.postgres.PostgresIntrospector
import java.io.OutputStream
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Instant

/**
 * Writes a PostgreSQL dump: one `REPEATABLE READ` read-only snapshot, plain SQL in gzip, restorable with
 * `psql`. Owners and grants are left out.
 */
public object PostgresDump {

    private const val QUERY_CANCELED = "57014"
    private const val PROGRESS_BYTES = 64 * 1024
    private const val DROPPED_FOREIGN_KEY = "-- dropped-foreign-key: "
    private const val DATA_ORDER_CYCLE = "-- data-order-cycle: "

    /**
     * Settings the dumping session pins, as `pg_dump` does, so that no setting of the server or the database changes
     * how values are written or stops a long `COPY`. The previous values come back when the dump ends.
     */
    private val SESSION_PINS = listOf(
        "search_path" to "",
        "DateStyle" to "ISO",
        "IntervalStyle" to "postgres",
        "statement_timeout" to "0",
        "lock_timeout" to "0",
        "idle_in_transaction_session_timeout" to "0",
        "extra_float_digits" to "3",
    )

    private val SET_LINES = listOf(
        "SET client_encoding = 'UTF8';",
        "SET standard_conforming_strings = on;",
        "SET check_function_bodies = false;",
        "SET search_path = '';",
    )

    /**
     * Dumps [database] through [connection] into the new file [out].
     *
     * The connection belongs to the caller and is never closed; its auto-commit, isolation, read-only and
     * `search_path` state are restored when the dump ends, as are the session settings the dump pins (`DateStyle`,
     * `IntervalStyle`, the timeouts, `extra_float_digits`). The transaction always ends with a rollback.
     *
     * The `COPY` blocks follow the foreign keys, parents before children; tables in a foreign-key cycle keep the
     * model order and are listed in the header (`-- data-order-cycle:`). Tables, views and sequences that belong to
     * an extension are left out: `CREATE EXTENSION` recreates them. A partial dump keeps the sequences that the
     * defaults of its tables use.
     *
     * [producer] is the version of the program that writes the dump; it goes into the header as `rowcrane-version`.
     *
     * Content [DumpContent.STRUCTURE] writes no `COPY` block and no sequence value (a restored structure starts with
     * fresh sequences); [DumpContent.DATA] writes only the `COPY` blocks and the sequence values.
     *
     * @throws dev.rowcrane.engine.core.dump.DumpUnsupportedException when the census finds an unsupported object;
     *   no file is created.
     * @throws java.nio.file.FileAlreadyExistsException when [out] exists; the existing file is left alone.
     * @throws DumpCancelledException when [cancel] was observed; the partial file is deleted.
     */
    public fun dump(
        connection: Connection,
        database: String,
        options: DumpOptions,
        out: Path,
        progress: DumpProgress,
        cancel: CancelToken,
        clock: Clock,
        producer: String,
    ): DumpResult {
        val savedReadOnly = connection.isReadOnly
        val savedIsolation = connection.transactionIsolation
        val savedAutoCommit = connection.autoCommit
        val savedSettings = ArrayList<Pair<String, String>>()
        val watcher = CancelWatcher(connection, cancel, "rowcrane-dump-cancel")
        try {
            connection.isReadOnly = true
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            connection.autoCommit = false
            for ((name, value) in SESSION_PINS) {
                singleString(connection, "SELECT current_setting(?)", name)?.let { savedSettings.add(name to it) }
                singleString(connection, "SELECT set_config(?, ?, false)", name, value)
            }
            watcher.start()
            return try {
                write(connection, database, options, out, progress, cancel, clock, producer, watcher)
            } catch (e: SQLException) {
                if (e.sqlState == QUERY_CANCELED && cancel.cancelled) {
                    throw DumpCancelledException().also { it.addSuppressed(e) }
                }
                throw e
            }
        } finally {
            watcher.stop()
            // Fixed order; a failing step never skips the next. The rollback also reverts a session setting made
            // inside the transaction, so the first step only matters when it succeeds (it fails on an aborted one).
            val steps = savedSettings.reversed().map { (name, value) ->
                { singleString(connection, "SELECT set_config(?, ?, false)", name, value); Unit }
            } + listOf<() -> Unit>(
                { connection.rollback() },
                { connection.autoCommit = savedAutoCommit },
                { connection.transactionIsolation = savedIsolation },
                { connection.isReadOnly = savedReadOnly },
            )
            for (step in steps) {
                try {
                    step()
                } catch (_: SQLException) {
                    // The dump's own outcome is reported; a connection that cannot be restored fails for its owner.
                }
            }
        }
    }

    private fun write(
        connection: Connection,
        database: String,
        options: DumpOptions,
        out: Path,
        progress: DumpProgress,
        cancel: CancelToken,
        clock: Clock,
        producer: String,
        watcher: CancelWatcher,
    ): DumpResult {
        val started = clock.millis()
        val target = Target(
            id = "rowcrane-dump",
            displayName = database,
            engine = Engine.POSTGRESQL,
            safety = SafetyMetadata(readOnly = true),
            database = database,
        )
        // Never closed: closing the session closes the caller's connection.
        val session = JdbcDbSession(target, connection)
        progress.phase("structure")
        val fullModel = PostgresDumpCatalog.withoutExtensionMembers(session, PostgresIntrospector(session).introspect())
        Completeness.check(PostgresDumpCatalog.census(session, fullModel))
        val selected = options.tables
        val droppedForeignKeys = ArrayList<String>()
        val extensions = PostgresDumpCatalog.extensions(session)
        val model = if (selected == null) fullModel else restrict(fullModel, selected, droppedForeignKeys, extensions, options.keepForeignKeysToUnselected)
        val viewOrder = PostgresDumpCatalog.viewOrder(session, model)
        val sections = PostgresDdlRenderer.dumpSections(model, extensions, DdlStyle.CLEAN, viewOrder)
        val sequences = model.schemas.flatMap { it.sequences }
        val withStructure = options.content != DumpContent.DATA
        val withData = options.content != DumpContent.STRUCTURE
        val allTables = model.schemas.flatMap { it.tables }
        val byRef = allTables.associateBy { TableRef(it.schema, it.name) }
        val ordering = DataOrder.sort(
            allTables.map { TableRef(it.schema, it.name) },
            allTables.associate { t ->
                TableRef(t.schema, t.name) to t.foreignKeys.map { TableRef(it.refSchema, it.refTable) }.toSet()
            },
        )
        val dataTables = if (withData) {
            ordering.order.filter { it !in options.dataExcluded }.map { byRef.getValue(it) }
        } else {
            emptyList()
        }
        val cycleTables = if (withData) ordering.cycle.filter { it !in options.dataExcluded } else emptyList()
        val sequenceValues = if (withData) {
            PostgresDumpCatalog.sequenceValues(session, sequences) + PostgresDumpCatalog.identityValues(session, model)
        } else {
            emptyList()
        }
        val comments = commentBlock(
            producer = producer,
            serverVersion = connection.metaData.databaseProductVersion,
            database = database,
            created = Instant.ofEpochMilli(clock.millis()),
            content = options.content,
            objectCounts = linkedMapOf(
                "schemas" to model.schemas.size,
                "extensions" to extensions.size,
                "tables" to model.schemas.sumOf { it.tables.size },
                "views" to model.schemas.sumOf { it.views.size },
                "sequences" to sequences.size,
            ),
            cycleTables = cycleTables,
            droppedForeignKeys = droppedForeignKeys,
        )
        checkCancelled(cancel)

        // A FileAlreadyExistsException leaves here before any output exists: nothing to abort.
        val output = DumpFile.open(out)
        var succeeded = false
        try {
            val stream = output.stream
            writeText(stream, comments)
            writeText(stream, "\n" + SET_LINES.joinToString("\n") + "\n")
            if (withStructure && sections.preData.isNotEmpty()) writeText(stream, "\n" + sections.preData)

            var rows = 0L
            if (dataTables.isNotEmpty()) progress.phase("data")
            dataTables.forEachIndexed { index, table ->
                checkCancelled(cancel)
                val columns = table.columns.filter { it.generated == null }.map { it.name }
                progress.table("${table.schema}.${table.name}", index + 1, dataTables.size)
                // No column list when nothing is copyable: a COPY without one skips generated columns and carries one
                // empty line per row of a zero-column table, as pg_dump does.
                rows += copyTable(connection, table, columns.ifEmpty { null }, stream, progress, watcher)
            }
            if (sequenceValues.isNotEmpty()) writeText(stream, "\n" + sequenceValues.joinToString("\n") + "\n")

            checkCancelled(cancel)
            if (withStructure && sections.postData.isNotEmpty()) {
                progress.phase("constraints")
                writeText(stream, "\n" + sections.postData)
            }
            val bytes = output.finish()
            // Data only: the file has no structure, so a table without data is not in it.
            val inFile = if (options.content == DumpContent.DATA) dataTables.size else allTables.size
            val result = DumpResult(out, bytes, inFile, dataTables.size, rows, clock.millis() - started)
            succeeded = true
            return result
        } finally {
            if (!succeeded) output.abort()
        }
    }

    private fun copyTable(
        connection: Connection,
        table: TableDef,
        columns: List<String>?,
        stream: OutputStream,
        progress: DumpProgress,
        watcher: CancelWatcher,
    ): Long {
        val ref = TableRef(table.schema, table.name)
        writeText(stream, "\nCOPY ${PostgresCopy.target(ref, columns)} FROM stdin;\n")
        val counting = ProgressStream(stream, progress)
        val rows = watcher.running { PostgresCopy.copyOut(connection, ref, counting, columns) }
        counting.flushProgress()
        writeText(stream, "\\.\n")
        progress.rows(rows)
        return rows
    }

    /**
     * Keeps only [selected] tables, the sequences they own, the sequences their defaults use (any schema, owned or
     * not) and the foreign keys between them, and with `keepForeignKeysToUnselected` also their foreign keys towards
     * tables that are not kept; views are left out. A kept sequence owned by a table that is not kept
     * loses its owner. The schema of every dumped extension (other than `public` and `pg_catalog`) stays, without
     * objects, so its `CREATE SCHEMA` precedes the `CREATE EXTENSION`.
     */
    private fun restrict(
        model: SchemaModel,
        selected: Set<TableRef>,
        dropped: MutableList<String>,
        extensions: List<ExtensionDef>,
        keepForeignKeysToUnselected: Boolean,
    ): SchemaModel {
        val extensionSchemas = extensions.map { it.schema }.filter { it != "public" && it != "pg_catalog" }.toSet()
        fun isSelected(schema: String, name: String) = TableRef(schema, name) in selected
        val kept = model.schemas.flatMap { s -> s.tables.filter { isSelected(it.schema, it.name) } }
            .map { it.schema to it.name }.toSet()
        val used = model.schemas.flatMap { it.tables }
            .filter { (it.schema to it.name) in kept }
            .flatMap { t -> t.columns.mapNotNull { it.default } }
            .flatMap { SequenceReferences.referenced(it) }
            .toSet()
        val schemas = model.schemas.mapNotNull { s ->
            val sequences = s.sequences.filter { sequence ->
                (sequence.schema to sequence.name) in used ||
                    sequence.ownedBy?.let { (it.schema to it.table) in kept } == true
            }.map { sequence ->
                val owner = sequence.ownedBy
                if (owner == null || (owner.schema to owner.table) in kept) sequence else sequence.copy(ownedBy = null)
            }
            val tables = s.tables.filter { (it.schema to it.name) in kept }.map { t ->
                val (keep, drop) = t.foreignKeys.partition { keepForeignKeysToUnselected || (it.refSchema to it.refTable) in kept }
                drop.forEach { dropped.add(it.name) }
                t.copy(foreignKeys = keep)
            }
            if (tables.isEmpty() && sequences.isEmpty() && s.name !in extensionSchemas) {
                null
            } else {
                SchemaDef(
                    name = s.name,
                    owner = s.owner,
                    comment = s.comment,
                    tables = tables,
                    views = emptyList(),
                    sequences = sequences,
                )
            }
        }
        return SchemaModel(schemas)
    }

    private fun checkCancelled(cancel: CancelToken) {
        if (cancel.cancelled) throw DumpCancelledException()
    }

    private fun writeText(stream: OutputStream, text: String) {
        stream.write(text.toByteArray(Charsets.UTF_8))
    }

    /**
     * The only place that writes the header and the comment lines of the dump. Every text that comes from the server
     * (database, server version, table and constraint names) goes through [plain]: outside a quoted SQL literal a
     * line break in it would start a new line that `psql` reads as SQL or as a meta-command on the restoring machine.
     */
    private fun commentBlock(
        producer: String,
        serverVersion: String,
        database: String,
        created: Instant,
        content: DumpContent,
        objectCounts: Map<String, Int>,
        cycleTables: List<TableRef>,
        droppedForeignKeys: List<String>,
    ): String {
        val header = DumpHeader(
            rowcraneVersion = plain(producer),
            engine = Engine.POSTGRESQL,
            serverVersion = plain(serverVersion),
            database = plain(database),
            createdUtc = created,
            content = content,
            ownersAndGrants = false,
            masked = false,
            objectCounts = objectCounts,
        )
        return buildString {
            append(header.render())
            cycleTables.forEach { append(DATA_ORDER_CYCLE).append(plain("${it.schema}.${it.name}")).append('\n') }
            droppedForeignKeys.forEach { append(DROPPED_FOREIGN_KEY).append(plain(it)).append('\n') }
        }
    }

    /** [text] with CR, LF and every other control character replaced by `?`. */
    private fun plain(text: String): String =
        buildString(text.length) { for (ch in text) append(if (Character.isISOControl(ch)) '?' else ch) }

    private fun singleString(connection: Connection, sql: String, vararg parameters: String): String? =
        connection.prepareStatement(sql).use { statement ->
            parameters.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    /** Counts the bytes that pass and reports them to [progress] for every 64 KiB. */
    private class ProgressStream(private val delegate: OutputStream, private val progress: DumpProgress) : OutputStream() {
        private var pending = 0L

        override fun write(b: Int) {
            delegate.write(b)
            add(1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            add(len.toLong())
        }

        override fun flush() = delegate.flush()

        fun flushProgress() {
            if (pending > 0) progress.bytes(pending)
            pending = 0
        }

        private fun add(count: Long) {
            pending += count
            if (pending >= PROGRESS_BYTES) flushProgress()
        }
    }
}
