package dev.rowcrane.engine.core.direct

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectSpecTest {

    @Test
    fun `toString prints property names and never their values`() {
        val spec = DirectSpec(
            url = "jdbc:mysql://h/app?password=s3cr3t-marker-url",
            properties = mapOf("trustCertificateKeyStorePassword" to "s3cr3t-marker", "other" to "s3cr3t-marker-2"),
            hosts = listOf("h"),
            encryption = Encryption.CA_VERIFIED,
            sslSource = SslSource.SSL_TAB,
        )
        val text = spec.toString()
        assertFalse(text.contains("s3cr3t-marker"), text)
        assertTrue(text.contains("trustCertificateKeyStorePassword"), text)
        assertTrue(text.contains("other"), text)
        assertTrue(text.contains("jdbc:mysql://h/app"), text)
    }
}
