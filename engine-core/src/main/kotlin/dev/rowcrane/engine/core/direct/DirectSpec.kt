package dev.rowcrane.engine.core.direct

/** Effective encryption of a direct connection, computed from its final settings. */
public enum class Encryption(
    /** True when the connection is guaranteed to be encrypted. */
    public val guaranteed: Boolean,
    /** True when the server identity is fully verified (CA and host name). */
    public val serverVerified: Boolean,
) {
    /** The driver may connect without encryption. */
    NOT_GUARANTEED(false, false),

    /** Encrypted, the server is not verified. */
    UNVERIFIED(true, false),

    /** Encrypted, the server certificate is verified against a CA. */
    CA_VERIFIED(true, false),

    /** Encrypted, the server certificate and the host name are verified. */
    FULL_VERIFIED(true, true),
}

/** Where the SSL settings of a direct connection come from. */
public enum class SslSource {
    /** Mapped from the SSL tab of the data source. */
    SSL_TAB,

    /** Taken as they are from the URL or the driver properties. */
    URL_OR_DRIVER_PROPERTIES,

    /** No SSL settings. */
    NONE,
}

/**
 * The connection the plugin opens.
 *
 * @property url JDBC URL to open.
 * @property properties driver properties to pass; never holds `user` or `password`.
 * @property hosts hosts the URL connects to.
 * @property encryption effective encryption of the final settings.
 * @property sslSource where the SSL settings come from.
 * @property trustPemPath path of the CA PEM file to turn into a trust store, or null.
 *
 * [toString] never prints a value of a driver property or of the URL query: only the property names and the URL up to
 * its query.
 */
public data class DirectSpec(
    public val url: String,
    public val properties: Map<String, String>,
    public val hosts: List<String>,
    public val encryption: Encryption,
    public val sslSource: SslSource,
    public val trustPemPath: String? = null,
) {
    override fun toString(): String =
        "DirectSpec(url=${url.substringBefore('?')}, propertyNames=${properties.keys}, hosts=$hosts, " +
            "encryption=$encryption, sslSource=$sslSource, trustPemPath=$trustPemPath)"
}
