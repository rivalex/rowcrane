package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.direct.DirectConfigException
import dev.rowcrane.engine.core.direct.DirectConfigException.Reason
import dev.rowcrane.engine.core.direct.DirectSpec
import dev.rowcrane.engine.core.direct.Encryption
import dev.rowcrane.engine.core.direct.SslMode
import dev.rowcrane.engine.core.direct.SslSettings
import dev.rowcrane.engine.core.direct.SslSource
import java.net.URLDecoder
import java.sql.SQLException
import java.util.Locale
import org.postgresql.PGProperty

/**
 * Direct connection settings for PostgreSQL: SSL mapping and authentication failure detection.
 */
public object PostgresDirect {
    private const val PREFIX = "jdbc:postgresql://"
    private const val DEFAULT_SSL_FACTORY = "org.postgresql.ssl.DefaultJavaSSLFactory"
    private val sslKeys = listOf(
        "ssl",
        "sslmode",
        "sslfactory",
        "sslrootcert",
        "sslcert",
        "sslkey",
        "sslpassword",
        "sslhostnameverifier",
    )
    private val trustedFactories = setOf("org.postgresql.ssl.LibPQFactory", DEFAULT_SSL_FACTORY)
    private val transportKeys = listOf("socketFactory", "socketFactoryArg", "service")
    private val transportKeysByLower = transportKeys.associateBy { it.lowercase(Locale.ROOT) }
    private val credentialKeys = setOf("user", "password")

    /** Query that reports whether the current backend uses TLS, and its version. */
    public const val TLS_QUERY: String = "SELECT ssl, version FROM pg_stat_ssl WHERE pid = pg_backend_pid()"

    /**
     * Builds the connection the plugin opens.
     *
     * When the URL or the driver properties carry an SSL key of the driver they are used as they are and the SSL tab
     * is not mapped. Otherwise the SSL tab is mapped to the driver's properties. `user` and `password` are dropped
     * from the driver properties (case insensitive).
     *
     * @param url JDBC URL of the data source.
     * @param database database to connect to, or null to keep the URL as it is.
     * @param driverProperties driver properties of the data source.
     * @param ssl SSL settings of the data source.
     * @throws DirectConfigException if the URL is not a PostgreSQL URL, cannot be parsed, carries (in the URL or the
     *   driver properties) a key that moves the connection away from the URL hosts (checked first, the detail is the
     *   key as the driver names it), or has an SSL key with two different values in the URL and in the driver
     *   properties.
     */
    public fun spec(
        url: String,
        database: String?,
        driverProperties: Map<String, String>,
        ssl: SslSettings,
    ): DirectSpec {
        if (!url.startsWith(PREFIX)) throw DirectConfigException(Reason.NOT_THIS_ENGINE_URL)
        // Before parseURL: the driver itself reads the service file while parsing a URL with `service`.
        for (key in queryKeys(url) + driverProperties.keys) {
            transportKeysByLower[key.lowercase(Locale.ROOT)]?.let {
                throw DirectConfigException(Reason.TRANSPORT_OVERRIDE, it)
            }
        }
        val parsed = org.postgresql.Driver.parseURL(url, null)
            ?: throw DirectConfigException(Reason.UNPARSABLE_URL)
        val hosts = (PGProperty.PG_HOST.getOrDefault(parsed) ?: "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val finalUrl = if (database == null) url else PostgresUrls.withDatabase(url, database)
        val properties = driverProperties.filterKeys { it.lowercase(Locale.ROOT) !in credentialKeys }

        val urlSsl = sslValues(parsed.stringPropertyNames().associateWith { parsed.getProperty(it) })
        val driverSsl = sslValues(properties)
        for (key in sslKeys) {
            val inUrl = urlSsl[key]
            val inDriver = driverSsl[key]
            if (inUrl != null && inDriver != null && (inUrl + inDriver).size > 1) {
                throw DirectConfigException(Reason.CONFLICTING_SSL_KEY, key)
            }
        }
        val effective = driverSsl + urlSsl
        if (effective.isNotEmpty()) {
            return DirectSpec(
                url = finalUrl,
                properties = properties,
                hosts = hosts,
                encryption = encryptionOf(exact("sslmode", parsed, properties), exact("ssl", parsed, properties),
                    exact("sslhostnameverifier", parsed, properties), exact("sslfactory", parsed, properties)),
                sslSource = SslSource.URL_OR_DRIVER_PROPERTIES,
            )
        }
        val mode = ssl.mode
        if (ssl.enabled && mode != null) {
            val mapped = LinkedHashMap(properties)
            mapped["sslmode"] = when (mode) {
                SslMode.REQUIRE -> "require"
                SslMode.VERIFY_CA -> "verify-ca"
                SslMode.VERIFY_FULL -> "verify-full"
            }
            if (ssl.caPath != null) {
                mapped["sslrootcert"] = ssl.caPath!!
            } else if (mode != SslMode.REQUIRE) {
                mapped["sslfactory"] = DEFAULT_SSL_FACTORY
            }
            ssl.clientCertPath?.let { mapped["sslcert"] = it }
            ssl.clientKeyPath?.let { mapped["sslkey"] = it }
            return DirectSpec(
                url = finalUrl,
                properties = mapped,
                hosts = hosts,
                encryption = when (mode) {
                    SslMode.REQUIRE -> Encryption.UNVERIFIED
                    SslMode.VERIFY_CA -> Encryption.CA_VERIFIED
                    SslMode.VERIFY_FULL -> Encryption.FULL_VERIFIED
                },
                sslSource = SslSource.SSL_TAB,
            )
        }
        return DirectSpec(
            url = finalUrl,
            properties = properties,
            hosts = hosts,
            encryption = Encryption.NOT_GUARANTEED,
            sslSource = SslSource.NONE,
        )
    }

    /** True when [e] is a failed authentication: SQLState `28P01` or `28000`. */
    public fun isAuthenticationFailure(e: SQLException): Boolean = e.sqlState == "28P01" || e.sqlState == "28000"

    /**
     * The TLS protocol version of a session, from the `ssl` and `version` columns of [TLS_QUERY].
     *
     * The session is encrypted when [ssl] is `true` as a Boolean or one of the strings `true` and `t` (trimmed, any
     * case); anything else, including null, is not encrypted. An encrypted session whose [version] is null or blank
     * reports an empty string, never null.
     *
     * @param ssl value of the `ssl` column.
     * @param version value of the `version` column.
     * @return the protocol version, or null when the session is not encrypted.
     */
    public fun tlsVersion(ssl: Any?, version: Any?): String? {
        val encrypted = when (ssl) {
            is Boolean -> ssl
            is String -> ssl.trim().lowercase(Locale.ROOT).let { it == "true" || it == "t" }
            else -> false
        }
        if (!encrypted) return null
        return version?.toString()?.trim().orEmpty()
    }

    /** The decoded keys of the query string of [url]; a key that cannot be decoded is kept as it is. */
    private fun queryKeys(url: String): List<String> {
        val start = url.indexOf('?')
        if (start < 0) return emptyList()
        return url.substring(start + 1).split('&').filter { it.isNotEmpty() }.map { pair ->
            val raw = pair.substringBefore('=')
            try {
                URLDecoder.decode(raw, Charsets.UTF_8)
            } catch (e: IllegalArgumentException) {
                raw
            }
        }
    }

    /** SSL keys present in [values], by lower case key, each with all the values found for it in any case. */
    private fun sslValues(values: Map<String, String>): Map<String, Set<String>> {
        val result = LinkedHashMap<String, MutableSet<String>>()
        for ((key, value) in values) {
            val lower = key.lowercase(Locale.ROOT)
            if (lower in sslKeys) result.getOrPut(lower) { LinkedHashSet() }.add(value)
        }
        return result
    }

    /** Value of the exact key [name], as the driver reads it: the URL first, then the driver properties. */
    private fun exact(name: String, parsed: java.util.Properties, properties: Map<String, String>): String? =
        parsed.getProperty(name) ?: properties[name]

    /**
     * Encryption from the exact keys the driver reads. A verified result is lowered to [Encryption.UNVERIFIED] when a
     * custom hostname verifier or a custom socket factory may replace the verification.
     */
    private fun encryptionOf(
        sslMode: String?,
        ssl: String?,
        hostnameVerifier: String?,
        sslFactory: String?,
    ): Encryption {
        val base = when {
            sslMode != null -> when (sslMode.lowercase(Locale.ROOT)) {
                "require" -> Encryption.UNVERIFIED
                "verify-ca" -> Encryption.CA_VERIFIED
                "verify-full" -> Encryption.FULL_VERIFIED
                else -> Encryption.NOT_GUARANTEED
            }
            ssl != null && (ssl.isEmpty() || ssl.lowercase(Locale.ROOT) == "true") -> Encryption.FULL_VERIFIED
            else -> Encryption.NOT_GUARANTEED
        }
        val customVerification = hostnameVerifier != null ||
            (sslFactory != null && sslFactory !in trustedFactories)
        return if (customVerification && (base == Encryption.CA_VERIFIED || base == Encryption.FULL_VERIFIED)) {
            Encryption.UNVERIFIED
        } else {
            base
        }
    }
}
