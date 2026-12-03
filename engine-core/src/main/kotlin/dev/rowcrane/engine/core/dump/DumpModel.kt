package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import java.nio.file.Path
import java.time.Instant

/** What a dump holds. */
public enum class DumpContent {
    STRUCTURE_AND_DATA,
    STRUCTURE,
    DATA,
}

/**
 * What the user asked to dump.
 *
 * @property content structure, data or both.
 * @property tables the tables to dump, or null for the whole database.
 * @property dataExcluded tables whose structure is dumped without their data.
 * @property keepForeignKeysToUnselected with [tables] set, keeps each foreign key of a selected table towards a table
 *   that is not selected, instead of dropping it.
 */
public data class DumpOptions(
    public val content: DumpContent,
    public val tables: Set<TableRef>?,
    public val dataExcluded: Set<TableRef>,
    public val keepForeignKeysToUnselected: Boolean = false,
)

/**
 * Comment header at the top of a dump file. Every value sits on its own line, so no value may contain a line break.
 *
 * @property rowcraneVersion version of the plugin that wrote the dump.
 * @property engine engine family of the source database.
 * @property serverVersion version string reported by the source server.
 * @property database name of the source database.
 * @property createdUtc creation instant.
 * @property content what the dump holds.
 * @property ownersAndGrants true when owners and grants are included.
 * @property masked true when masking rules were applied while reading.
 * @property objectCounts number of dumped objects per kind (for example "tables").
 */
public data class DumpHeader(
    public val rowcraneVersion: String,
    public val engine: Engine,
    public val serverVersion: String,
    public val database: String,
    public val createdUtc: Instant,
    public val content: DumpContent,
    public val ownersAndGrants: Boolean,
    public val masked: Boolean,
    public val objectCounts: Map<String, Int>,
) {
    init {
        requireSingleLine("rowcraneVersion", rowcraneVersion)
        requireSingleLine("serverVersion", serverVersion)
        requireSingleLine("database", database)
        objectCounts.keys.forEach {
            requireSingleLine("object count name", it)
            require(!it.contains(SEPARATOR)) { "Object count name must not contain '$SEPARATOR': $it" }
        }
    }

    /** Renders the header as SQL comment lines, one value per line, each terminated by a line feed. */
    public fun render(): String = buildString {
        append(FIRST_LINE).append('\n')
        line("rowcrane-version", rowcraneVersion)
        line("engine", engine.name)
        line("server-version", serverVersion)
        line("database", database)
        line("created-utc", createdUtc.toString())
        line("content", content.name)
        line("owners-and-grants", ownersAndGrants.toString())
        line("masked", masked.toString())
        objectCounts.forEach { (kind, count) -> line("$OBJECT_PREFIX$kind", count.toString()) }
    }

    private fun StringBuilder.line(key: String, value: String) {
        append(PREFIX).append(key).append(SEPARATOR).append(value).append('\n')
    }

    public companion object {
        private const val FIRST_LINE = "-- Rowcrane dump v1"
        private const val PREFIX = "-- "
        private const val SEPARATOR = ": "
        private const val OBJECT_PREFIX = "objects."

        /**
         * Parses the header from the first lines of a dump.
         *
         * @return the header, or null when the first line is not the Rowcrane marker or a field is missing or invalid.
         */
        public fun parse(lines: List<String>): DumpHeader? {
            if (lines.firstOrNull() != FIRST_LINE) return null
            val values = LinkedHashMap<String, String>()
            for (line in lines.drop(1)) {
                if (!line.startsWith(PREFIX)) break
                val body = line.removePrefix(PREFIX)
                val at = body.indexOf(SEPARATOR)
                if (at < 0) return null
                values[body.substring(0, at)] = body.substring(at + SEPARATOR.length)
            }
            return try {
                DumpHeader(
                    rowcraneVersion = values["rowcrane-version"] ?: return null,
                    engine = Engine.valueOf(values["engine"] ?: return null),
                    serverVersion = values["server-version"] ?: return null,
                    database = values["database"] ?: return null,
                    createdUtc = Instant.parse(values["created-utc"] ?: return null),
                    content = DumpContent.valueOf(values["content"] ?: return null),
                    ownersAndGrants = (values["owners-and-grants"] ?: return null).toStrictBoolean() ?: return null,
                    masked = (values["masked"] ?: return null).toStrictBoolean() ?: return null,
                    objectCounts = values.entries
                        .filter { it.key.startsWith(OBJECT_PREFIX) }
                        .associate { it.key.removePrefix(OBJECT_PREFIX) to it.value.toInt() },
                )
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: java.time.format.DateTimeParseException) {
                null
            }
        }

        private fun String.toStrictBoolean(): Boolean? = when (this) {
            "true" -> true
            "false" -> false
            else -> null
        }

        private fun requireSingleLine(name: String, value: String) {
            require(value.none { it == '\n' || it == '\r' }) { "Header value '$name' must not contain a line break" }
        }
    }
}

/**
 * Outcome of a finished dump.
 *
 * @property path the dump file.
 * @property bytes uncompressed bytes written.
 * @property tables number of tables whose structure or data the file holds.
 * @property tablesWithData number of tables whose data the file holds.
 * @property rows number of data rows dumped.
 * @property millis elapsed time in milliseconds.
 * @property warnings names of the tables the snapshot does not cover.
 */
public data class DumpResult(
    public val path: Path,
    public val bytes: Long,
    public val tables: Int,
    public val tablesWithData: Int,
    public val rows: Long,
    public val millis: Long,
    public val warnings: List<String> = emptyList(),
)
