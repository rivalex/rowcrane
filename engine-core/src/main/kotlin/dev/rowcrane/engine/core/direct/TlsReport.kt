package dev.rowcrane.engine.core.direct

/** What a connection test can say about the TLS of an opened connection. */
public sealed interface TlsReport {
    /** The server reported TLS [version]. */
    public data class Seen(public val version: String) : TlsReport

    /** The driver required TLS and the connection opened, but the server reports none: something in front of it ends TLS. */
    public data object EndsBeforeServer : TlsReport

    /** No TLS is in use or guaranteed. */
    public data object None : TlsReport

    public companion object {
        /**
         * Builds the report of an opened connection.
         *
         * @param serverTls TLS version the server reports for the session, or null when it reports none.
         * @param encryption effective encryption of the connection settings.
         */
        public fun of(serverTls: String?, encryption: Encryption): TlsReport = when {
            serverTls != null -> Seen(serverTls)
            encryption.guaranteed -> EndsBeforeServer
            else -> None
        }
    }
}
