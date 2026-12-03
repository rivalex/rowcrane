package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.RestoreBlocker
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.util.Locale
import java.util.Random

/**
 * The checks of a MySQL restore that read the server and decide nothing about the dump's own shape: the facts of the
 * server, the names, the account's rights and the scratch databases. Nothing here changes the server.
 */
internal object MysqlRestoreChecks {

    /** The longest database name MySQL accepts, in characters. */
    const val MAX_DATABASE_NAME = 64

    /** The room kept in `max_allowed_packet` beyond the largest statement of the dump, in bytes. */
    const val PACKET_MARGIN = 1024L

    const val STAGE_PREFIX = "rowcrane_stage_"
    const val OLD_PREFIX = "rowcrane_old_"

    /** The lock wait timeout error of the server (`ER_LOCK_WAIT_TIMEOUT`). */
    const val LOCK_WAIT_TIMEOUT = 1205

    /** The error of a `SELECT` that ran past its `MAX_EXECUTION_TIME` (`ER_QUERY_TIMEOUT`). */
    const val QUERY_TIMEOUT = 3024

    /** The scratch databases of one restore: [stage] receives the load, [old] receives the replaced tables of a replace. */
    data class ScratchNames(val stage: String, val old: String)

    /** The version of a server: [raw] is `VERSION()`. */
    data class ServerVersion(val raw: String, val major: Int, val minor: Int, val patch: Int) {
        fun atLeast(major: Int, minor: Int, patch: Int = 0): Boolean =
            (this.major * 1_000_000L + this.minor * 1_000L + this.patch) >= (major * 1_000_000L + minor * 1_000L + patch)
    }

    private val VERSION = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)")

    /**
     * The two scratch names of one restore: the same ten lower-case hexadecimal digits drawn once from [random] after
     * the two prefixes.
     */
    fun scratchNames(random: Random = SecureRandom()): ScratchNames {
        val hex = String.format(Locale.ROOT, "%010x", random.nextLong() and 0xFF_FFFF_FFFFL)
        return ScratchNames(STAGE_PREFIX + hex, OLD_PREFIX + hex)
    }

    /**
     * True when [name] cannot be the name of a new database: empty, longer than 64 characters, ending with a space,
     * holding `/`, `\` or `.`, or holding a character outside the Basic Multilingual Plane.
     */
    fun invalidDatabaseName(name: String): Boolean =
        name.isEmpty() || name.codePointCount(0, name.length) > MAX_DATABASE_NAME || name.endsWith(' ') ||
            name.any { it == '/' || it == '\\' || it == '.' || Character.isSurrogate(it) }

    /**
     * True when the grant pattern [pattern] of `SCHEMA_PRIVILEGES.TABLE_SCHEMA` covers [name]: `%` stands for any
     * characters, `_` for one character and a backslash makes the next character literal.
     */
    fun schemaPatternMatches(pattern: String, name: String, ignoreCase: Boolean): Boolean {
        val regex = StringBuilder()
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '\\' && i + 1 < pattern.length -> {
                    regex.append(Regex.escape(pattern[i + 1].toString()))
                    i++
                }
                c == '%' -> regex.append("(?s:.*)")
                c == '_' -> regex.append("(?s:.)")
                else -> regex.append(Regex.escape(c.toString()))
            }
            i++
        }
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        return Regex(regex.toString(), options).matches(name)
    }

    /** True when [largestStatement] bytes plus the margin do not fit in a packet of [maxAllowedPacket] bytes. */
    fun statementTooLarge(largestStatement: Long, maxAllowedPacket: Long): Boolean = largestStatement + PACKET_MARGIN > maxAllowedPacket

    // ---- server facts ----

    fun serverVersion(connection: Connection): ServerVersion {
        val raw = scalar(connection, "SELECT VERSION()")
        val found = VERSION.find(raw) ?: throw IllegalStateException("Unreadable server version")
        val (major, minor, patch) = found.destructured
        return ServerVersion(raw, major.toInt(), minor.toInt(), patch.toInt())
    }

    /** True for a read-only connection or a server with `read_only` or `super_read_only` on. */
    fun readOnly(connection: Connection): Boolean {
        if (connection.isReadOnly) return true
        return connection.createStatement().use { st ->
            st.executeQuery("SELECT @@read_only, @@super_read_only").use { rs -> rs.next(); rs.getInt(1) != 0 || rs.getInt(2) != 0 }
        }
    }

    fun maxAllowedPacket(connection: Connection): Long = scalar(connection, "SELECT @@max_allowed_packet").toLong()

    /** Every database name the account can see. */
    fun schemaNames(connection: Connection): List<String> =
        query(connection, "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA ORDER BY SCHEMA_NAME") { it.getString(1) }

    /** The stored name of the database [name] (compared as the target compares names), or null when it does not exist. */
    fun existingDatabase(schemas: List<String>, name: String, matcher: (String, String) -> Boolean): String? =
        schemas.firstOrNull { matcher(name, it) }

    /** Every collation of the server, in lower case. */
    fun collations(connection: Connection): Set<String> =
        query(connection, "SELECT COLLATION_NAME FROM information_schema.COLLATIONS") { it.getString(1).lowercase() }.toSet()

    // ---- the checks ----

    /**
     * True when replace mode may run on a server whose `VERSION()` is [version]: 8.0.13 or newer (the usage table of
     * views exists from 8.0.13). A suffix such as `-log` or `-1.el8` is ignored; a text that is no version is false.
     */
    fun replaceSupported(version: String): Boolean {
        val found = VERSION.find(version) ?: return false
        val (major, minor, patch) = found.destructured
        return ServerVersion(version, major.toInt(), minor.toInt(), patch.toInt()).atLeast(8, 0, 13)
    }

    /**
     * True when the server lists [name] among [available] (lower case), or when [name] is `utf8_<x>` and only
     * `utf8mb3_<x>` is listed: from 8.0.30 the server lists the second spelling and still accepts the first as an alias.
     */
    fun collationAvailable(name: String, available: Set<String>): Boolean {
        val lower = name.lowercase()
        if (lower in available) return true
        return lower.startsWith("utf8_") && ("utf8mb3_" + lower.removePrefix("utf8_")) in available
    }

    fun collationBlocker(connection: Connection, inventory: MysqlDumpInventory): RestoreBlocker? {
        val available = collations(connection)
        val missing = inventory.collations.filter { !collationAvailable(it, available) }.sorted()
        return if (missing.isEmpty()) null else RestoreBlocker(BlockerKind.COLLATION_UNAVAILABLE, missing)
    }

    fun statementBlocker(connection: Connection, inventory: MysqlDumpInventory): RestoreBlocker? {
        val limit = maxAllowedPacket(connection)
        val largest = inventory.largestStatement
        if (!statementTooLarge(largest.bytes, limit)) return null
        return RestoreBlocker(BlockerKind.STATEMENT_TOO_LARGE, listOf(largest.table?.name.orEmpty(), largest.bytes.toString(), limit.toString()))
    }

    /**
     * `STAGING_NOT_POSSIBLE` when the account has neither the global `CREATE` and `DROP` privileges nor schema
     * privileges that cover every name of [needed], or when one of them exists in [schemas] already; the names are the
     * scratch names that cannot be used.
     */
    fun stagingBlocker(
        connection: Connection,
        schemas: List<String>,
        needed: List<String>,
        matcher: (String, String) -> Boolean,
    ): RestoreBlocker? {
        val grantee = grantee(connection)
        val global = query(connection, "SELECT PRIVILEGE_TYPE FROM information_schema.USER_PRIVILEGES WHERE GRANTEE = ?", listOf(grantee)) {
            it.getString(1).uppercase()
        }.toSet()
        val bad = LinkedHashSet<String>()
        if (!(global.contains("CREATE") && global.contains("DROP"))) {
            val granted = query(
                connection,
                "SELECT TABLE_SCHEMA, PRIVILEGE_TYPE FROM information_schema.SCHEMA_PRIVILEGES WHERE GRANTEE = ?",
                listOf(grantee),
            ) { it.getString(1) to it.getString(2).uppercase() }
            val ignoreCase = matcher("a", "A")
            for (name in needed) {
                val covered = setOf("CREATE", "DROP").all { privilege ->
                    granted.any { (pattern, type) -> type == privilege && schemaPatternMatches(pattern, name, ignoreCase) }
                }
                if (!covered) bad.add(name)
            }
        }
        for (name in needed) if (schemas.any { matcher(name, it) }) bad.add(name)
        return if (bad.isEmpty()) null else RestoreBlocker(BlockerKind.STAGING_NOT_POSSIBLE, bad.toList())
    }

    /** `'user'@'host'` of `CURRENT_USER()`, as `information_schema` writes a grantee. */
    private fun grantee(connection: Connection): String {
        val current = scalar(connection, "SELECT CURRENT_USER()")
        val at = current.lastIndexOf('@')
        return "'" + current.substring(0, at) + "'@'" + current.substring(at + 1) + "'"
    }

    // ---- query helpers ----

    fun scalar(connection: Connection, sql: String): String =
        connection.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    fun <T> query(connection: Connection, sql: String, params: List<String> = emptyList(), map: (ResultSet) -> T): List<T> =
        connection.prepareStatement(sql).use { st ->
            params.forEachIndexed { i, value -> st.setString(i + 1, value) }
            st.executeQuery().use { rs ->
                val out = ArrayList<T>()
                while (rs.next()) out.add(map(rs))
                out
            }
        }
}
