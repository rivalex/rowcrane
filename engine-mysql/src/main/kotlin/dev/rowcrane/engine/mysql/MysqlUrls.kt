package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.direct.DirectConfigException
import dev.rowcrane.engine.core.direct.DirectConfigException.Reason
import java.net.URLEncoder
import kotlin.text.Charsets.UTF_8

/**
 * MySQL JDBC URL helpers. Only `jdbc:mysql://host[:port][,host[:port]...][/database][?query]` is supported.
 */
public object MysqlUrls {
    private const val PREFIX = "jdbc:mysql://"

    /**
     * Hosts of [url], in order, without ports and without the brackets of an IPv6 address.
     *
     * An empty authority gives an empty list.
     *
     * @throws DirectConfigException if [url] belongs to another engine, uses an unsupported form (other `jdbc:mysql`
     *   schemes, `address=(...)`, a `user@` part, a `#`, a bracketed host that is not a single IPv6 address) or cannot
     *   be parsed.
     */
    public fun hosts(url: String): List<String> {
        val (authority, _) = split(url)
        if (authority.isEmpty()) return emptyList()
        val entries = splitEntries(authority)
        val hosts = ArrayList<String>(entries.size)
        for (entry in entries) {
            hosts.add(hostOf(entry))
        }
        return hosts
    }

    /**
     * Returns [url] with its database replaced by (or set to) [database].
     *
     * The authority (hosts and ports) and the query string are kept byte for byte.
     *
     * @throws DirectConfigException as [hosts].
     * @throws IllegalArgumentException if [database] is blank.
     */
    public fun withDatabase(url: String, database: String): String {
        val (authority, rest) = split(url)
        require(database.isNotBlank()) { "Database must not be blank" }
        val queryStart = rest.indexOf('?')
        val query = if (queryStart < 0) "" else rest.substring(queryStart)
        val encoded = URLEncoder.encode(database, UTF_8).replace("+", "%20")
        return "$PREFIX$authority/$encoded$query"
    }

    /** Splits a supported [url] into its authority and the rest (path and query). */
    private fun split(url: String): Pair<String, String> {
        if (!url.startsWith(PREFIX)) {
            val lower = url.lowercase(java.util.Locale.ROOT)
            if (lower.startsWith("jdbc:mysql:") || lower.startsWith("jdbc:mysql+") ||
                lower.startsWith("jdbc:mysqlx:") || lower.startsWith("mysqlx:")
            ) {
                throw DirectConfigException(Reason.UNSUPPORTED_URL_FORM)
            }
            throw DirectConfigException(Reason.NOT_THIS_ENGINE_URL)
        }
        if (url.contains('#')) throw DirectConfigException(Reason.UNSUPPORTED_URL_FORM)
        val rest = url.substring(PREFIX.length)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        if (authority.contains('@') || authority.contains('(') || authority.contains(')') || authority.contains('=')) {
            throw DirectConfigException(Reason.UNSUPPORTED_URL_FORM)
        }
        return authority to rest.substring(authorityEnd)
    }

    /** Splits the authority on the commas that are outside square brackets. */
    private fun splitEntries(authority: String): List<String> {
        val entries = ArrayList<String>()
        var depth = 0
        var start = 0
        for ((i, c) in authority.withIndex()) {
            when (c) {
                '[' -> depth++
                ']' -> depth--
                ',' -> if (depth == 0) {
                    entries.add(authority.substring(start, i))
                    start = i + 1
                }
            }
            if (depth < 0 || depth > 1) throw DirectConfigException(Reason.UNPARSABLE_URL)
        }
        if (depth != 0) throw DirectConfigException(Reason.UNPARSABLE_URL)
        entries.add(authority.substring(start))
        return entries
    }

    /** Host of one `host[:port]` or `[ipv6][:port]` entry. */
    private fun hostOf(entry: String): String {
        val host: String
        val port: String?
        if (entry.startsWith("[")) {
            val close = entry.indexOf(']')
            if (close < 0) throw DirectConfigException(Reason.UNPARSABLE_URL)
            host = entry.substring(1, close)
            if (!host.contains(':') || host.contains(',')) throw DirectConfigException(Reason.UNSUPPORTED_URL_FORM)
            val after = entry.substring(close + 1)
            port = when {
                after.isEmpty() -> null
                after.startsWith(":") -> after.substring(1)
                else -> throw DirectConfigException(Reason.UNPARSABLE_URL)
            }
        } else {
            val colon = entry.indexOf(':')
            host = if (colon < 0) entry else entry.substring(0, colon)
            port = if (colon < 0) null else entry.substring(colon + 1)
        }
        if (host.isEmpty() || host.contains('[') || host.contains(']')) throw DirectConfigException(Reason.UNPARSABLE_URL)
        if (port != null && (port.isEmpty() || port.length > 5 || !port.all { it in '0'.. '9' } || port.toInt() > 65535)) {
            throw DirectConfigException(Reason.UNPARSABLE_URL)
        }
        return host
    }
}
