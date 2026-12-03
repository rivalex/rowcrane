package dev.rowcrane.engine.core.direct

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class DirectAccessPolicyTest {

    @ParameterizedTest
    @ValueSource(strings = ["localhost", "LOCALHOST", "127.0.0.1", "::1", "[::1]", "LocalHost"])
    fun `local hosts are local`(host: String) {
        assertTrue(DirectAccessPolicy.isLocal(host))
    }

    @ParameterizedTest
    @ValueSource(strings = ["db.example.com", "10.0.0.1", "127.0.0.2", "", "localhost.example.com"])
    fun `other hosts are not local`(host: String) {
        assertFalse(DirectAccessPolicy.isLocal(host))
    }

    @Test
    fun `host key is lower case sorted and comma joined`() {
        assertEquals("a.example.com,b.example.com", DirectAccessPolicy.hostKey(listOf("B.Example.com", "a.example.com")))
        assertEquals("", DirectAccessPolicy.hostKey(emptyList()))
    }

    @Test
    fun `ssh tunnel on a local host refuses`() {
        val decision = DirectAccessPolicy.decide(listOf("localhost"), Encryption.FULL_VERIFIED, true, null)
        assertEquals(AccessDecision.Refuse(RefuseReason.SSH_TUNNEL), decision)
    }

    @Test
    fun `ssh tunnel refuses before the empty host check`() {
        val decision = DirectAccessPolicy.decide(emptyList(), Encryption.NOT_GUARANTEED, true, null)
        assertEquals(AccessDecision.Refuse(RefuseReason.SSH_TUNNEL), decision)
    }

    @Test
    fun `ssh tunnel refuses even with an accepted host key`() {
        val decision = DirectAccessPolicy.decide(
            listOf("db.example.com"),
            Encryption.NOT_GUARANTEED,
            true,
            AcceptedRisk(DirectAccessPolicy.hostKey(listOf("db.example.com")), ConfirmReason.NOT_ENCRYPTED),
        )
        assertEquals(AccessDecision.Refuse(RefuseReason.SSH_TUNNEL), decision)
    }

    @Test
    fun `empty host list refuses even with an accepted risk`() {
        val decision = DirectAccessPolicy.decide(
            emptyList(),
            Encryption.NOT_GUARANTEED,
            false,
            AcceptedRisk(DirectAccessPolicy.hostKey(emptyList()), ConfirmReason.NOT_ENCRYPTED),
        )
        assertEquals(AccessDecision.Refuse(RefuseReason.NO_HOST), decision)
    }

    @Test
    fun `empty host list refuses`() {
        val decision = DirectAccessPolicy.decide(emptyList(), Encryption.FULL_VERIFIED, false, null)
        assertEquals(AccessDecision.Refuse(RefuseReason.NO_HOST), decision)
    }

    @Test
    fun `all local hosts allow without encryption`() {
        val decision = DirectAccessPolicy.decide(listOf("localhost", "127.0.0.1"), Encryption.NOT_GUARANTEED, false, null)
        assertEquals(AccessDecision.Allow, decision)
    }

    @Test
    fun `mixed local and remote list is not local`() {
        val decision = DirectAccessPolicy.decide(listOf("localhost", "db.example.com"), Encryption.NOT_GUARANTEED, false, null)
        assertEquals(AccessDecision.Confirm(ConfirmReason.NOT_ENCRYPTED), decision)
    }

    @Test
    fun `full verification allows a remote host`() {
        val decision = DirectAccessPolicy.decide(listOf("db.example.com"), Encryption.FULL_VERIFIED, false, null)
        assertEquals(AccessDecision.Allow, decision)
    }

    @Test
    fun `unverified encryption on a remote host confirms as not verified`() {
        val decision = DirectAccessPolicy.decide(listOf("db.example.com"), Encryption.UNVERIFIED, false, null)
        assertEquals(AccessDecision.Confirm(ConfirmReason.NOT_VERIFIED), decision)
    }

    @Test
    fun `CA verified encryption on a remote host confirms as not verified`() {
        val decision = DirectAccessPolicy.decide(listOf("db.example.com"), Encryption.CA_VERIFIED, false, null)
        assertEquals(AccessDecision.Confirm(ConfirmReason.NOT_VERIFIED), decision)
    }

    @Test
    fun `accepted not verified allows the same hosts with unverified encryption`() {
        val hosts = listOf("db.example.com")
        val accepted = AcceptedRisk(DirectAccessPolicy.hostKey(hosts), ConfirmReason.NOT_VERIFIED)
        assertEquals(AccessDecision.Allow, DirectAccessPolicy.decide(hosts, Encryption.CA_VERIFIED, false, accepted))
        assertEquals(AccessDecision.Allow, DirectAccessPolicy.decide(hosts, Encryption.UNVERIFIED, false, accepted))
    }

    @Test
    fun `accepted not verified does not cover a downgrade to no encryption`() {
        val hosts = listOf("db.example.com")
        val accepted = AcceptedRisk(DirectAccessPolicy.hostKey(hosts), ConfirmReason.NOT_VERIFIED)
        val decision = DirectAccessPolicy.decide(hosts, Encryption.NOT_GUARANTEED, false, accepted)
        assertEquals(AccessDecision.Confirm(ConfirmReason.NOT_ENCRYPTED), decision)
    }

    @Test
    fun `accepted not encrypted allows the same hosts without encryption`() {
        val hosts = listOf("B.example.com", "a.example.com")
        val accepted = AcceptedRisk(DirectAccessPolicy.hostKey(hosts), ConfirmReason.NOT_ENCRYPTED)
        assertEquals(AccessDecision.Allow, DirectAccessPolicy.decide(hosts, Encryption.NOT_GUARANTEED, false, accepted))
    }

    @Test
    fun `accepted not encrypted also covers unverified and CA verified encryption`() {
        val hosts = listOf("db.example.com")
        val accepted = AcceptedRisk(DirectAccessPolicy.hostKey(hosts), ConfirmReason.NOT_ENCRYPTED)
        assertEquals(AccessDecision.Allow, DirectAccessPolicy.decide(hosts, Encryption.UNVERIFIED, false, accepted))
        assertEquals(AccessDecision.Allow, DirectAccessPolicy.decide(hosts, Encryption.CA_VERIFIED, false, accepted))
    }

    @Test
    fun `accepted risk for another host list confirms`() {
        val decision = DirectAccessPolicy.decide(
            listOf("db.example.com"),
            Encryption.NOT_GUARANTEED,
            false,
            AcceptedRisk(DirectAccessPolicy.hostKey(listOf("other.example.com")), ConfirmReason.NOT_ENCRYPTED),
        )
        assertEquals(AccessDecision.Confirm(ConfirmReason.NOT_ENCRYPTED), decision)
    }

    @Test
    fun `accepted risk encodes and decodes`() {
        for (reason in ConfirmReason.entries) {
            val risk = AcceptedRisk("a.example.com,b.example.com", reason)
            assertEquals(risk, AcceptedRisk.decode(risk.encode()))
        }
        assertEquals("NOT_VERIFIED|db.example.com", AcceptedRisk("db.example.com", ConfirmReason.NOT_VERIFIED).encode())
    }

    @Test
    fun `decode of an invalid stored value gives null`() {
        assertNull(AcceptedRisk.decode(null))
        assertNull(AcceptedRisk.decode("x"))
        assertNull(AcceptedRisk.decode("BOGUS|h"))
        assertNull(AcceptedRisk.decode("NOT_VERIFIED|"))
    }

    @Test
    fun `remote host without encryption and without accepted key confirms`() {
        val decision = DirectAccessPolicy.decide(listOf("db.example.com"), Encryption.NOT_GUARANTEED, false, null)
        assertEquals(AccessDecision.Confirm(ConfirmReason.NOT_ENCRYPTED), decision)
    }

    @Test
    fun `only full verified is server verified`() {
        assertFalse(Encryption.NOT_GUARANTEED.serverVerified)
        assertFalse(Encryption.UNVERIFIED.serverVerified)
        assertFalse(Encryption.CA_VERIFIED.serverVerified)
        assertTrue(Encryption.FULL_VERIFIED.serverVerified)
    }

    @Test
    fun `only not guaranteed is not guaranteed`() {
        assertFalse(Encryption.NOT_GUARANTEED.guaranteed)
        assertTrue(Encryption.UNVERIFIED.guaranteed)
        assertTrue(Encryption.CA_VERIFIED.guaranteed)
        assertTrue(Encryption.FULL_VERIFIED.guaranteed)
    }
}
