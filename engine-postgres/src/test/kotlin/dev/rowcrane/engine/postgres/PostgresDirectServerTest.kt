package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.direct.SslMode
import dev.rowcrane.engine.core.direct.SslSettings
import java.sql.Connection
import java.sql.SQLException
import java.util.Properties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PostgresDirectServerTest {

    private fun tab(mode: SslMode, ca: String? = null) = SslSettings(true, mode, ca, null, null)

    private fun connect(
        host: String,
        ssl: SslSettings,
        password: String = PostgresSslServer.PASSWORD,
        database: String = PostgresSslServer.DATABASE,
    ): Connection {
        val spec = PostgresDirect.spec(PostgresSslServer.url(host, database), null, emptyMap(), ssl)
        val properties = Properties()
        properties.putAll(spec.properties)
        properties["user"] = PostgresSslServer.USER
        properties["password"] = password
        return org.postgresql.Driver().connect(spec.url, properties)
            ?: error("The driver did not accept ${spec.url}")
    }

    private fun tls(connection: Connection): Boolean = connection.use {
        it.createStatement().use { st ->
            st.executeQuery(PostgresDirect.TLS_QUERY).use { rs ->
                assertTrue(rs.next())
                rs.getBoolean("ssl")
            }
        }
    }

    @Test
    fun `require without a CA connects over TLS`() {
        assertTrue(tls(connect("localhost", tab(SslMode.REQUIRE))))
    }

    @Test
    fun `verify-full with the CA connects to localhost`() {
        assertTrue(tls(connect("localhost", tab(SslMode.VERIFY_FULL, PostgresSslServer.caPath))))
    }

    @Test
    fun `verify-full with the CA refuses 127_0_0_1 because the host name is not in the certificate`() {
        assertThrows<SQLException> { connect("127.0.0.1", tab(SslMode.VERIFY_FULL, PostgresSslServer.caPath)) }
    }

    @Test
    fun `a wrong password is an authentication failure`() {
        val e = assertThrows<SQLException> { connect("localhost", tab(SslMode.REQUIRE), password = "wrong") }
        assertTrue(PostgresDirect.isAuthenticationFailure(e))
    }

    @Test
    fun `an unknown database is not an authentication failure`() {
        val e = assertThrows<SQLException> { connect("localhost", tab(SslMode.REQUIRE), database = "nope") }
        assertEquals("3D000", e.sqlState)
        assertFalse(PostgresDirect.isAuthenticationFailure(e))
    }
}
