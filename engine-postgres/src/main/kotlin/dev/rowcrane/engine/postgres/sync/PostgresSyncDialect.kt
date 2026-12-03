package dev.rowcrane.engine.postgres.sync

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.ColumnKind
import dev.rowcrane.engine.core.sync.SyncColumn
import dev.rowcrane.engine.core.sync.SyncDialect
import dev.rowcrane.engine.core.sync.SyncForeignKey
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.postgres.PostgresIdentifiers
import dev.rowcrane.engine.postgres.PostgresLiterals
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Timestamp
import java.sql.Types
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * PostgreSQL SQL of the data sync: a read-only repeatable-read snapshot for the source, one
 * read-committed transaction with a table lock for the target, byte-exact key order with `COLLATE "C"`.
 */
public object PostgresSyncDialect : SyncDialect {

    private const val LOCK_NOT_AVAILABLE = "55P03"

    override fun syncTable(
        def: TableDef,
        key: List<String>,
        excludeFromCompare: Set<String>,
        keepTarget: Set<String>,
    ): SyncTable {
        require(excludeFromCompare.containsAll(keepTarget)) { "keepTarget must be a subset of excludeFromCompare" }
        val columns = def.columns.map {
            SyncColumn(
                it.name, kindOf(it.type), writable = it.generated == null, identityAlways = it.identity?.always == true,
                optional = !it.notNull || it.default != null || it.identity != null,
            )
        }
        val primaryKey = def.primaryKey?.columns ?: emptyList()
        val isPrimaryKey = key.toSet() == primaryKey.toSet()
        val leftOut = if (isPrimaryKey) emptySet() else primaryKey.toSet()
        val compare = columns
            .filter { it.writable && it.name !in key && it.name !in excludeFromCompare && it.name !in leftOut }
            .map { it.name }
        val naturalKey = if (isPrimaryKey) {
            val notNull = def.columns.filter { it.notNull }.map(ColumnDef::name).toSet()
            def.uniques.firstOrNull { u -> u.name != def.primaryKey?.name && u.columns.all { it in notNull } }?.columns
        } else {
            null
        }
        val foreignKeys = def.foreignKeys.map { SyncForeignKey(it.columns, it.refSchema, it.refTable, it.refColumns) }
        return SyncTable(
            def.schema, def.name, columns, key, primaryKey, compare, naturalKey, foreignKeys,
            columns.map { it.name }.filter { it in keepTarget },
            uniqueKeys(def, key, primaryKey),
        )
    }

    /**
     * The unique constraints and the plain unique indexes of [def] (`CREATE UNIQUE INDEX .. USING btree (a, b)` over
     * bare columns, no predicate), without the match [key] and the [primaryKey].
     */
    private fun uniqueKeys(def: TableDef, key: List<String>, primaryKey: List<String>): List<List<String>> {
        val fromIndexes = def.indexes.mapNotNull { plainIndexColumns(it.definition) }
        return (def.uniques.map { it.columns } + fromIndexes)
            .filter { it.isNotEmpty() && it.toSet() != key.toSet() && it.toSet() != primaryKey.toSet() }
            .distinctBy { it.toSet() }
    }

    private val uniqueIndex = Regex("^CREATE UNIQUE INDEX .+? USING btree \\((.*)\\)$")
    private val plainColumn = Regex("[a-z_][a-z0-9_$]*|\"(?:[^\"]|\"\")+\"")

    /** The columns of a unique index definition when every part is a bare column; null for any other shape. */
    private fun plainIndexColumns(definition: String): List<String>? {
        val parts = uniqueIndex.matchEntire(definition.trim().removeSuffix(";"))?.groupValues?.get(1)?.split(", ")
            ?: return null
        if (parts.any { !plainColumn.matches(it) }) return null
        return parts.map { if (it.startsWith('"')) it.substring(1, it.length - 1).replace("\"\"", "\"") else it }
    }

    override fun beginSnapshot(connection: Connection) {
        connection.autoCommit = false
        connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        connection.isReadOnly = true
    }

    override fun beginApply(connection: Connection, lockTimeoutMillis: Long) {
        require(lockTimeoutMillis >= 0) { "The lock timeout must not be negative" }
        connection.autoCommit = false
        connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
        connection.createStatement().use { it.execute("SET LOCAL lock_timeout = '${lockTimeoutMillis}ms'") }
    }

    override fun endApply(connection: Connection) {
        // Nothing to do: SET LOCAL lock_timeout ends with the transaction.
    }

    override fun orderedRead(table: SyncTable, forApply: Boolean): String {
        val values = table.columns.map {
            val name = PostgresIdentifiers.quote(it.name)
            if (it.kind == ColumnKind.JSON) "$name::jsonb::text AS $name" else name
        }
        // The original text of each JSON column follows the values, under a distinct alias so ORDER BY stays unambiguous.
        val originals = table.columns.filter { it.kind == ColumnKind.JSON }.map {
            "${PostgresIdentifiers.quote(it.name)}::text AS ${PostgresIdentifiers.quote(it.name + "__original")}"
        }
        val select = (values + originals).joinToString(", ")
        val kindOf = table.columns.associate { it.name to it.kind }
        val order = table.key.joinToString(", ") {
            val name = PostgresIdentifiers.quote(it)
            if (kindOf.getValue(it) == ColumnKind.TEXT) "$name COLLATE \"C\"" else name
        }
        return "SELECT $select FROM ${qualified(table)} ORDER BY $order"
    }

    override fun lock(connection: Connection, tables: List<SyncTable>) {
        if (tables.isEmpty()) return
        val names = tables.joinToString(", ") { qualified(it) }
        connection.createStatement().use { it.execute("LOCK TABLE $names IN SHARE ROW EXCLUSIVE MODE") }
    }

    override fun insert(table: SyncTable, omit: Set<String>): String {
        val written = table.columns.filter { it.writable && it.name !in omit }
        val names = written.joinToString(", ") { PostgresIdentifiers.quote(it.name) }
        val marks = written.joinToString(", ") { "?" }
        val overriding = if (written.any { it.identityAlways }) " OVERRIDING SYSTEM VALUE" else ""
        return "INSERT INTO ${qualified(table)} ($names)$overriding VALUES ($marks)"
    }

    override fun update(table: SyncTable, columns: List<String>): String {
        require(columns.isNotEmpty()) { "An update needs at least one column" }
        val set = columns.joinToString(", ") { "${PostgresIdentifiers.quote(it)} = ?" }
        return "UPDATE ${qualified(table)} SET $set WHERE ${keyPredicate(table)}"
    }

    override fun delete(table: SyncTable): String = "DELETE FROM ${qualified(table)} WHERE ${keyPredicate(table)}"

    override fun keyLookup(table: SyncTable, count: Int): String {
        require(count > 0) { "A key lookup needs at least one key" }
        val names = table.key.joinToString(", ") { PostgresIdentifiers.quote(it) }
        val keyMarks = table.key.joinToString(", ") { "?" }
        val where = if (table.key.size == 1) {
            "$names IN (${List(count) { "?" }.joinToString(", ")})"
        } else {
            "($names) IN (${List(count) { "($keyMarks)" }.joinToString(", ")})"
        }
        return "SELECT $names FROM ${qualified(table)} WHERE $where"
    }

    override fun refLookup(schema: String, table: String, columns: List<String>, count: Int): String {
        require(count > 0) { "A parent lookup needs at least one value tuple" }
        val names = columns.joinToString(", ") { PostgresIdentifiers.quote(it) }
        val tupleMarks = columns.joinToString(", ") { "?" }
        val where = if (columns.size == 1) {
            "$names IN (${List(count) { "?" }.joinToString(", ")})"
        } else {
            "($names) IN (${List(count) { "($tupleMarks)" }.joinToString(", ")})"
        }
        return "SELECT $names FROM ${PostgresIdentifiers.qualified(TableRef(schema, table))} WHERE $where"
    }

    override fun countRows(schema: String, table: String): String =
        "SELECT COUNT(*) FROM ${PostgresIdentifiers.qualified(TableRef(schema, table))}"

    override fun afterInsert(connection: Connection, table: SyncTable) {
        val tableName = qualified(table)
        for (column in table.columns.filter { it.writable }) {
            val quoted = PostgresIdentifiers.quote(column.name)
            val sequence = connection.createStatement().use { st ->
                st.executeQuery(
                    "SELECT pg_get_serial_sequence(${PostgresLiterals.quote(tableName)}, ${PostgresLiterals.quote(column.name)})",
                ).use { rs -> if (rs.next()) rs.getString(1) else null }
            } ?: continue
            val maximum = connection.createStatement().use { st ->
                st.executeQuery("SELECT max($quoted) FROM $tableName").use { rs ->
                    if (rs.next()) rs.getLong(1).takeIf { !rs.wasNull() } else null
                }
            } ?: continue
            val next = connection.createStatement().use { st ->
                st.executeQuery("SELECT last_value, is_called FROM $sequence").use { rs ->
                    rs.next()
                    rs.getLong(1) to rs.getBoolean(2)
                }
            }
            // A sequence that was never called hands out last_value itself next.
            if (maximum > next.first || (maximum == next.first && !next.second)) {
                connection.createStatement().use { it.executeQuery("SELECT setval(${PostgresLiterals.quote(sequence)}, $maximum)").close() }
            }
        }
    }

    /**
     * TEXT, JSON and OTHER use [PostgresLiterals.quote]; a backslash gives an escape string, so those literals mean
     * the same under any `standard_conforming_strings`, but the undo script still starts with
     * `SET standard_conforming_strings = on;` because the BYTES literal `'\x...'` needs it.
     */
    override fun literal(value: Any?, kind: ColumnKind): String {
        if (value == null) return "NULL"
        require(value !is ByteArray || kind == ColumnKind.BYTES) { "A byte array is only valid for BYTES" }
        return when (kind) {
            ColumnKind.NUMBER -> number(value)
            ColumnKind.BYTES -> {
                require(value is ByteArray) { "BYTES needs a byte array" }
                "'\\x${hex(value)}'::bytea"
            }
            ColumnKind.TEMPORAL -> PostgresLiterals.quote(temporal(value))
            ColumnKind.BOOLEAN -> {
                require(value is Boolean) { "BOOLEAN needs a boolean" }
                if (value) "TRUE" else "FALSE"
            }
            ColumnKind.TEXT, ColumnKind.JSON, ColumnKind.OTHER -> PostgresLiterals.quote(value.toString())
        }
    }

    override fun bind(statement: PreparedStatement, index: Int, value: Any?, kind: ColumnKind) {
        if (value != null && kind == ColumnKind.JSON) statement.setObject(index, value, Types.OTHER) else statement.setObject(index, value)
    }

    override fun undoScriptHeader(): String = "SET standard_conforming_strings = on;\nBEGIN;"

    override fun undoScriptFooter(): String = "COMMIT;"

    override fun isLockTimeout(e: SQLException): Boolean = e.sqlState == LOCK_NOT_AVAILABLE

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun number(value: Any): String = when (value) {
        is BigDecimal -> value.toPlainString()
        is Double -> if (value.isFinite()) value.toString() else PostgresLiterals.quote(value.toString())
        is Float -> if (value.isFinite()) value.toString() else PostgresLiterals.quote(value.toString())
        is Number -> value.toString()
        else -> throw IllegalArgumentException("NUMBER needs a number")
    }

    /** A timestamp carries its offset: PostgreSQL ignores it for `timestamp` and honours it for `timestamptz`. */
    private fun temporal(value: Any): String = when (value) {
        is Timestamp -> value.toInstant().atZone(ZoneId.systemDefault()).toOffsetDateTime().format(OFFSET_FORMAT)
        is OffsetDateTime -> value.format(OFFSET_FORMAT)
        is LocalDateTime -> value.format(LOCAL_FORMAT)
        is java.sql.Date, is java.sql.Time, is LocalDate, is LocalTime -> value.toString()
        is OffsetTime -> value.toString()
        else -> throw IllegalArgumentException("TEMPORAL needs a date or time value")
    }

    private fun qualified(table: SyncTable): String = PostgresIdentifiers.qualified(TableRef(table.schema, table.name))

    private fun keyPredicate(table: SyncTable): String =
        table.key.joinToString(" AND ") { "${PostgresIdentifiers.quote(it)} = ?" }

    private fun kindOf(type: String): ColumnKind {
        if (type.endsWith("]")) return ColumnKind.OTHER
        val base = type.lowercase().replace(Regex("\\(.*?\\)"), "").replace(Regex("\\s+"), " ").trim()
        return when (base) {
            "text", "character varying", "character", "bpchar", "name" -> ColumnKind.TEXT
            "smallint", "integer", "bigint", "numeric", "decimal", "real", "double precision" -> ColumnKind.NUMBER
            "bytea" -> ColumnKind.BYTES
            "date", "time without time zone", "time with time zone",
            "timestamp without time zone", "timestamp with time zone",
            -> ColumnKind.TEMPORAL
            "boolean" -> ColumnKind.BOOLEAN
            "json", "jsonb" -> ColumnKind.JSON
            else -> ColumnKind.OTHER
        }
    }

    private val OFFSET_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSXXX")
    private val LOCAL_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS")
}
