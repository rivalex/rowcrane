package dev.rowcrane.engine.core.direct

/** Verification level of an SSL connection, as chosen on the data source SSL tab. */
public enum class SslMode {
    /** Encrypt the connection without verifying the server. */
    REQUIRE,

    /** Encrypt and verify the server certificate against a CA. */
    VERIFY_CA,

    /** Encrypt, verify the server certificate against a CA and verify the host name. */
    VERIFY_FULL,
}

/**
 * SSL settings read from a data source.
 *
 * Blank paths are stored as null by the caller, not here.
 *
 * @property enabled whether SSL is enabled on the data source.
 * @property mode verification level, or null when none is set.
 * @property caPath path of the CA certificate file, or null.
 * @property clientCertPath path of the client certificate file, or null.
 * @property clientKeyPath path of the client key file, or null.
 */
public data class SslSettings(
    public val enabled: Boolean,
    public val mode: SslMode?,
    public val caPath: String?,
    public val clientCertPath: String?,
    public val clientKeyPath: String?,
) {
    public companion object {
        /** Settings of a data source without SSL. */
        public val NONE: SslSettings = SslSettings(
            enabled = false,
            mode = null,
            caPath = null,
            clientCertPath = null,
            clientKeyPath = null,
        )
    }
}
