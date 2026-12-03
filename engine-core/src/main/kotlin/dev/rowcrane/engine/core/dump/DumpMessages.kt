package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import java.nio.file.FileAlreadyExistsException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.sql.SQLException
import java.util.Locale
import java.util.concurrent.CancellationException

/** How serious the outcome of a task is, for the kind of notification that shows it. */
public enum class Severity { INFO, WARNING, ERROR }

/** Builds the messages and the small rules of the dump dialog and of the dump notifications. */
public object DumpMessages {
    /**
     * The database a dump reads. On MySQL a database is a schema: the selected one, else the database of the URL. On
     * PostgreSQL it is the selected database, else the one of the URL; a schema such as `public` is never the database.
     * [urlDatabase] is called only when nothing is selected.
     */
    public fun dumpDatabase(
        engine: Engine,
        selectedDatabase: String?,
        selectedSchema: String?,
        urlDatabase: () -> String?,
    ): String? = when (engine) {
        Engine.MYSQL -> selectedSchema ?: urlDatabase()
        Engine.POSTGRESQL -> selectedDatabase ?: urlDatabase()
    }

    /**
     * The databases the dump dialog offers: on PostgreSQL those of the data source, read by [postgresDatabases]; on
     * MySQL its schemas, read by [mysqlSchemas]. Only the lambda of the [engine] is called.
     */
    public fun dumpDatabases(
        engine: Engine,
        postgresDatabases: () -> List<String>,
        mysqlSchemas: () -> List<String>,
    ): List<String> = when (engine) {
        Engine.MYSQL -> mysqlSchemas()
        Engine.POSTGRESQL -> postgresDatabases()
    }

    /**
     * The schemas whose tables the dump dialog lists. On MySQL only the dumped [database]; [catalogSchemas] is not
     * called. On PostgreSQL the schemas of the database, read by [catalogSchemas].
     */
    public fun tableSchemas(engine: Engine, database: String, catalogSchemas: () -> List<String>): List<String> =
        when (engine) {
            Engine.MYSQL -> listOf(database)
            Engine.POSTGRESQL -> catalogSchemas()
        }

    /**
     * The application properties key of the remembered tables without data: one per data source and [database], on
     * every engine, so dumping one database never changes the choices kept for another. A database without a stored
     * set starts from the default exclusions. [engine] is kept for the callers; the key does not depend on it.
     */
    @Suppress("UNUSED_PARAMETER")
    public fun excludedKey(engine: Engine, dataSourceId: String, database: String): String =
        "dev.rowcrane.dump.data.excluded.v3.$dataSourceId.$database"

    /**
     * The text of a dump that did not write a file. Arguments come only from the fields of the exception: a message
     * is never used, an SQL error is named by its SQLState and any other error by its class simple name.
     */
    public fun failure(e: Throwable, database: String): MessageText = when (e) {
        is FileAlreadyExistsException -> MessageText("notification.dump.exists", listOf(e.file.orEmpty()))
        is DumpUnsupportedException ->
            MessageText("notification.dump.unsupported", listOf(database, e.found.joinToString(", ")))
        is DumpCancelledException, is CancellationException -> MessageText("notification.dump.cancelled", listOf(database))
        is SQLException -> MessageText("error.dump.sql", listOf(database, e.sqlState ?: "-"))
        else -> MessageText("error.dump.failed", listOf(database, e.javaClass.simpleName))
    }

    /**
     * The text of a failed table read of the dump dialog. An SQL error is named by its SQLState and any other error
     * by its class simple name; an exception message is never used.
     */
    public fun tablesFailed(e: Throwable, database: String): MessageText = when (e) {
        is SQLException -> MessageText("error.dump.tables.sql", listOf(database, e.sqlState ?: "-"))
        else -> MessageText("error.dump.tables.failed", listOf(database, e.javaClass.simpleName))
    }

    /**
     * The text of a finished dump; the size is the size of the file, not of the uncompressed content. A null
     * [fileBytes] is a file whose size could not be read: the text then says the size is unknown.
     */
    public fun success(database: String, path: String, fileBytes: Long?, tables: Int, tablesWithData: Int, rows: Long, millis: Long): MessageText {
        val seconds = String.format(Locale.ROOT, "%.1f", millis / 1000.0)
        return if (fileBytes == null) {
            MessageText("notification.dump.written.size.unknown", listOf(database, path, tables.toString(), tablesWithData.toString(), rows.toString(), seconds))
        } else {
            MessageText(
                "notification.dump.written",
                listOf(database, path, humanSize(fileBytes), tables.toString(), tablesWithData.toString(), rows.toString(), seconds),
            )
        }
    }

    /**
     * The lines of a finished dump: the [success] summary and, when [warnings] is not empty, a line naming the tables
     * the snapshot does not cover.
     */
    public fun successLines(
        database: String,
        path: String,
        fileBytes: Long?,
        tables: Int,
        tablesWithData: Int,
        rows: Long,
        millis: Long,
        warnings: List<String>,
    ): List<MessageText> {
        val summary = success(database, path, fileBytes, tables, tablesWithData, rows, millis)
        return if (warnings.isEmpty()) {
            listOf(summary)
        } else {
            listOf(summary, MessageText("notification.dump.warning.snapshot", listOf(warnings.joinToString(", "))))
        }
    }

    /** A finished dump is information, or a warning when some tables are not covered by the snapshot. */
    public fun successSeverity(warnings: Boolean): Severity = if (warnings) Severity.WARNING else Severity.INFO

    /** A cancel is information, an existing file and unsupported objects are warnings, anything else an error. */
    public fun severity(e: Throwable): Severity = when (e) {
        is DumpCancelledException, is CancellationException -> Severity.INFO
        is FileAlreadyExistsException, is DumpUnsupportedException -> Severity.WARNING
        else -> Severity.ERROR
    }

    /** The bundle key of the message that explains why [p] is refused. */
    public fun templateProblemKey(p: TemplateProblem): String = when (p) {
        TemplateProblem.BLANK -> "dialog.dump.error.template.blank"
        TemplateProblem.PATH_SEPARATOR -> "dialog.dump.error.template.separator"
        TemplateProblem.UNKNOWN_TOKEN -> "dialog.dump.error.template.token"
        TemplateProblem.INVALID_CHARACTER -> "dialog.dump.error.template.character"
        TemplateProblem.NOT_SQL_GZ -> "dialog.dump.error.template.suffix"
    }

    /** The bundle key of the problem of [folder], or null when it is an absolute path of an existing directory. */
    public fun folderProblem(folder: String, exists: Boolean, isDirectory: Boolean): String? {
        if (folder.isBlank()) return "dialog.dump.error.folder.blank"
        val absolute = try {
            Path.of(folder).isAbsolute
        } catch (e: InvalidPathException) {
            false
        }
        return when {
            !absolute -> "dialog.dump.error.folder.relative"
            !exists -> "dialog.dump.error.folder.missing"
            !isDirectory -> "dialog.dump.error.folder.not.directory"
            else -> null
        }
    }

    /**
     * The tables of [tables] as text for the settings: one line per table, `N` or `S<schema>`, a tab, the name.
     * Backslash, tab, newline and carriage return are escaped, so any name survives a round trip.
     */
    public fun encodeExcluded(tables: Set<TableRef>): String =
        tables.sortedWith(compareBy<TableRef>({ it.schema.orEmpty() }, { it.schema != null }, { it.name })).joinToString("\n") {
            (if (it.schema == null) "N" else "S" + escape(it.schema)) + "\t" + escape(it.name)
        }

    /** The tables of [encodeExcluded]: null when nothing is [stored] or the text is not valid, an empty set for "". */
    public fun decodeExcluded(stored: String?): Set<TableRef>? {
        if (stored == null) return null
        if (stored.isEmpty()) return emptySet()
        val tables = LinkedHashSet<TableRef>()
        for (line in stored.split('\n')) {
            val tab = line.indexOf('\t')
            if (tab < 1) return null
            val head = line.substring(0, tab)
            val schema = when {
                head == "N" -> null
                head.startsWith("S") && head.length > 1 -> unescape(head.substring(1)) ?: return null
                else -> return null
            }
            val name = unescape(line.substring(tab + 1)) ?: return null
            if (name.isBlank() || schema != null && schema.isBlank()) return null
            tables += TableRef(schema, name)
        }
        return tables
    }

    /**
     * Dump is enabled when the tables could be read, neither the file name nor the folder has a problem and at least
     * one table is dumped ([anyTable]).
     */
    public fun canDump(
        tablesRead: Boolean,
        templateProblem: TemplateProblem?,
        folderProblem: String?,
        anyTable: Boolean = true,
    ): Boolean = tablesRead && templateProblem == null && folderProblem == null && anyTable

    private fun humanSize(bytes: Long): String {
        val kb = 1024.0
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024L * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / kb)
            bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (kb * kb))
            else -> String.format(Locale.ROOT, "%.1f GB", bytes / (kb * kb * kb))
        }
    }

    private fun escape(text: String): String = buildString {
        for (c in text) {
            when (c) {
                '\\' -> append("\\\\")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(c)
            }
        }
    }

    private fun unescape(text: String): String? {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c != '\\') {
                out.append(c)
                i++
                continue
            }
            if (i + 1 >= text.length) return null
            when (text[i + 1]) {
                '\\' -> out.append('\\')
                't' -> out.append('\t')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                else -> return null
            }
            i += 2
        }
        return out.toString()
    }
}
