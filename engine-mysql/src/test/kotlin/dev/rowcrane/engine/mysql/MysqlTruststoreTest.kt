package dev.rowcrane.engine.mysql

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.cert.CertificateFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MysqlTruststoreTest {

    private val image = "mysql:8.4"

    @Test
    fun `a trust store from the server ca loads back with the same certificates`() {
        val ca = MysqlServers.copyCa(image)
        try {
            val expected = Files.newInputStream(ca).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
            assertTrue(expected.isNotEmpty())
            MysqlTruststore.create(ca).use { truststore ->
                val store = KeyStore.getInstance("PKCS12")
                Files.newInputStream(truststore.path).use { store.load(it, truststore.password.toCharArray()) }
                val loaded = store.aliases().toList().map { store.getCertificate(it) }
                assertEquals(expected.toSet(), loaded.toSet())
                assertEquals(expected.size, store.size())
            }
        } finally {
            Files.deleteIfExists(ca)
        }
    }

    @Test
    fun `the file is user only and close deletes it`() {
        val ca = MysqlServers.copyCa(image)
        try {
            val truststore = MysqlTruststore.create(ca)
            assertTrue(Files.exists(truststore.path))
            if (truststore.path.fileSystem.supportedFileAttributeViews().contains("posix")) {
                assertEquals(
                    PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(truststore.path),
                )
            }
            truststore.close()
            assertFalse(Files.exists(truststore.path))
        } finally {
            Files.deleteIfExists(ca)
        }
    }

    @Test
    fun `the password is random for every trust store`() {
        val ca = MysqlServers.copyCa(image)
        try {
            MysqlTruststore.create(ca).use { a ->
                MysqlTruststore.create(ca).use { b ->
                    assertTrue(a.password != b.password)
                    assertEquals(32, a.password.length)
                }
            }
        } finally {
            Files.deleteIfExists(ca)
        }
    }

    @Test
    fun `a file without a certificate is rejected`() {
        val file = Files.createTempFile("rowcrane-not-a-cert", ".pem")
        try {
            Files.writeString(file, "this is not a certificate\n")
            assertThrows<IllegalArgumentException> { MysqlTruststore.create(file) }
            Files.writeString(file, "")
            assertThrows<IllegalArgumentException> { MysqlTruststore.create(file) }
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
