package dev.rowcrane.engine.mysql.sync

import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.ColumnKind
import dev.rowcrane.engine.core.sync.SyncColumn
import dev.rowcrane.engine.core.sync.SyncDialect
import dev.rowcrane.engine.core.sync.SyncForeignKey
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.mysql.MysqlIdentifiers
import dev.rowcrane.engine.mysql.MysqlLiterals
import java.math.BigDecimal
import java.sql.Connection
import java.sql.SQLException
import java.sql.Timestamp
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * MySQL SQL of the data sync: a read-only consistent snapshot for the source, one repeatable-read
 * transaction for the target whose locking read (`FOR UPDATE`) is the lock, byte-exact key order with
 * `CAST(col AS BINARY)`.
 */
public object MysqlSyncDialect : SyncDialect {

    private const val LOCK_WAIT_TIMEOUT = 1205

    override fun syncTable(
        def: TableDef,
        key: List<String>,
        excludeFromCompare: Set<String>,
        keepTarget: Set<String>,
    ): SyncTable {
        require(excludeFromCompare.containsAll(keepTarget)) { "keepTarget must be a subset of excludeFromCompare" }
        val columns = def.columns.map {
            SyncColumn(
                it.name, kindOf(it.type), writable = it.generated == null, identityAlways = false,
                optional = !it.notNull || it.default != null || it.identity != null || it.autoIncrement,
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
            // MySQL keeps every plain unique index among the unique constraints (MysqlCatalogRules.uniqueKey).
            def.uniques.map { it.columns }
                .filter { it.isNotEmpty() && it.toSet() != key.toSet() && it.toSet() != primaryKey.toSet() }
                .distinctBy { it.toSet() },
        )
    }

    override fun beginSnapshot(connection: Connection) {
        connection.autoCommit = false
        pinTimeZone(connection)
        // A session left at READ COMMITTED would otherwise take a new snapshot for every statement.
        connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        connection.createStatement().use { it.execute("START TRANSACTION READ ONLY, WITH CONSISTENT SNAPSHOT") }
    }

    override fun beginApply(connection: Connection, lockTimeoutMillis: Long) {
        require(lockTimeoutMillis >= 0) { "The lock timeout must not be negative" }
        connection.autoCommit = false
        connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        pinTimeZone(connection)
        val seconds = maxOf(1L, (lockTimeoutMillis + 999) / 1000)
        connection.createStatement().use {
            // The previous value waits in a session variable for endApply: this object keeps no state.
            it.execute("SET @rowcrane_lock_wait_timeout = @@SESSION.innodb_lock_wait_timeout")
            it.execute("SET SESSION innodb_lock_wait_timeout = $seconds")
        }
    }

    override fun endSnapshot(connection: Connection) {
        unpinTimeZone(connection)
    }

    override fun endApply(connection: Connection) {
        unpinTimeZone(connection)
        connection.createStatement().use {
            it.execute(
                "SET SESSION innodb_lock_wait_timeout = " +
                    "COALESCE(@rowcrane_lock_wait_timeout, @@SESSION.innodb_lock_wait_timeout)",
            )
            it.execute("SET @rowcrane_lock_wait_timeout = NULL")
        }
    }

    /**
     * The sync reads and writes in a UTC session: the driver reads the session wall clock as JVM-zone time,
     * so a session zone other than the JVM zone would shift every `TIMESTAMP`. The previous zone waits in a session
     * variable for [unpinTimeZone]; a second pin on the same connection keeps the first saved value.
     */
    private fun pinTimeZone(connection: Connection) {
        connection.createStatement().use {
            it.execute("SET @rowcrane_time_zone = COALESCE(@rowcrane_time_zone, @@SESSION.time_zone)")
            it.execute("SET SESSION time_zone = '+00:00'")
        }
    }

    /** Puts back the zone [pinTimeZone] saved; does nothing when nothing was pinned. */
    private fun unpinTimeZone(connection: Connection) {
        connection.createStatement().use {
            it.execute("SET SESSION time_zone = COALESCE(@rowcrane_time_zone, @@SESSION.time_zone)")
            it.execute("SET @rowcrane_time_zone = NULL")
        }
    }

    override fun orderedRead(table: SyncTable, forApply: Boolean): String {
        // A JSON column is read twice: the value for the comparison, then again as the original (MySQL stores JSON
        // in a normalized form, so both reads give the same text).
        val select = (table.columns + table.columns.filter { it.kind == ColumnKind.JSON })
            .joinToString(", ") { MysqlIdentifiers.quote(it.name) }
        val kindOf = table.columns.associate { it.name to it.kind }
        val order = table.key.joinToString(", ") {
            val name = MysqlIdentifiers.quote(it)
            if (kindOf.getValue(it) == ColumnKind.TEXT) "CAST($name AS BINARY)" else name
        }
        // The locking read of the target is the lock of the apply: no table lock exists in a transaction.
        val locking = if (forApply) " FOR UPDATE" else ""
        return "SELECT $select FROM ${qualified(table)} ORDER BY $order$locking"
    }

    override fun lock(connection: Connection, tables: List<SyncTable>) {
        // Nothing to do: orderedRead(forApply = true) locks the rows it reads.
    }

    override fun insert(table: SyncTable, omit: Set<String>): String {
        val written = table.columns.filter { it.writable && it.name !in omit }
        val names = written.joinToString(", ") { MysqlIdentifiers.quote(it.name) }
        val marks = written.joinToString(", ") { "?" }
        return "INSERT INTO ${qualified(table)} ($names) VALUES ($marks)"
    }

    override fun update(table: SyncTable, columns: List<String>): String {
        require(columns.isNotEmpty()) { "An update needs at least one column" }
        val set = columns.joinToString(", ") { "${MysqlIdentifiers.quote(it)} = ?" }
        return "UPDATE ${qualified(table)} SET $set WHERE ${keyPredicate(table)}"
    }

    override fun delete(table: SyncTable): String = "DELETE FROM ${qualified(table)} WHERE ${keyPredicate(table)}"

    override fun keyLookup(table: SyncTable, count: Int): String {
        require(count > 0) { "A key lookup needs at least one key" }
        val names = table.key.joinToString(", ") { MysqlIdentifiers.quote(it) }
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
        val names = columns.joinToString(", ") { MysqlIdentifiers.quote(it) }
        val tupleMarks = columns.joinToString(", ") { "?" }
        val where = if (columns.size == 1) {
            "$names IN (${List(count) { "?" }.joinToString(", ")})"
        } else {
            "($names) IN (${List(count) { "($tupleMarks)" }.joinToString(", ")})"
        }
        return "SELECT $names FROM ${MysqlIdentifiers.qualified(schema, table, quoteAlways = true)} WHERE $where"
    }

    override fun countRows(schema: String, table: String): String =
        "SELECT COUNT(*) FROM ${MysqlIdentifiers.qualified(schema, table, quoteAlways = true)}"

    override fun afterInsert(connection: Connection, table: SyncTable) {
        // Nothing to do: AUTO_INCREMENT moves past an explicit value by itself.
    }

    /**
     * Text, JSON and other values are rendered as hex-encoded UTF-8 bytes, so the literal means the same under any
     * `sql_mode` (no backslash or quote escaping is involved): `_utf8mb4 X'..'`.
     * The introducer makes the literal coercible, so a comparison with a column uses the column's collation, as a
     * bound parameter does.
     */
    override fun literal(value: Any?, kind: ColumnKind): String {
        if (value == null) return "NULL"
        require(value !is ByteArray || kind == ColumnKind.BYTES) { "A byte array is only valid for BYTES" }
        return when (kind) {
            ColumnKind.NUMBER -> number(value)
            ColumnKind.BYTES -> {
                require(value is ByteArray) { "BYTES needs a byte array" }
                "X'${hex(value)}'"
            }
            ColumnKind.TEMPORAL -> MysqlLiterals.quote(temporal(value))
            ColumnKind.BOOLEAN -> {
                require(value is Boolean) { "BOOLEAN needs a boolean" }
                if (value) "TRUE" else "FALSE"
            }
            ColumnKind.TEXT, ColumnKind.JSON, ColumnKind.OTHER -> text(value)
        }
    }

    override fun undoScriptHeader(): String = "SET time_zone = '+00:00';\nSTART TRANSACTION;"

    override fun undoScriptFooter(): String = "COMMIT;"

    override fun isLockTimeout(e: SQLException): Boolean = e.errorCode == LOCK_WAIT_TIMEOUT

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun text(value: Any): String = "_utf8mb4 X'${hex(value.toString().toByteArray(Charsets.UTF_8))}'"

    private fun number(value: Any): String = when (value) {
        is BigDecimal -> value.toPlainString()
        is Double -> { require(value.isFinite()) { "NUMBER must be finite" }; value.toString() }
        is Float -> { require(value.isFinite()) { "NUMBER must be finite" }; value.toString() }
        is Number -> value.toString()
        else -> throw IllegalArgumentException("NUMBER needs a number")
    }

    /** No offset: MySQL 5.7 does not accept one in a date-time literal. */
    private fun temporal(value: Any): String = when (value) {
        is Timestamp -> value.toLocalDateTime().format(LOCAL_FORMAT)
        is LocalDateTime -> value.format(LOCAL_FORMAT)
        is java.sql.Date, is java.sql.Time, is LocalDate, is LocalTime -> value.toString()
        else -> throw IllegalArgumentException("TEMPORAL needs a date or time value")
    }

    private fun qualified(table: SyncTable): String = MysqlIdentifiers.qualified(table.schema, table.name, quoteAlways = true)

    private fun keyPredicate(table: SyncTable): String =
        table.key.joinToString(" AND ") { "${MysqlIdentifiers.quote(it)} = ?" }

    private fun kindOf(type: String): ColumnKind {
        val lower = type.lowercase().trim()
        if (lower == "tinyint(1)") return ColumnKind.BOOLEAN
        val base = lower.substringBefore('(').substringBefore(' ')
        return when (base) {
            "char", "varchar", "tinytext", "text", "mediumtext", "longtext" -> ColumnKind.TEXT
            "tinyint", "smallint", "mediumint", "int", "integer", "bigint", "decimal", "numeric", "float", "double" -> ColumnKind.NUMBER
            "binary", "varbinary", "tinyblob", "blob", "mediumblob", "longblob" -> ColumnKind.BYTES
            "date", "datetime", "timestamp", "time" -> ColumnKind.TEMPORAL
            "json" -> ColumnKind.JSON
            else -> ColumnKind.OTHER
        }
    }

    private val LOCAL_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS")
}
