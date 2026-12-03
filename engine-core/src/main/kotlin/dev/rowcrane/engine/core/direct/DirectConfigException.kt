package dev.rowcrane.engine.core.direct

/**
 * A data source cannot be turned into a direct connection.
 *
 * @property reason why the configuration is refused.
 * @property detail a key name when relevant, never a value.
 */
public class DirectConfigException(
    public val reason: Reason,
    public val detail: String? = null,
) : IllegalArgumentException(if (detail == null) reason.name else "${reason.name}: $detail") {

    /** Why a configuration is refused. */
    public enum class Reason {
        /** The URL belongs to another engine. */
        NOT_THIS_ENGINE_URL,

        /** The URL cannot be parsed. */
        UNPARSABLE_URL,

        /** The URL form is not supported. */
        UNSUPPORTED_URL_FORM,

        /** The same SSL key has different values in the URL and in the driver properties. */
        CONFLICTING_SSL_KEY,

        /** The URL or the driver properties use legacy SSL keys. */
        LEGACY_SSL_KEYS,

        /** Client certificates are not supported by this engine. */
        CLIENT_CERTIFICATE_UNSUPPORTED,

        /**
         * A URL query key or driver property would send the connection somewhere other than the URL hosts (socket
         * factory, proxy, named pipe, service file, properties transform). The detail is the key name.
         */
        TRANSPORT_OVERRIDE,
    }
}
