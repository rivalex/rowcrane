package dev.rowcrane.engine.core.direct

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException

class CredentialFlowTest {

    private class MemoryStore(var current: StoredCredential? = null) : CredentialStore {
        var forgets = 0
        var stores = 0
        override fun stored(): StoredCredential? = current
        override fun store(credential: StoredCredential) {
            stores++
            current = credential
        }
        override fun forget() {
            forgets++
            current = null
        }
    }

    private class Prompt(private vararg val answers: String?) : PasswordPrompt {
        val asked = mutableListOf<String>()
        override fun ask(user: String): String? {
            asked += user
            return answers.getOrNull(asked.size - 1)
        }
    }

    private val authFailure = SQLException("denied", "28P01")
    private val otherFailure = SQLException("down", "08001")
    private val isAuth: (SQLException) -> Boolean = { it === authFailure }

    private fun run(store: MemoryStore, prompt: PasswordPrompt, user: String = "bob", host: String = "h1", connect: (String) -> String) =
        CredentialFlow.open(user, host, store, prompt, isAuth, connect)

    @Test
    fun `stored credential for the same user and host is reused without asking`() {
        val store = MemoryStore(StoredCredential("bob", "pw", "h1"))
        val prompt = Prompt()
        val used = mutableListOf<String>()
        val result = run(store, prompt) { used += it; "conn" }
        assertEquals("conn", result)
        assertEquals(listOf("pw"), used)
        assertTrue(prompt.asked.isEmpty())
    }

    @Test
    fun `a reused password is not stored again`() {
        val store = MemoryStore(StoredCredential("bob", "pw", "h1"))
        run(store, Prompt()) { "conn" }
        assertEquals(0, store.stores)
        assertEquals(0, store.forgets)
    }

    @Test
    fun `stored credential for another user asks`() {
        val store = MemoryStore(StoredCredential("alice", "pw", "h1"))
        val prompt = Prompt("typed")
        val used = mutableListOf<String>()
        run(store, prompt) { used += it; "conn" }
        assertEquals(listOf("bob"), prompt.asked)
        assertEquals(listOf("typed"), used)
        assertEquals(StoredCredential("bob", "typed", "h1"), store.current)
    }

    @Test
    fun `stored credential for another host key with the same user asks`() {
        val store = MemoryStore(StoredCredential("bob", "old", "h1"))
        val prompt = Prompt("typed")
        val used = mutableListOf<String>()
        run(store, prompt, host = "h2") { used += it; "conn" }
        assertEquals(listOf("bob"), prompt.asked)
        assertEquals(listOf("typed"), used)
        assertEquals(StoredCredential("bob", "typed", "h2"), store.current)
    }

    @Test
    fun `no stored credential asks and stores the typed password with the host key after connect`() {
        val store = MemoryStore()
        val prompt = Prompt("typed")
        var storedDuringConnect: StoredCredential? = StoredCredential("x", "x", "x")
        run(store, prompt) { storedDuringConnect = store.current; "conn" }
        assertNull(storedDuringConnect)
        assertEquals(StoredCredential("bob", "typed", "h1"), store.current)
        assertEquals(1, store.stores)
    }

    @Test
    fun `a null answer cancels and connects nothing`() {
        val store = MemoryStore()
        var connected = false
        assertThrows<CredentialFlowCancelledException> { run(store, Prompt(null)) { connected = true; "conn" } }
        assertFalse(connected)
        assertEquals(0, store.stores)
    }

    @Test
    fun `an authentication failure with a stored password forgets it and asks once more`() {
        val store = MemoryStore(StoredCredential("bob", "old", "h1"))
        val prompt = Prompt("new")
        val used = mutableListOf<String>()
        val result = run(store, prompt) {
            used += it
            if (it == "old") throw authFailure
            "conn"
        }
        assertEquals("conn", result)
        assertEquals(listOf("old", "new"), used)
        assertEquals(1, store.forgets)
        assertEquals(StoredCredential("bob", "new", "h1"), store.current)
    }

    @Test
    fun `cancelling the second prompt after an authentication failure cancels`() {
        val store = MemoryStore(StoredCredential("bob", "old", "h1"))
        assertThrows<CredentialFlowCancelledException> { run(store, Prompt(null)) { throw authFailure } }
        assertNull(store.current)
    }

    @Test
    fun `a second authentication failure is rethrown and nothing is stored`() {
        val store = MemoryStore(StoredCredential("bob", "old", "h1"))
        val prompt = Prompt("new")
        val thrown = assertThrows<SQLException> { run(store, prompt) { throw authFailure } }
        assertSame(authFailure, thrown)
        assertNull(store.current)
        assertEquals(0, store.stores)
        assertEquals(1, prompt.asked.size)
    }

    @Test
    fun `an authentication failure with a typed password is rethrown without asking again`() {
        val store = MemoryStore()
        val prompt = Prompt("typed", "again")
        val thrown = assertThrows<SQLException> { run(store, prompt) { throw authFailure } }
        assertSame(authFailure, thrown)
        assertEquals(1, prompt.asked.size)
        assertEquals(0, store.stores)
    }

    @Test
    fun `another failure with a stored password is rethrown and the store is kept`() {
        val stored = StoredCredential("bob", "pw", "h1")
        val store = MemoryStore(stored)
        val prompt = Prompt("never")
        val thrown = assertThrows<SQLException> { run(store, prompt) { throw otherFailure } }
        assertSame(otherFailure, thrown)
        assertEquals(stored, store.current)
        assertEquals(0, store.forgets)
        assertTrue(prompt.asked.isEmpty())
    }

    @Test
    fun `another failure with a typed password stores nothing`() {
        val store = MemoryStore()
        assertThrows<SQLException> { run(store, Prompt("typed")) { throw otherFailure } }
        assertNull(store.current)
    }

    @Test
    fun `an empty typed password is stored and reused with no second prompt`() {
        val store = MemoryStore()
        val first = Prompt("")
        run(store, first) { "conn" }
        assertEquals(StoredCredential("bob", "", "h1"), store.current)
        val second = Prompt()
        val used = mutableListOf<String>()
        run(store, second) { used += it; "conn" }
        assertEquals(listOf(""), used)
        assertTrue(second.asked.isEmpty())
    }

    @Test
    fun `stored credential toString never prints the password`() {
        val text = StoredCredential("bob", "s3cret", "h1").toString()
        assertFalse(text.contains("s3cret"))
        assertTrue(text.contains("bob"))
    }
}
