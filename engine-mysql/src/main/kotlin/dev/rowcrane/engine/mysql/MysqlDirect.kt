package dev.rowcrane.engine.mysql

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
import kotlin.text.Charsets.UTF_8

/**
 * Direct connection settings for MySQL: SSL mapping and authentication failure detection.
 */
public object MysqlDirect {
    private val sslKeys = listOf(
        "sslMode",
        "trustCertificateKeyStoreUrl",
        "trustCertificateKeyStoreType",
        "trustCertificateKeyStorePassword",
        "fallbackToSystemTrustStore",
        "clientCertificateKeyStoreUrl",
        "clientCertificateKeyStoreType",
        "clientCertificateKeyStorePassword",
        "fallbackToSystemKeyStore",
    )
    private val sslKeysByLower = sslKeys.associateBy { it.lowercase(Locale.ROOT) }
    private val legacyKeys = listOf("useSSL", "requireSSL", "verifyServerCertificate")
    private val legacyKeysByLower = legacyKeys.associateBy { it.lowercase(Locale.ROOT) }
    private val transportKeys = listOf(
        "socketFactory",
        "socksProxyHost",
        "socksProxyPort",
        "socksProxyRemoteDns",
        "protocol",
        "path",
        "namedPipePath",
        "propertiesTransform",
    )
    private val transportKeysByLower = transportKeys.associateBy { it.lowercase(Locale.ROOT) }
    private val credentialKeys = setOf("user", "password")
    private const val CURSOR_FETCH = "useCursorFetch"

    /** Query that reports the TLS version of the current session; an empty value means no TLS. */
    public const val TLS_QUERY: String = "SHOW SESSION STATUS LIKE 'Ssl_version'"

    /**
     * Builds the connection the plugin opens.
     *
     * When the URL or the driver properties carry an SSL key of the driver they are used as they are and the SSL tab
     * is not mapped. Otherwise the SSL tab is mapped to the driver's properties, and the CA path, if any, is returned
     * in [DirectSpec.trustPemPath] for the caller to turn into a trust store ([withTruststore]). `user` and
     * `password` are dropped from the driver properties (case insensitive).
     *
     * The properties also carry `useCursorFetch=true`, so that a row read streams with a fetch size instead of loading
     * the whole result, unless the URL or the driver properties name `useCursorFetch` (any case): their value is kept.
     *
     * @param url JDBC URL of the data source.
     * @param database database to connect to, or null to keep the URL as it is.
     * @param driverProperties driver properties of the data source.
     * @param ssl SSL settings of the data source.
     * @throws DirectConfigException if the URL is not a supported MySQL URL, the URL or the driver properties carry a
     *   key that moves the connection away from the URL hosts (checked first, the detail is the key as the driver
     *   names it), use a legacy SSL key, an SSL key has two different values in the URL and in the driver properties, or the SSL tab
     *   holds a client certificate or key.
     */
    public fun spec(
        url: String,
        database: String?,
        driverProperties: Map<String, String>,
        ssl: SslSettings,
    ): DirectSpec {
        val built = buildSpec(url, database, driverProperties, ssl)
        val keys = queryOf(url).keys + built.properties.keys
        if (keys.any { it.lowercase(Locale.ROOT) == CURSOR_FETCH.lowercase(Locale.ROOT) }) return built
        return built.copy(properties = built.properties + (CURSOR_FETCH to "true"))
    }

    private fun buildSpec(
        url: String,
        database: String?,
        driverProperties: Map<String, String>,
        ssl: SslSettings,
    ): DirectSpec {
        val hosts = MysqlUrls.hosts(url)
        val finalUrl = if (database == null) url else MysqlUrls.withDatabase(url, database)
        val properties = driverProperties.filterKeys { it.lowercase(Locale.ROOT) !in credentialKeys }
        val urlProperties = queryOf(url)

        transportKey(urlProperties.keys, properties.keys)?.let {
            throw DirectConfigException(Reason.TRANSPORT_OVERRIDE, it)
        }
        legacyKey(urlProperties.keys, properties.keys)?.let { throw DirectConfigException(Reason.LEGACY_SSL_KEYS, it) }

        val urlSsl = sslValues(urlProperties)
        val driverSsl = sslValues(properties)
        for (key in sslKeys) {
            val lower = key.lowercase(Locale.ROOT)
            val inUrl = urlSsl[lower]
            val inDriver = driverSsl[lower]
            if (inUrl != null && inDriver != null && (inUrl + inDriver).size > 1) {
                throw DirectConfigException(Reason.CONFLICTING_SSL_KEY, key)
            }
        }
        if ((driverSsl + urlSsl).isNotEmpty()) {
            val sslMode = urlProperties["sslMode"] ?: properties["sslMode"]
            return DirectSpec(
                url = finalUrl,
                properties = properties,
                hosts = hosts,
                encryption = encryptionOf(sslMode),
                sslSource = SslSource.URL_OR_DRIVER_PROPERTIES,
            )
        }
        val mode = ssl.mode
        if (ssl.enabled && mode != null) {
            if (ssl.clientCertPath != null || ssl.clientKeyPath != null) {
                throw DirectConfigException(Reason.CLIENT_CERTIFICATE_UNSUPPORTED)
            }
            val mapped = LinkedHashMap(properties)
            mapped["sslMode"] = when (mode) {
                SslMode.REQUIRE -> "REQUIRED"
                SslMode.VERIFY_CA -> "VERIFY_CA"
                SslMode.VERIFY_FULL -> "VERIFY_IDENTITY"
            }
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
                trustPemPath = ssl.caPath,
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

    /**
     * Returns [spec] with the trust store [truststore] as the driver's only trust source.
     */
    public fun withTruststore(spec: DirectSpec, truststore: Truststore): DirectSpec =
        spec.copy(
            properties = spec.properties + mapOf(
                "trustCertificateKeyStoreUrl" to truststore.path.toUri().toString(),
                "trustCertificateKeyStoreType" to "PKCS12",
                "trustCertificateKeyStorePassword" to truststore.password,
                "fallbackToSystemTrustStore" to "false",
            ),
        )

    /** True when [e] is a failed authentication: vendor code 1045. */
    public fun isAuthenticationFailure(e: SQLException): Boolean = e.errorCode == 1045

    /**
     * The TLS protocol version of a session, from the `Value` column of [TLS_QUERY].
     *
     * @param value value of the `Ssl_version` status variable.
     * @return the trimmed version, or null when [value] is null or blank (no TLS).
     */
    public fun tlsVersion(value: Any?): String? = value?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    /** The first transport key found in [urlKeys] or [propertyKeys], as named by the driver, or null. */
    private fun transportKey(urlKeys: Set<String>, propertyKeys: Set<String>): String? {
        for (key in urlKeys + propertyKeys) {
            transportKeysByLower[key.lowercase(Locale.ROOT)]?.let { return it }
        }
        return null
    }

    /** The first legacy SSL key found in [urlKeys] or [propertyKeys], as named by the driver, or null. */
    private fun legacyKey(urlKeys: Set<String>, propertyKeys: Set<String>): String? {
        for (key in urlKeys + propertyKeys) {
            legacyKeysByLower[key.lowercase(Locale.ROOT)]?.let { return it }
        }
        return null
    }

    /** SSL keys present in [values], by lower case key, each with all the values found for it in any case. */
    private fun sslValues(values: Map<String, String>): Map<String, Set<String>> {
        val result = LinkedHashMap<String, MutableSet<String>>()
        for ((key, value) in values) {
            val lower = key.lowercase(Locale.ROOT)
            if (lower in sslKeysByLower) result.getOrPut(lower) { LinkedHashSet() }.add(value)
        }
        return result
    }

    /**
     * The key and value pairs of the query string of [url], trimmed as `String.trim` and then decoded, in this order
     * like the driver; a repeated key keeps its last value (driver).
     */
    private fun queryOf(url: String): Map<String, String> {
        val start = url.indexOf('?')
        if (start < 0) return emptyMap()
        val result = LinkedHashMap<String, String>()
        try {
            for (pair in url.substring(start + 1).split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val key = URLDecoder.decode((if (eq < 0) pair else pair.substring(0, eq)).trim { it <= ' ' }, UTF_8)
                val value = if (eq < 0) "" else URLDecoder.decode(pair.substring(eq + 1).trim { it <= ' ' }, UTF_8)
                result[key] = value
            }
        } catch (e: IllegalArgumentException) {
            throw DirectConfigException(Reason.UNPARSABLE_URL)
        }
        return result
    }

    /** Encryption from the exact key `sslMode`; any other value, or none, is not guaranteed. */
    private fun encryptionOf(sslMode: String?): Encryption = when (sslMode?.lowercase(Locale.ROOT)) {
        "required" -> Encryption.UNVERIFIED
        "verify_ca" -> Encryption.CA_VERIFIED
        "verify_identity" -> Encryption.FULL_VERIFIED
        else -> Encryption.NOT_GUARANTEED
    }
}
