package dev.rowcrane.engine.mysql

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.util.Base64

/**
 * A `PKCS12` trust store built from a PEM file of CA certificates, for the MySQL driver, which does not read PEM.
 */
public object MysqlTruststore {
    private const val PASSWORD_BYTES = 24

    /**
     * Builds a trust store holding every certificate of [pemPath].
     *
     * The file is created with `rw-------` where POSIX permissions exist and holds a random password. The caller
     * closes the result, which deletes the file.
     *
     * @throws IllegalArgumentException if [pemPath] holds no X.509 certificate.
     * @throws IOException if [pemPath] cannot be read or the trust store cannot be written.
     */
    public fun create(pemPath: Path): Truststore {
        val certificates = try {
            Files.newInputStream(pemPath).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
        } catch (e: CertificateException) {
            throw IllegalArgumentException("The file holds no X.509 certificate")
        }
        require(certificates.isNotEmpty()) { "The file holds no X.509 certificate" }

        val bytes = ByteArray(PASSWORD_BYTES).also { SecureRandom().nextBytes(it) }
        val password = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val store = KeyStore.getInstance("PKCS12")
        store.load(null, null)
        certificates.forEachIndexed { index, certificate -> store.setCertificateEntry("ca-$index", certificate) }

        val path = if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.createTempFile(
                "rowcrane-truststore",
                ".p12",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
        } else {
            Files.createTempFile("rowcrane-truststore", ".p12")
        }
        try {
            Files.newOutputStream(path).use { store.store(it, password.toCharArray()) }
        } catch (e: Exception) {
            Files.deleteIfExists(path)
            throw e
        }
        return Truststore(path, password)
    }
}

/**
 * A trust store file and its password. [close] deletes the file.
 *
 * @property path the `PKCS12` file.
 * @property password its password; never printed by [toString].
 */
public class Truststore(public val path: Path, public val password: String) : AutoCloseable {
    /** Deletes the file. */
    override fun close() {
        Files.deleteIfExists(path)
    }

    override fun toString(): String = "Truststore(path=$path)"
}
