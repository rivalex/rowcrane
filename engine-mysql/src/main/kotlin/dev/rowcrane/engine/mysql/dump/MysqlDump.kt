package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.Version
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.Completeness
import dev.rowcrane.engine.core.dump.DumpCancelledException
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpFile
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpProgress
import dev.rowcrane.engine.core.dump.DumpResult
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.mysql.MysqlDdlRenderer
import dev.rowcrane.engine.mysql.MysqlIdentifiers
import dev.rowcrane.engine.mysql.MysqlIntrospector
import dev.rowcrane.engine.mysql.MysqlLiterals
import java.io.OutputStream
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock
import java.time.Instant

/**
 * Writes a MySQL dump: one `START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY`, plain SQL in
 * gzip, restorable with the `mysql` client into a database of any name.
 */
public object MysqlDump {

    private const val PROGRESS_BYTES = 64 * 1024
    private const val CANCEL_ROWS = 1_000
    private const val RESTORE_LINE = "-- Restore with the mysql client: mysql --default-character-set=utf8mb4 <database>"
    private const val SNAPSHOT_EXCLUDED = "-- snapshot-excluded: "
    private const val GZIP_LEVEL = 1

    private val SET_LINES = listOf(
        "SET NAMES utf8mb4;",
        "SET TIME_ZONE='+00:00';",
        "SET SQL_MODE='NO_AUTO_VALUE_ON_ZERO';",
        "SET FOREIGN_KEY_CHECKS=0;",
        "SET UNIQUE_CHECKS=0;",
    )

    private val END_LINES = listOf(
        "SET FOREIGN_KEY_CHECKS=1;",
        "SET UNIQUE_CHECKS=1;",
    )

    /**
     * Dumps [database] through [connection] into the new file [out], with the contract of
     * `PostgresDump.dump`: the census runs before the file exists, an existing file
     * is never touched, a cancelled or failed dump deletes its partial file, and the connection's state is restored
     * in every outcome. The connection belongs to the caller and is never closed.
     *
     * The dump pins the session to `time_zone` `+00:00` and `SET NAMES utf8mb4`, and from MySQL 8.0 to
     * `information_schema_stats_expiry` 0 (an exact `AUTO_INCREMENT` counter). Auto-commit, isolation level,
     * read-only state, catalog and every pinned variable (`time_zone`, `character_set_client`,
     * `character_set_connection`, `character_set_results`, `collation_connection`,
     * `information_schema_stats_expiry`) are restored when the dump ends. The transaction always ends with a rollback.
     *
     * Tables are written in name order, data first, then the unique and secondary indexes, the foreign keys and the
     * views in dependency order. No statement names the source database and no object name or value is ever written
     * in a comment. Tables of another engine than InnoDB are not covered by the snapshot: their names are in
     * [DumpResult.warnings] and their number in the header.
     *
     * [producer] is the version of the program that writes the dump; it goes into the header as `rowcrane-version`.
     * Content [DumpContent.STRUCTURE] writes no `INSERT` and no `AUTO_INCREMENT` counter; [DumpContent.DATA] writes
     * only the `INSERT` statements and, per table, `ALTER TABLE ... AUTO_INCREMENT=<n>`.
     *
     * @throws dev.rowcrane.engine.core.dump.DumpUnsupportedException when the census finds an unsupported object;
     *   no file is created.
     * @throws java.nio.file.FileAlreadyExistsException when [out] exists; the existing file is left alone.
     * @throws DumpCancelledException when [cancel] was observed; the partial file is deleted.
     * @throws IllegalArgumentException when [database] does not exist.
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
        val savedAutoCommit = connection.autoCommit
        val savedIsolation = connection.transactionIsolation
        val savedReadOnly = connection.isReadOnly
        val savedCatalog = connection.catalog
        var restoreVariables: String? = null
        val watcher = MysqlCancelWatcher(cancel, "rowcrane-dump-cancel")
        try {
            val serverVersion = singleString(connection, "SELECT VERSION()")!!
            val statsExpiry = Version.parse(serverVersion).major >= 8
            restoreVariables = savedVariables(connection, statsExpiry)
            connection.autoCommit = false
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            execute(connection, "SET time_zone = '+00:00'")
            execute(connection, "SET NAMES utf8mb4")
            if (statsExpiry) execute(connection, "SET SESSION information_schema_stats_expiry = 0")
            execute(connection, "START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
            watcher.start()
            return try {
                write(connection, database, options, out, progress, cancel, clock, producer, serverVersion, watcher)
            } catch (e: SQLException) {
                if (cancel.cancelled) throw DumpCancelledException().also { it.addSuppressed(e) }
                throw e
            }
        } finally {
            watcher.stop()
            // Fixed order; a failing step never skips the next. The session variables are not transactional, so they
            // are set back after the rollback.
            val steps = buildList<() -> Unit> {
                add { connection.rollback() }
                restoreVariables?.let { sql -> sql.split(VARIABLE_SEPARATOR).forEach { statement -> add { execute(connection, statement) } } }
                add { connection.autoCommit = savedAutoCommit }
                add { connection.transactionIsolation = savedIsolation }
                add { if (connection.isReadOnly != savedReadOnly) connection.isReadOnly = savedReadOnly }
                add { if (connection.catalog != savedCatalog) connection.catalog = savedCatalog }
            }
            for (step in steps) {
                try {
                    step()
                } catch (_: SQLException) {
                    // The dump's own outcome is reported; a connection that cannot be restored fails for its owner.
                }
            }
        }
    }

    private const val VARIABLE_SEPARATOR = "\u0000"

    /**
     * The `SET` statements (joined by [VARIABLE_SEPARATOR]) that put back what the dump pins: the time zone and the
     * client character set variables, and from 8.0 the statistics expiry.
     */
    private fun savedVariables(connection: Connection, statsExpiry: Boolean): String {
        val names = listOf("time_zone", "character_set_client", "character_set_connection", "character_set_results", "collation_connection")
        val values = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT " + names.joinToString(", ") { "@@session.$it" }).use { rs ->
                check(rs.next())
                names.indices.map { rs.getString(it + 1) }
            }
        }
        fun literal(value: String?): String = if (value == null) "NULL" else MysqlLiterals.quote(value)
        // character_set_connection before collation_connection: setting the collation sets the character set too.
        val statements = arrayListOf("SET " + names.indices.joinToString(", ") { "${names[it]} = ${literal(values[it])}" })
        if (statsExpiry) {
            val expiry = singleString(connection, "SELECT @@session.information_schema_stats_expiry")
            if (expiry != null) statements.add("SET SESSION information_schema_stats_expiry = ${expiry.toLong()}")
        }
        return statements.joinToString(VARIABLE_SEPARATOR)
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
        serverVersion: String,
        watcher: MysqlCancelWatcher,
    ): DumpResult {
        val started = clock.millis()
        val target = Target(
            id = "rowcrane-dump",
            displayName = database,
            engine = Engine.MYSQL,
            safety = SafetyMetadata(readOnly = true),
            database = database,
        )
        // Never closed: closing the session closes the caller's connection.
        val session = JdbcDbSession(target, connection)
        progress.phase("structure")
        val schema = MysqlIntrospector(session).introspect(setOf(database)).schemas.firstOrNull()
            ?: throw IllegalArgumentException("Database not found")
        val schemaName = schema.name
        val ignoreCase = MysqlDumpCatalog.ignoresCase(session)
        val otherDatabases = MysqlDumpCatalog.otherDatabases(session, schemaName, ignoreCase)
        val viewTexts = schema.views.associate {
            it.name to MysqlViewText.stripDatabase(it.query, schemaName, otherDatabases, ignoreCase)
        }
        Completeness.check(
            (
                MysqlDumpCatalog.objectFindings(session, schemaName) +
                    MysqlDumpCatalog.modelFindings(schema.tables, viewTexts.mapValues { it.value.foreign }, ignoreCase)
                ).distinct(),
        )

        val selected = options.tables
        val withStructure = options.content != DumpContent.DATA
        val withData = options.content != DumpContent.STRUCTURE
        fun ref(name: String) = TableRef(database, name)
        val chosen = schema.tables.sortedBy { it.name }.filter { selected == null || ref(it.name) in selected }
        val chosenNames = chosen.map { it.name }
        val tables = chosen.map { table ->
            val keep = selected == null || options.keepForeignKeysToUnselected
            table.copy(
                foreignKeys = table.foreignKeys.filter { fk -> keep || chosenNames.any { it.equals(fk.refTable, ignoreCase) } },
            )
        }
        val dataTables = if (withData) tables.filter { ref(it.name) !in options.dataExcluded } else emptyList()
        val counters = if (withData) MysqlDumpCatalog.autoIncrements(session, schemaName) else emptyMap()
        val counterTables = dataTables.map { it.name }.toSet()
        val inCreate = options.content == DumpContent.STRUCTURE_AND_DATA
        val rendered = if (withStructure) {
            tables.map { MysqlDdlRenderer.dumpTable(it, if (inCreate && it.name in counterTables) counters[it.name] else null) }
        } else {
            emptyList()
        }
        val views = if (withStructure && selected == null) {
            val order = MysqlDumpCatalog.viewOrder(
                schema.views.sortedBy { it.name }.associate { it.name to viewTexts.getValue(it.name).text },
                ignoreCase,
            )
            val byName = schema.views.associateBy { it.name }
            order.map { name ->
                val view = byName.getValue(name)
                MysqlDumpCatalog.createView(
                    name = name,
                    algorithm = MysqlDumpCatalog.algorithm(session, schemaName, name),
                    security = view.security,
                    checkOption = view.checkOption,
                    text = viewTexts.getValue(name).text,
                )
            }
        } else {
            emptyList()
        }
        val outsideSnapshot = dataTables.filter { MysqlDumpCatalog.outsideSnapshot(it.engine) }.map { it.name }
        val comments = commentBlock(
            producer = producer,
            serverVersion = serverVersion,
            database = database,
            created = Instant.ofEpochMilli(clock.millis()),
            content = options.content,
            objectCounts = linkedMapOf("tables" to tables.size, "views" to views.size),
            snapshotExcluded = outsideSnapshot.size,
        )
        checkCancelled(cancel)

        // A FileAlreadyExistsException leaves here before any output exists: nothing to abort.
        val output = DumpFile.open(out, GZIP_LEVEL)
        var succeeded = false
        try {
            val stream = output.stream
            writeText(stream, comments)
            writeText(stream, "\n" + SET_LINES.joinToString("\n") + "\n")
            if (withStructure && rendered.isNotEmpty()) writeText(stream, "\n" + rendered.joinToString("\n") { it.create })

            var rows = 0L
            if (dataTables.isNotEmpty()) progress.phase("data")
            dataTables.forEachIndexed { index, table ->
                checkCancelled(cancel)
                progress.table(table.name, index + 1, dataTables.size)
                rows += copyTable(connection, schemaName, table, stream, progress, cancel, watcher)
            }
            if (!withStructure) {
                val counterLines = dataTables.mapNotNull { table ->
                    counters[table.name]?.let { "ALTER TABLE ${MysqlIdentifiers.quote(table.name)} AUTO_INCREMENT=$it;\n" }
                }
                if (counterLines.isNotEmpty()) writeText(stream, "\n" + counterLines.joinToString(""))
            }

            checkCancelled(cancel)
            if (withStructure) {
                val indexes = rendered.mapNotNull { it.addIndexes }
                val foreignKeys = tables.flatMap { table -> table.foreignKeys.map { MysqlDdlRenderer.dumpForeignKey(table, it) } }
                if (indexes.isNotEmpty() || foreignKeys.isNotEmpty()) {
                    progress.phase("indexes")
                    writeText(stream, "\n" + (indexes + foreignKeys).joinToString("\n"))
                }
                if (views.isNotEmpty()) {
                    progress.phase("views")
                    writeText(stream, "\n" + views.joinToString("\n"))
                }
            }
            writeText(stream, "\n" + END_LINES.joinToString("\n") + "\n")
            val bytes = output.finish()
            // Data only: the file has no structure, so a table without data is not in it.
            val inFile = if (options.content == DumpContent.DATA) dataTables.size else tables.size
            val result = DumpResult(out, bytes, inFile, dataTables.size, rows, clock.millis() - started, outsideSnapshot)
            succeeded = true
            return result
        } finally {
            if (!succeeded) output.abort()
        }
    }

    /** Writes the `INSERT` statements of [table] and returns the number of rows. */
    private fun copyTable(
        connection: Connection,
        schemaName: String,
        table: TableDef,
        stream: OutputStream,
        progress: DumpProgress,
        cancel: CancelToken,
        watcher: MysqlCancelWatcher,
    ): Long {
        // The value kind comes from DATA_TYPE: the driver reports TINYINT(1) as BIT, never use ResultSetMetaData.
        val dataTypes = dataTypes(connection, schemaName, table.name)
        val columns = table.columns.filter { it.generated == null }
        if (columns.isEmpty()) return 0
        val kinds = columns.map { MysqlDumpValues.kind(dataTypes.getValue(it.name)) }
        val columnList = columns.joinToString(", ") { MysqlIdentifiers.quote(it.name) }
        val head = "INSERT INTO ${MysqlIdentifiers.quote(table.name)} ($columnList) VALUES\n".toByteArray(Charsets.UTF_8)
        val sql = "SELECT $columnList FROM ${MysqlIdentifiers.quote(schemaName)}.${MysqlIdentifiers.quote(table.name)}"

        val counting = ProgressStream(stream, progress)
        val bound = MysqlStatementBound()
        val row = RowBuffer()
        var rows = 0L
        var reported = 0L
        var open = false
        connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY).use { statement ->
            statement.fetchSize = Integer.MIN_VALUE
            watcher.running(statement) {
                statement.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        row.reset()
                        row.write('('.code)
                        for (i in columns.indices) {
                            if (i > 0) row.write(','.code)
                            MysqlDumpValues.write(row, rs.getBytes(i + 1), kinds[i])
                        }
                        row.write(')'.code)
                        // The row counts with its parentheses and the comma that separates it from the next one.
                        if (bound.beginRow(row.size + 1)) {
                            if (open) counting.write(STATEMENT_END)
                            counting.write(head)
                            open = true
                        } else {
                            counting.write(ROW_SEPARATOR)
                        }
                        row.writeTo(counting)
                        rows++
                        if (rows % CANCEL_ROWS == 0L) {
                            progress.rows(rows - reported)
                            reported = rows
                            if (cancel.cancelled) {
                                // Without it, closing the streaming result set reads the rest of the table.
                                try {
                                    statement.cancel()
                                } catch (_: SQLException) {
                                    // The cancel is only there to stop the read early.
                                }
                                throw DumpCancelledException()
                            }
                        }
                    }
                }
            }
        }
        if (open) counting.write(STATEMENT_END)
        counting.flushProgress()
        if (rows > reported) progress.rows(rows - reported)
        // A cancelled read can end the result set without an error: never keep a table that stops early.
        checkCancelled(cancel)
        return rows
    }

    private val STATEMENT_END = ";\n".toByteArray(Charsets.US_ASCII)
    private val ROW_SEPARATOR = ",\n".toByteArray(Charsets.US_ASCII)

    /** `DATA_TYPE` of every column of the table, in `ORDINAL_POSITION` order. */
    private fun dataTypes(connection: Connection, schemaName: String, table: String): Map<String, String> {
        val sql = "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS " +
            "WHERE TABLE_SCHEMA = ${MysqlLiterals.nameValue(schemaName)} AND TABLE_NAME = ${MysqlLiterals.nameValue(table)} " +
            "ORDER BY ORDINAL_POSITION"
        val result = LinkedHashMap<String, String>()
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rs ->
                while (rs.next()) result[rs.getString(1)] = rs.getString(2)
            }
        }
        return result
    }

    private fun checkCancelled(cancel: CancelToken) {
        if (cancel.cancelled) throw DumpCancelledException()
    }

    private fun writeText(stream: OutputStream, text: String) {
        stream.write(text.toByteArray(Charsets.UTF_8))
    }

    /**
     * The only place that writes the header and the comment lines of the dump. Every text that comes from the server
     * (database, server version) goes through [plain]; no object name is ever written here.
     */
    private fun commentBlock(
        producer: String,
        serverVersion: String,
        database: String,
        created: Instant,
        content: DumpContent,
        objectCounts: Map<String, Int>,
        snapshotExcluded: Int,
    ): String {
        val header = DumpHeader(
            rowcraneVersion = plain(producer),
            engine = Engine.MYSQL,
            serverVersion = plain(serverVersion),
            database = plain(database),
            createdUtc = created,
            content = content,
            ownersAndGrants = false,
            masked = false,
            objectCounts = objectCounts,
        )
        return header.render() + SNAPSHOT_EXCLUDED + snapshotExcluded + "\n" + RESTORE_LINE + "\n"
    }

    /** [text] with CR, LF and every other control character replaced by `?`. */
    private fun plain(text: String): String =
        buildString(text.length) { for (ch in text) append(if (Character.isISOControl(ch)) '?' else ch) }

    private fun singleString(connection: Connection, sql: String): String? =
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    private fun execute(connection: Connection, sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }

    /** One row of text, reused for every row: unsynchronized and without a copy of the bytes it holds. */
    private class RowBuffer : OutputStream() {
        private var buffer = ByteArray(4096)
        var size = 0
            private set

        fun reset() {
            size = 0
        }

        override fun write(b: Int) {
            ensure(1)
            buffer[size++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            ensure(len)
            System.arraycopy(b, off, buffer, size, len)
            size += len
        }

        fun writeTo(out: OutputStream) {
            out.write(buffer, 0, size)
        }

        private fun ensure(extra: Int) {
            val needed = size.toLong() + extra
            if (needed <= buffer.size) return
            check(needed <= Int.MAX_VALUE - 8) { "A row is too large for one statement" }
            buffer = buffer.copyOf(maxOf(needed, buffer.size * 2L).coerceAtMost(Int.MAX_VALUE - 8L).toInt())
        }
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
