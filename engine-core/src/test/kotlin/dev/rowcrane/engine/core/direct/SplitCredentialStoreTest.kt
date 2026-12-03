package dev.rowcrane.engine.core.direct

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.fail

class SplitCredentialStoreTest {

    private class MemorySecrets(var secret: Secret? = null) : SecretStore {
        var reads = 0
        override fun read(): Secret? {
            reads++
            return secret
        }
        override fun write(user: String, password: String) {
            secret = Secret(user, password)
        }
        override fun clear() {
            secret = null
        }
    }

    private class MemoryValues(val map: MutableMap<String, String> = mutableMapOf()) : ValueStore {
        var failClear: String? = null
        override fun read(name: String): String? = map[name]
        override fun write(name: String, value: String) {
            if (value.isEmpty()) fail("empty write of $name")
            map[name] = value
        }
        override fun clear(name: String) {
            if (name == failClear) throw IllegalStateException("clear failed: $name")
            map.remove(name)
        }
    }

    private val secrets = MemorySecrets()
    private val values = MemoryValues()
    private val store = SplitCredentialStore(secrets, values)

    @Test
    fun `nothing stored gives null`() {
        assertNull(store.stored())
    }

    @Test
    fun `a missing hosts value gives null even with a secret`() {
        secrets.secret = Secret("bob", "pw")
        assertNull(store.stored())
    }

    @Test
    fun `a non-empty password round trips`() {
        store.store(StoredCredential("bob", "pw", "h1"))
        assertEquals(StoredCredential("bob", "pw", "h1"), store.stored())
        assertEquals(Secret("bob", "pw"), secrets.secret)
        assertEquals(mapOf(SplitCredentialStore.HOSTS to "h1"), values.map)
    }

    @Test
    fun `an empty password with a user round trips without a secret`() {
        store.store(StoredCredential("bob", "", "h1"))
        assertNull(secrets.secret)
        assertEquals("true", values.map[SplitCredentialStore.EMPTY])
        assertEquals("bob", values.map[SplitCredentialStore.USER])
        assertEquals(StoredCredential("bob", "", "h1"), store.stored())
    }

    @Test
    fun `an empty password with an empty user round trips`() {
        store.store(StoredCredential("", "", "h1"))
        assertFalse(values.map.containsKey(SplitCredentialStore.USER))
        assertEquals(StoredCredential("", "", "h1"), store.stored())
    }

    @Test
    fun `an empty password with an empty user clears a previous user value`() {
        store.store(StoredCredential("bob", "", "h1"))
        store.store(StoredCredential("", "", "h1"))
        assertFalse(values.map.containsKey(SplitCredentialStore.USER))
    }

    @Test
    fun `an empty password record does not read the secret store`() {
        store.store(StoredCredential("bob", "", "h1"))
        store.stored()
        assertEquals(0, secrets.reads)
    }

    @Test
    fun `an empty password clears a previous secret`() {
        store.store(StoredCredential("bob", "pw", "h1"))
        store.store(StoredCredential("bob", "", "h1"))
        assertNull(secrets.secret)
    }

    @Test
    fun `a record written before the empty flag, with an empty password, gives null`() {
        secrets.secret = Secret("bob", "")
        values.map[SplitCredentialStore.HOSTS] = "h1"
        assertNull(store.stored())
    }

    @Test
    fun `a secret without a password gives null`() {
        secrets.secret = Secret("bob", null)
        values.map[SplitCredentialStore.HOSTS] = "h1"
        assertNull(store.stored())
    }

    @Test
    fun `a missing secret with hosts and no empty flag gives null`() {
        values.map[SplitCredentialStore.HOSTS] = "h1"
        assertNull(store.stored())
    }

    @Test
    fun `a secret without a user gives an empty user`() {
        secrets.secret = Secret(null, "pw")
        values.map[SplitCredentialStore.HOSTS] = "h1"
        assertEquals(StoredCredential("", "pw", "h1"), store.stored())
    }

    @Test
    fun `a non-empty password replacing an empty one clears the empty flag and the user`() {
        store.store(StoredCredential("bob", "", "h1"))
        store.store(StoredCredential("bob", "pw", "h1"))
        assertFalse(values.map.containsKey(SplitCredentialStore.EMPTY))
        assertFalse(values.map.containsKey(SplitCredentialStore.USER))
        assertEquals(StoredCredential("bob", "pw", "h1"), store.stored())
    }

    @Test
    fun `hosts is written last`() {
        val order = mutableListOf<String>()
        val recording = object : ValueStore {
            override fun read(name: String): String? = null
            override fun write(name: String, value: String) {
                order += name
            }
            override fun clear(name: String) {}
        }
        SplitCredentialStore(secrets, recording).store(StoredCredential("bob", "", "h1"))
        assertEquals(SplitCredentialStore.HOSTS, order.last())
    }

    @Test
    fun `a failed write leaves no usable record`() {
        val failing = object : SecretStore {
            override fun read(): Secret? = null
            override fun write(user: String, password: String) = throw IllegalStateException("safe locked")
            override fun clear() {}
        }
        val failingStore = SplitCredentialStore(failing, values)
        assertThrows<IllegalStateException> { failingStore.store(StoredCredential("bob", "pw", "h1")) }
        assertNull(failingStore.stored())
    }

    @Test
    fun `a failed replace leaves no usable record`() {
        store.store(StoredCredential("bob", "", "h1"))
        values.failClear = SplitCredentialStore.USER
        assertThrows<IllegalStateException> { store.store(StoredCredential("bob", "pw2", "h2")) }
        assertNull(store.stored())
    }

    @Test
    fun `forget clears the secret and the three values`() {
        store.store(StoredCredential("bob", "", "h1"))
        secrets.secret = Secret("bob", "pw")
        store.forget()
        assertNull(secrets.secret)
        assertTrue(values.map.isEmpty())
        assertNull(store.stored())
    }

    @Test
    fun `secret toString never prints the password`() {
        val text = Secret("bob", "s3cret").toString()
        assertFalse(text.contains("s3cret"))
        assertTrue(text.contains("bob"))
    }
}
