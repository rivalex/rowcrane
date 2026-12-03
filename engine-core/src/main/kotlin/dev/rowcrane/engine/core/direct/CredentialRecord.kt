package dev.rowcrane.engine.core.direct

/**
 * The user and password kept in the secret store.
 *
 * [toString] never prints the password.
 *
 * @property user user name, or null.
 * @property password password, or null.
 */
public data class Secret(
    public val user: String?,
    public val password: String?,
) {
    override fun toString(): String = "Secret(user=$user, password=***)"
}

/** Where the secret part of a credential is kept (the IDE password safe). */
public interface SecretStore {
    /** The stored secret, or null when none is stored. */
    public fun read(): Secret?

    /** Keeps [user] and [password], replacing any stored secret. */
    public fun write(user: String, password: String)

    /** Removes the stored secret. */
    public fun clear()
}

/** Where the plain named values of a credential are kept (the IDE application properties). */
public interface ValueStore {
    /** The value of [name], or null when none is stored. */
    public fun read(name: String): String?

    /** Keeps [value] under [name]; never called with an empty [value]. */
    public fun write(name: String, value: String)

    /** Removes the value of [name]. */
    public fun clear(name: String)
}

/**
 * A [CredentialStore] split in a secret part and a plain-values part.
 *
 * The host key is kept as the value [HOSTS] and is written last, so a failed write leaves no usable record. An empty
 * password is not a secret: it is recorded as the value [EMPTY] (`true`) with the user in [USER], and the secret store
 * is left empty.
 *
 * @param secrets where the user and a non-empty password are kept.
 * @param values where the host key and the empty-password record are kept.
 */
public class SplitCredentialStore(
    private val secrets: SecretStore,
    private val values: ValueStore,
) : CredentialStore {
    override fun stored(): StoredCredential? {
        val hosts = values.read(HOSTS) ?: return null
        if (values.read(EMPTY) == TRUE) return StoredCredential(values.read(USER).orEmpty(), "", hosts)
        val secret = secrets.read() ?: return null
        val password = secret.password
        if (password.isNullOrEmpty()) return null
        return StoredCredential(secret.user.orEmpty(), password, hosts)
    }

    override fun store(credential: StoredCredential) {
        // Unbind the old host key first: a partial failure while replacing a record must not leave the old hosts
        // bound to a newly written password.
        values.clear(HOSTS)
        if (credential.password.isEmpty()) {
            secrets.clear()
            values.write(EMPTY, TRUE)
            if (credential.user.isEmpty()) values.clear(USER) else values.write(USER, credential.user)
        } else {
            secrets.write(credential.user, credential.password)
            values.clear(EMPTY)
            values.clear(USER)
        }
        values.write(HOSTS, credential.hostKey)
    }

    override fun forget() {
        secrets.clear()
        values.clear(HOSTS)
        values.clear(EMPTY)
        values.clear(USER)
    }

    public companion object {
        /** Value name of the host key. */
        public const val HOSTS: String = "hosts"

        /** Value name that is `true` when the stored password is empty. */
        public const val EMPTY: String = "empty"

        /** Value name of the user of an empty-password record. */
        public const val USER: String = "user"

        private const val TRUE = "true"
    }
}
