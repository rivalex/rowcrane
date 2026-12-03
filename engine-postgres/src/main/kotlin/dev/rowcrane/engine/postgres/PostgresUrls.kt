package dev.rowcrane.engine.postgres

import java.net.URLEncoder
import kotlin.text.Charsets.UTF_8

/**
 * PostgreSQL JDBC URL helpers.
 */
public object PostgresUrls {
    private const val PREFIX = "jdbc:postgresql://"

    /**
     * Returns [url] with its database replaced by (or set to) [database].
     *
     * The authority (hosts and ports) and the query string are kept byte for byte. Only the long form
     * `jdbc:postgresql://` is accepted.
     *
     * @throws IllegalArgumentException if [url] is not a `jdbc:postgresql://` URL or [database] is blank.
     */
    public fun withDatabase(url: String, database: String): String {
        require(url.startsWith(PREFIX)) { "Only jdbc:postgresql:// URLs are supported" }
        require(database.isNotBlank()) { "Database must not be blank" }
        val rest = url.substring(PREFIX.length)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val queryStart = rest.indexOf('?')
        val query = if (queryStart < 0) "" else rest.substring(queryStart)
        val encoded = URLEncoder.encode(database, UTF_8).replace("+", "%20")
        return "$PREFIX$authority/$encoded$query"
    }
}
