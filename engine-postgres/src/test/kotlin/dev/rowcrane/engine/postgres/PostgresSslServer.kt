package dev.rowcrane.engine.postgres

import java.io.StringWriter
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Date
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.MountableFile

/**
 * A PostgreSQL server with TLS for tests. The CA (`CN=Rowcrane Test CA`) and the server certificate (SAN
 * `DNS:localhost` only) are generated once per JVM and written as PEM to a temporary directory.
 */
object PostgresSslServer {

    const val USER = "test"
    const val PASSWORD = "test"
    const val DATABASE = "test"

    private val certDir: Path by lazy { generateCertificates() }

    /** Path of the CA certificate in PEM format. */
    val caPath: String get() = certDir.resolve("ca.crt").toString()

    private val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer("postgres:18-alpine")
            .withUsername(USER)
            .withPassword(PASSWORD)
            .withDatabaseName(DATABASE)
            .withCopyFileToContainer(MountableFile.forHostPath(certDir.resolve("server.crt")), "/tmp/certs/server.crt")
            .withCopyFileToContainer(MountableFile.forHostPath(certDir.resolve("server.key")), "/tmp/certs/server.key")
            .withCommand(
                "sh",
                "-c",
                "cp /tmp/certs/* /var/lib/postgresql/ && chown postgres:postgres /var/lib/postgresql/server.* && " +
                    "chmod 600 /var/lib/postgresql/server.key && exec docker-entrypoint.sh postgres -c ssl=on " +
                    "-c ssl_cert_file=/var/lib/postgresql/server.crt -c ssl_key_file=/var/lib/postgresql/server.key",
            )
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2))
            .also { it.start() }
    }

    /** JDBC URL to [database] on [host] (`localhost` or `127.0.0.1`); the server starts on first use. */
    @Synchronized
    fun url(host: String, database: String = DATABASE): String =
        "jdbc:postgresql://$host:${container.getMappedPort(5432)}/$database"

    private fun generateCertificates(): Path {
        val dir = Files.createTempDirectory("rowcrane-pg-ssl")
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val caKeys = generator.generateKeyPair()
        val serverKeys = generator.generateKeyPair()
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24 * 3600 * 1000L)
        val notAfter = Date(now + 24 * 3600 * 1000L)

        val caName = X500Name("CN=Rowcrane Test CA")
        val caCert = JcaX509v3CertificateBuilder(
            caName, BigInteger.valueOf(1), notBefore, notAfter, caName, caKeys.public,
        ).addExtension(Extension.basicConstraints, true, BasicConstraints(true))
            .build(JcaContentSignerBuilder("SHA256withRSA").build(caKeys.private))
            .let { JcaX509CertificateConverter().getCertificate(it) }

        val serverCert = JcaX509v3CertificateBuilder(
            caName, BigInteger.valueOf(2), notBefore, notAfter, X500Name("CN=localhost"), serverKeys.public,
        ).addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            .addExtension(
                Extension.subjectAlternativeName,
                false,
                GeneralNames(GeneralName(GeneralName.dNSName, "localhost")),
            )
            .build(JcaContentSignerBuilder("SHA256withRSA").build(caKeys.private))
            .let { JcaX509CertificateConverter().getCertificate(it) }

        write(dir.resolve("ca.crt"), caCert)
        write(dir.resolve("server.crt"), serverCert)
        write(dir.resolve("server.key"), serverKeys.private)
        dir.toFile().deleteOnExit()
        dir.toFile().listFiles()?.forEach { it.deleteOnExit() }
        return dir
    }

    private fun write(path: Path, obj: Any) {
        val text = StringWriter().also { out -> JcaPEMWriter(out).use { it.writeObject(obj) } }.toString()
        Files.writeString(path, text)
    }
}
