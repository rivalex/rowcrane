package dev.rowcrane.plugin.direct

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.util.PropertiesComponent
import dev.rowcrane.engine.core.direct.CredentialStore
import dev.rowcrane.engine.core.direct.Secret
import dev.rowcrane.engine.core.direct.SecretStore
import dev.rowcrane.engine.core.direct.SplitCredentialStore
import dev.rowcrane.engine.core.direct.StoredCredential
import dev.rowcrane.engine.core.direct.ValueStore

/**
 * Credentials for the direct JDBC connection of one target. User and password are kept in the IDE password safe
 * under a Rowcrane key; the host key and the empty-password record are kept in the IDE application properties.
 * The only class that touches [PasswordSafe]. The record rules are in [SplitCredentialStore].
 */
class RowcraneCredentials(private val targetId: String) : CredentialStore {
    private val delegate = SplitCredentialStore(PasswordSafeSecrets(targetId), PropertyValues(targetId))

    override fun stored(): StoredCredential? = delegate.stored()

    override fun store(credential: StoredCredential) = delegate.store(credential)

    override fun forget() = delegate.forget()

    private class PasswordSafeSecrets(targetId: String) : SecretStore {
        private val attributes = CredentialAttributes(generateServiceName("Rowcrane", targetId))

        override fun read(): Secret? {
            val credentials = PasswordSafe.instance.get(attributes) ?: return null
            return Secret(credentials.userName, credentials.password?.toString())
        }

        override fun write(user: String, password: String) {
            PasswordSafe.instance.set(attributes, Credentials(user, password), false)
        }

        override fun clear() {
            PasswordSafe.instance.set(attributes, null, false)
        }
    }

    private class PropertyValues(private val targetId: String) : ValueStore {
        private fun key(name: String) = "dev.rowcrane.direct.password.$name.$targetId"

        override fun read(name: String): String? = PropertiesComponent.getInstance().getValue(key(name))

        override fun write(name: String, value: String) {
            PropertiesComponent.getInstance().setValue(key(name), value)
        }

        override fun clear(name: String) {
            PropertiesComponent.getInstance().unsetValue(key(name))
        }
    }
}
