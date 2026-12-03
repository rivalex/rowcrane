package dev.rowcrane.engine.core.direct

import java.sql.SQLException

/**
 * A password kept for a data source, with the user and the host list it was typed for.
 *
 * [toString] never prints the password.
 *
 * @property user user name the password belongs to.
 * @property password the password.
 * @property hostKey host key (see [DirectAccessPolicy.hostKey]) the password was used with.
 */
public data class StoredCredential(
    public val user: String,
    public val password: String,
    public val hostKey: String,
) {
    override fun toString(): String = "StoredCredential(user=$user, password=***, hostKey=$hostKey)"
}

/** Where the credential of one data source is kept. */
public interface CredentialStore {
    /** The stored credential, or null when none is usable. */
    public fun stored(): StoredCredential?

    /** Keeps [credential], replacing any stored one. */
    public fun store(credential: StoredCredential)

    /** Removes the stored credential. */
    public fun forget()
}

/** Asks the user for a password. */
public fun interface PasswordPrompt {
    /** Asks the password of [user]; returns null when the user cancels. */
    public fun ask(user: String): String?
}

/** The user cancelled the password prompt. */
public class CredentialFlowCancelledException : RuntimeException("Password prompt cancelled")

/** The sequence that finds a password, opens a connection with it and keeps it. */
public object CredentialFlow {
    /**
     * Opens a connection with a stored or typed password.
     *
     * A stored credential is used only when its user and host key both equal [user] and [hostKey]; otherwise
     * [prompt] asks. A null answer throws [CredentialFlowCancelledException]. An [SQLException] from [connect] with a
     * stored password that [isAuthenticationFailure] accepts forgets the store, asks once more and connects again; a
     * second failure is rethrown and nothing is stored. Any other [SQLException] is rethrown and the store is left
     * as it is. A typed password is stored with [hostKey] only after [connect] returns; a reused one is not stored
     * again.
     *
     * @param user user name of the connection.
     * @param hostKey host key of the connection.
     * @param store where the credential is kept.
     * @param prompt asks the user for a password.
     * @param isAuthenticationFailure tells whether an [SQLException] means a wrong user or password.
     * @param connect opens the connection with a password.
     * @return what [connect] returned.
     */
    public fun <C> open(
        user: String,
        hostKey: String,
        store: CredentialStore,
        prompt: PasswordPrompt,
        isAuthenticationFailure: (SQLException) -> Boolean,
        connect: (String) -> C,
    ): C {
        val stored = store.stored()?.takeIf { it.user == user && it.hostKey == hostKey }
        if (stored == null) return connectTyped(user, hostKey, store, prompt, connect)
        try {
            return connect(stored.password)
        } catch (e: SQLException) {
            if (!isAuthenticationFailure(e)) throw e
        }
        store.forget()
        return connectTyped(user, hostKey, store, prompt, connect)
    }

    private fun <C> connectTyped(
        user: String,
        hostKey: String,
        store: CredentialStore,
        prompt: PasswordPrompt,
        connect: (String) -> C,
    ): C {
        val password = prompt.ask(user) ?: throw CredentialFlowCancelledException()
        val connection = connect(password)
        store.store(StoredCredential(user, password, hostKey))
        return connection
    }
}
