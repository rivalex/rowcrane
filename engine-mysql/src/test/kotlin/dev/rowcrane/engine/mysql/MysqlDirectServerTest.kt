package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.direct.SslMode
import dev.rowcrane.engine.core.direct.SslSettings
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.Driver
import java.sql.SQLException
import java.util.Properties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.api.assertThrows

class MysqlDirectServerTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = listOf("mysql:8.0", "mysql:8.4")

        // The driver is a test runtime dependency only: create it by name, as the plugin does with its own copy.
        private val driver: Driver =
            Class.forName("com.mysql.cj.jdbc.Driver").getDeclaredConstructor().newInstance() as Driver
    }

    private fun tab(mode: SslMode, ca: String? = null) = SslSettings(true, mode, ca, null, null)

    private fun url(image: String, database: String): String {
        val server = MysqlServers.container(image)
        return "jdbc:mysql://${server.host}:${server.firstMappedPort}/$database"
    }

    private fun connect(
        image: String,
        ssl: SslSettings,
        caFor: String = image,
        password: String = MysqlServers.rootPassword(image),
        database: String = "test",
    ): Connection {
        var spec = MysqlDirect.spec(url(image, database), null, emptyMap(), ssl)
        val pem: Path? = spec.trustPemPath?.let { MysqlServers.copyCa(caFor) }
        try {
            val truststore = pem?.let { MysqlTruststore.create(it) }
            try {
                if (truststore != null) spec = MysqlDirect.withTruststore(spec, truststore)
                val properties = Properties()
                properties.putAll(spec.properties)
                properties["user"] = "root"
                properties["password"] = password
                return driver.connect(spec.url, properties) ?: error("The driver did not accept the URL")
            } finally {
                truststore?.close()
            }
        } finally {
            pem?.let { Files.deleteIfExists(it) }
        }
    }

    private fun sslVersion(connection: Connection): String = connection.use {
        it.createStatement().use { st ->
            st.executeQuery(MysqlDirect.TLS_QUERY).use { rs ->
                assertTrue(rs.next())
                rs.getString(2)
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `require connects over TLS`(image: String) {
        assertTrue(sslVersion(connect(image, tab(SslMode.REQUIRE))).isNotEmpty())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `verify-ca with the trust store connects over TLS`(image: String) {
        assertTrue(sslVersion(connect(image, tab(SslMode.VERIFY_CA, "tab"))).isNotEmpty())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `verify-full with the trust store is refused because the host name is not in the certificate`(image: String) {
        assertThrows<SQLException> { connect(image, tab(SslMode.VERIFY_FULL, "tab")) }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a wrong password is an authentication failure`(image: String) {
        val e = assertThrows<SQLException> { connect(image, tab(SslMode.REQUIRE), password = "wrong") }
        assertTrue(MysqlDirect.isAuthenticationFailure(e))
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an unknown database is not an authentication failure`(image: String) {
        val e = assertThrows<SQLException> { connect(image, tab(SslMode.REQUIRE), database = "nope") }
        assertEquals(1049, e.errorCode)
        assertFalse(MysqlDirect.isAuthenticationFailure(e))
    }
}
