package dev.rowcrane.engine.core.direct

import java.util.Locale

/** Why a direct connection is refused. */
public enum class RefuseReason {
    /** The data source uses an SSH tunnel. */
    SSH_TUNNEL,

    /** The data source has no host. */
    NO_HOST,
}

/** Why the user must confirm a connection to a non-local host. */
public enum class ConfirmReason {
    /** Encryption is not guaranteed. */
    NOT_ENCRYPTED,

    /** The connection is encrypted but the server identity is not fully verified. */
    NOT_VERIFIED,
    ;

    /**
     * True when an acceptance given for this reason also covers [other].
     *
     * [NOT_ENCRYPTED] covers both reasons; [NOT_VERIFIED] covers only itself.
     */
    public fun covers(other: ConfirmReason): Boolean = this == NOT_ENCRYPTED || this == other
}

/**
 * A risk the user accepted for a host list.
 *
 * @property hostKey key of the accepted host list, see [DirectAccessPolicy.hostKey].
 * @property reason the risk that was accepted.
 */
public data class AcceptedRisk(public val hostKey: String, public val reason: ConfirmReason) {
    /** Stored form: `<reason name>|<host key>`. */
    public fun encode(): String = "${reason.name}|$hostKey"

    public companion object {
        /**
         * Parses a stored value. Returns null for null, a missing `|`, an unknown reason or a blank host key, so such
         * a stored value asks again. Never throws.
         */
        public fun decode(value: String?): AcceptedRisk? {
            if (value == null) return null
            val separator = value.indexOf('|')
            if (separator < 0) return null
            val name = value.substring(0, separator)
            val hostKey = value.substring(separator + 1)
            val reason = ConfirmReason.entries.firstOrNull { it.name == name } ?: return null
            if (hostKey.isBlank()) return null
            return AcceptedRisk(hostKey, reason)
        }
    }
}

/** Outcome of the access decision for a direct connection. */
public sealed interface AccessDecision {
    /** The connection is allowed. */
    public data object Allow : AccessDecision

    /**
     * The user must confirm the connection.
     *
     * @property reason which protection is missing.
     */
    public data class Confirm(public val reason: ConfirmReason) : AccessDecision

    /**
     * The connection is refused.
     *
     * @property reason why it is refused.
     */
    public data class Refuse(public val reason: RefuseReason) : AccessDecision
}

/** Decides whether a direct connection may be opened. */
public object DirectAccessPolicy {
    private val localHosts = setOf("localhost", "127.0.0.1", "::1", "[::1]")

    /** True when [host] is a local host, ignoring case. */
    public fun isLocal(host: String): Boolean = host.lowercase(Locale.ROOT) in localHosts

    /** Key of a host list: lower case, sorted, joined with `,`. */
    public fun hostKey(hosts: List<String>): String =
        hosts.map { it.lowercase(Locale.ROOT) }.sorted().joinToString(",")

    /**
     * Decides the access to [hosts].
     *
     * Rules, in order: an SSH tunnel refuses; an empty host list refuses; all hosts local allows; a fully verified
     * server identity allows; an accepted risk for the same host key whose reason covers the needed one allows;
     * otherwise the user must confirm. The needed reason is [ConfirmReason.NOT_VERIFIED] when the encryption is
     * guaranteed and [ConfirmReason.NOT_ENCRYPTED] when not.
     *
     * An acceptance covers only the risk that was accepted: a confirmation given for
     * [ConfirmReason.NOT_VERIFIED] must not let the same host through after the data source drops to no encryption,
     * or the password would travel in clear text without a question. [ConfirmReason.NOT_ENCRYPTED] covers both.
     *
     * Guaranteed encryption alone is not enough: without verifying the server, `UNVERIFIED` accepts any
     * certificate and `CA_VERIFIED` accepts any certificate the CA signed, for any host name, so a man in the middle
     * could read the password. Only `FULL_VERIFIED` (CA and host name) proves the identity of the server.
     *
     * @param hosts hosts of the data source.
     * @param encryption effective encryption of the connection.
     * @param sshTunnel whether the data source uses an SSH tunnel.
     * @param accepted risk the user already accepted, or null.
     */
    public fun decide(
        hosts: List<String>,
        encryption: Encryption,
        sshTunnel: Boolean,
        accepted: AcceptedRisk?,
    ): AccessDecision {
        val needed = if (encryption.guaranteed) ConfirmReason.NOT_VERIFIED else ConfirmReason.NOT_ENCRYPTED
        return when {
            sshTunnel -> AccessDecision.Refuse(RefuseReason.SSH_TUNNEL)
            hosts.isEmpty() -> AccessDecision.Refuse(RefuseReason.NO_HOST)
            hosts.all(::isLocal) -> AccessDecision.Allow
            encryption.serverVerified -> AccessDecision.Allow
            accepted != null && accepted.hostKey == hostKey(hosts) && accepted.reason.covers(needed) ->
                AccessDecision.Allow
            else -> AccessDecision.Confirm(needed)
        }
    }
}
