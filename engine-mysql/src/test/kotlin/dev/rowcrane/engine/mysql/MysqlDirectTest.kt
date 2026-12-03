package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.direct.DirectConfigException
import dev.rowcrane.engine.core.direct.DirectConfigException.Reason
import dev.rowcrane.engine.core.direct.Encryption
import dev.rowcrane.engine.core.direct.SslMode
import dev.rowcrane.engine.core.direct.SslSettings
import dev.rowcrane.engine.core.direct.SslSource
import java.nio.file.Path
import java.sql.SQLException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MysqlDirectTest {

    private val url = "jdbc:mysql://db.example.com:3306/app"
    private val cursor = "useCursorFetch" to "true"

    private fun tab(
        mode: SslMode?,
        enabled: Boolean = true,
        ca: String? = null,
        cert: String? = null,
        key: String? = null,
    ) = SslSettings(enabled, mode, ca, cert, key)

    private fun encryptionOf(query: String): Encryption =
        MysqlDirect.spec("$url?$query", null, emptyMap(), SslSettings.NONE).encryption

    @Test
    fun `rejects a url of another engine`() {
        val e = assertThrows<DirectConfigException> {
            MysqlDirect.spec("jdbc:postgresql://h/db", null, emptyMap(), SslSettings.NONE)
        }
        assertEquals(Reason.NOT_THIS_ENGINE_URL, e.reason)
    }

    @Test
    fun `rejects an unsupported url form`() {
        val e = assertThrows<DirectConfigException> {
            MysqlDirect.spec("jdbc:mysql:loadbalance://h1,h2/db", null, emptyMap(), SslSettings.NONE)
        }
        assertEquals(Reason.UNSUPPORTED_URL_FORM, e.reason)
    }

    @Test
    fun `reads the hosts`() {
        assertEquals(
            listOf("h1", "h2"),
            MysqlDirect.spec("jdbc:mysql://h1:3306,h2/app", null, emptyMap(), SslSettings.NONE).hosts,
        )
    }

    @Test
    fun `sets the database and keeps the query`() {
        val spec = MysqlDirect.spec("jdbc:mysql://h/app?connectTimeout=5", "other", emptyMap(), SslSettings.NONE)
        assertEquals("jdbc:mysql://h/other?connectTimeout=5", spec.url)
    }

    @Test
    fun `keeps the url when the database is null`() {
        assertEquals(url, MysqlDirect.spec(url, null, emptyMap(), SslSettings.NONE).url)
    }

    @Test
    fun `drops user and password case insensitively`() {
        val spec = MysqlDirect.spec(
            url,
            null,
            mapOf("user" to "u", "PASSWORD" to "p", "Password" to "q", "connectTimeout" to "5"),
            SslSettings.NONE,
        )
        assertEquals(mapOf("connectTimeout" to "5", cursor), spec.properties)
    }

    @Test
    fun `useCursorFetch is added when neither the url nor the driver properties name it`() {
        assertEquals("true", MysqlDirect.spec(url, null, emptyMap(), SslSettings.NONE).properties["useCursorFetch"])
        assertEquals("true", MysqlDirect.spec("$url?connectTimeout=5", null, emptyMap(), SslSettings.NONE).properties["useCursorFetch"])
    }

    @Test
    fun `a useCursorFetch of the url or the driver properties is kept in any case`() {
        val inUrl = MysqlDirect.spec("$url?USECURSORFETCH=false", null, emptyMap(), SslSettings.NONE)
        assertEquals(emptyMap<String, String>(), inUrl.properties)
        val inProperties = MysqlDirect.spec(url, null, mapOf("useCursorFetch" to "false"), SslSettings.NONE)
        assertEquals(mapOf("useCursorFetch" to "false"), inProperties.properties)
        val otherCase = MysqlDirect.spec(url, null, mapOf("usecursorfetch" to "false"), tab(SslMode.REQUIRE))
        assertEquals(mapOf("usecursorfetch" to "false", "sslMode" to "REQUIRED"), otherCase.properties)
    }

    @Test
    fun `no ssl settings`() {
        val spec = MysqlDirect.spec(url, null, emptyMap(), SslSettings.NONE)
        assertEquals(SslSource.NONE, spec.sslSource)
        assertEquals(Encryption.NOT_GUARANTEED, spec.encryption)
        assertEquals(mapOf(cursor), spec.properties)
        assertNull(spec.trustPemPath)
    }

    @Test
    fun `a tab without a mode or disabled is none`() {
        assertEquals(SslSource.NONE, MysqlDirect.spec(url, null, emptyMap(), tab(null)).sslSource)
        val disabled = MysqlDirect.spec(url, null, emptyMap(), tab(SslMode.VERIFY_FULL, enabled = false))
        assertEquals(SslSource.NONE, disabled.sslSource)
        assertEquals(mapOf(cursor), disabled.properties)
    }

    @Test
    fun `tab require`() {
        val spec = MysqlDirect.spec(url, null, emptyMap(), tab(SslMode.REQUIRE))
        assertEquals(SslSource.SSL_TAB, spec.sslSource)
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
        assertEquals(mapOf("sslMode" to "REQUIRED", cursor), spec.properties)
        assertNull(spec.trustPemPath)
    }

    @Test
    fun `tab verify-ca with a CA`() {
        val spec = MysqlDirect.spec(url, null, emptyMap(), tab(SslMode.VERIFY_CA, ca = "/ca.pem"))
        assertEquals(Encryption.CA_VERIFIED, spec.encryption)
        assertEquals(mapOf("sslMode" to "VERIFY_CA", cursor), spec.properties)
        assertEquals("/ca.pem", spec.trustPemPath)
    }

    @Test
    fun `tab verify-full with a CA`() {
        val spec = MysqlDirect.spec(url, null, emptyMap(), tab(SslMode.VERIFY_FULL, ca = "/ca.pem"))
        assertEquals(Encryption.FULL_VERIFIED, spec.encryption)
        assertEquals(mapOf("sslMode" to "VERIFY_IDENTITY", cursor), spec.properties)
        assertEquals("/ca.pem", spec.trustPemPath)
    }

    @Test
    fun `tab verifying mode without a CA uses the default trust store`() {
        for (mode in listOf(SslMode.VERIFY_CA, SslMode.VERIFY_FULL)) {
            val spec = MysqlDirect.spec(url, null, emptyMap(), tab(mode))
            assertNull(spec.trustPemPath, mode.name)
            assertEquals(2, spec.properties.size, mode.name)
        }
    }

    @Test
    fun `tab keeps the other driver properties`() {
        val spec = MysqlDirect.spec(url, null, mapOf("connectTimeout" to "5"), tab(SslMode.REQUIRE))
        assertEquals(mapOf("connectTimeout" to "5", "sslMode" to "REQUIRED", cursor), spec.properties)
    }

    @Test
    fun `a client certificate or key on the tab is unsupported`() {
        for (settings in listOf(
            tab(SslMode.VERIFY_FULL, ca = "/ca.pem", cert = "/c.pem"),
            tab(SslMode.VERIFY_FULL, ca = "/ca.pem", key = "/k.pem"),
            tab(SslMode.REQUIRE, cert = "/c.pem", key = "/k.pem"),
        )) {
            val e = assertThrows<DirectConfigException> { MysqlDirect.spec(url, null, emptyMap(), settings) }
            assertEquals(Reason.CLIENT_CERTIFICATE_UNSUPPORTED, e.reason)
        }
    }

    @Test
    fun `url sslMode wins over the tab and nothing is added`() {
        val spec = MysqlDirect.spec(
            "$url?sslMode=VERIFY_CA",
            null,
            mapOf("connectTimeout" to "5"),
            tab(SslMode.VERIFY_FULL, ca = "/ca.pem"),
        )
        assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource)
        assertEquals(Encryption.CA_VERIFIED, spec.encryption)
        assertEquals(mapOf("connectTimeout" to "5", cursor), spec.properties)
        assertNull(spec.trustPemPath)
    }

    @Test
    fun `driver property sslMode wins over the tab`() {
        val spec = MysqlDirect.spec(url, null, mapOf("sslMode" to "REQUIRED"), tab(SslMode.VERIFY_FULL))
        assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource)
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
        assertEquals(mapOf("sslMode" to "REQUIRED", cursor), spec.properties)
    }

    @Test
    fun `every ssl key of the driver disables the tab mapping`() {
        for (key in listOf(
            "trustCertificateKeyStoreUrl",
            "trustCertificateKeyStoreType",
            "trustCertificateKeyStorePassword",
            "fallbackToSystemTrustStore",
            "clientCertificateKeyStoreUrl",
            "clientCertificateKeyStoreType",
            "clientCertificateKeyStorePassword",
            "fallbackToSystemKeyStore",
        )) {
            val spec = MysqlDirect.spec("$url?$key=x", null, emptyMap(), tab(SslMode.VERIFY_FULL, ca = "/ca.pem"))
            assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource, key)
            assertEquals(Encryption.NOT_GUARANTEED, spec.encryption, key)
            assertNull(spec.trustPemPath, key)
        }
    }

    @Test
    fun `a client certificate key in the url is used as it is`() {
        val spec = MysqlDirect.spec(
            "$url?sslMode=VERIFY_CA&clientCertificateKeyStoreUrl=file:/c.p12",
            null,
            emptyMap(),
            SslSettings.NONE,
        )
        assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource)
        assertEquals(Encryption.CA_VERIFIED, spec.encryption)
    }

    @Test
    fun `sslMode values map to the encryption`() {
        assertEquals(Encryption.UNVERIFIED, encryptionOf("sslMode=REQUIRED"))
        assertEquals(Encryption.UNVERIFIED, encryptionOf("sslMode=required"))
        assertEquals(Encryption.CA_VERIFIED, encryptionOf("sslMode=VERIFY_CA"))
        assertEquals(Encryption.CA_VERIFIED, encryptionOf("sslMode=Verify_Ca"))
        assertEquals(Encryption.FULL_VERIFIED, encryptionOf("sslMode=VERIFY_IDENTITY"))
        assertEquals(Encryption.FULL_VERIFIED, encryptionOf("sslMode=verify_identity"))
    }

    @Test
    fun `other sslMode values are not guaranteed`() {
        for (mode in listOf("DISABLED", "PREFERRED", "disabled", "VERIFY_IDENTITY_", "verify-identity", "REQUIRE", "")) {
            val spec = MysqlDirect.spec("$url?sslMode=$mode", null, emptyMap(), SslSettings.NONE)
            assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource, mode)
            assertEquals(Encryption.NOT_GUARANTEED, spec.encryption, mode)
        }
    }

    @Test
    fun `sslMode present and empty is not guaranteed`() {
        for (query in listOf("sslMode", "sslMode=")) {
            assertEquals(Encryption.NOT_GUARANTEED, encryptionOf(query), query)
        }
        val spec = MysqlDirect.spec(url, null, mapOf("sslMode" to ""), SslSettings.NONE)
        assertEquals(Encryption.NOT_GUARANTEED, spec.encryption)
    }

    @Test
    fun `an ssl key in another case is detected but never raises the encryption`() {
        for (key in listOf("SSLMODE", "sslmode", "SslMode")) {
            val spec = MysqlDirect.spec("$url?$key=VERIFY_IDENTITY", null, emptyMap(), tab(SslMode.VERIFY_FULL))
            assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource, key)
            assertEquals(Encryption.NOT_GUARANTEED, spec.encryption, key)
            assertEquals(mapOf(cursor), spec.properties, key)
        }
        val inProperties = MysqlDirect.spec(url, null, mapOf("SSLMODE" to "VERIFY_IDENTITY"), SslSettings.NONE)
        assertEquals(Encryption.NOT_GUARANTEED, inProperties.encryption)
    }

    @Test
    fun `the exact key wins over a key in another case`() {
        val spec = MysqlDirect.spec(
            url,
            null,
            mapOf("SSLMODE" to "DISABLED", "sslMode" to "VERIFY_CA"),
            SslSettings.NONE,
        )
        assertEquals(Encryption.CA_VERIFIED, spec.encryption)
    }

    @Test
    fun `the url sslMode wins over the driver property sslMode`() {
        val spec = MysqlDirect.spec("$url?sslMode=REQUIRED", null, mapOf("sslMode" to "REQUIRED"), SslSettings.NONE)
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
    }

    @Test
    fun `a conflicting ssl key reports the key and never the value`() {
        val e = assertThrows<DirectConfigException> {
            MysqlDirect.spec("$url?sslMode=REQUIRED", null, mapOf("SSLMODE" to "VERIFY_CA_secret"), SslSettings.NONE)
        }
        assertEquals(Reason.CONFLICTING_SSL_KEY, e.reason)
        assertEquals("sslMode", e.detail)
        assertFalse(e.message!!.contains("VERIFY_CA_secret"))
        assertFalse(e.message!!.contains("REQUIRED"))
    }

    @Test
    fun `a conflict on a secret key reports the key only`() {
        val e = assertThrows<DirectConfigException> {
            MysqlDirect.spec(
                "$url?trustCertificateKeyStorePassword=one",
                null,
                mapOf("trustcertificatekeystorepassword" to "two"),
                SslSettings.NONE,
            )
        }
        assertEquals(Reason.CONFLICTING_SSL_KEY, e.reason)
        assertEquals("trustCertificateKeyStorePassword", e.detail)
        assertFalse(e.message!!.contains("one"))
        assertFalse(e.message!!.contains("two"))
    }

    @Test
    fun `the same ssl key with the same value is not a conflict`() {
        val spec = MysqlDirect.spec("$url?sslMode=REQUIRED", null, mapOf("sslMode" to "REQUIRED"), SslSettings.NONE)
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
    }

    @Test
    fun `an ssl key only in the other place is not a conflict`() {
        val spec = MysqlDirect.spec(
            "$url?sslMode=VERIFY_CA",
            null,
            mapOf("trustCertificateKeyStoreUrl" to "file:/t.p12"),
            SslSettings.NONE,
        )
        assertEquals(Encryption.CA_VERIFIED, spec.encryption)
    }

    @Test
    fun `legacy keys are refused in the url and in the driver properties`() {
        for (key in listOf("useSSL", "requireSSL", "verifyServerCertificate", "USESSL")) {
            val inUrl = assertThrows<DirectConfigException> {
                MysqlDirect.spec("$url?$key=true", null, emptyMap(), SslSettings.NONE)
            }
            assertEquals(Reason.LEGACY_SSL_KEYS, inUrl.reason, key)
            val inProperties = assertThrows<DirectConfigException> {
                MysqlDirect.spec(url, null, mapOf(key to "secret-value"), SslSettings.NONE)
            }
            assertEquals(Reason.LEGACY_SSL_KEYS, inProperties.reason, key)
            assertFalse(inProperties.message!!.contains("secret-value"), key)
        }
    }

    @Test
    fun `legacy keys are refused even with sslMode and a tab`() {
        val e = assertThrows<DirectConfigException> {
            MysqlDirect.spec("$url?sslMode=REQUIRED&useSSL=false", null, emptyMap(), tab(SslMode.REQUIRE))
        }
        assertEquals(Reason.LEGACY_SSL_KEYS, e.reason)
    }

    @Test
    fun `url query values are decoded`() {
        assertEquals(Encryption.CA_VERIFIED, encryptionOf("sslMode=VERIFY%5FCA"))
    }

    @Test
    fun `an undecodable query is unparsable`() {
        val e = assertThrows<DirectConfigException> {
            MysqlDirect.spec("$url?sslMode=%zz", null, emptyMap(), SslSettings.NONE)
        }
        assertEquals(Reason.UNPARSABLE_URL, e.reason)
    }

    @Test
    fun `withTruststore adds the trust store properties`() {
        val spec = MysqlDirect.spec(url, null, mapOf("connectTimeout" to "5"), tab(SslMode.VERIFY_CA, ca = "/ca.pem"))
        val path = Path.of("/tmp/store.p12")
        val result = MysqlDirect.withTruststore(spec, Truststore(path, "pw"))
        assertEquals(
            mapOf(
                "connectTimeout" to "5",
                "sslMode" to "VERIFY_CA",
                "trustCertificateKeyStoreUrl" to path.toUri().toString(),
                "trustCertificateKeyStoreType" to "PKCS12",
                "trustCertificateKeyStorePassword" to "pw",
                "fallbackToSystemTrustStore" to "false",
                cursor,
            ),
            result.properties,
        )
        assertTrue(result.properties.getValue("trustCertificateKeyStoreUrl").startsWith("file:"))
        assertEquals(spec.url, result.url)
        assertEquals(spec.encryption, result.encryption)
        assertEquals(spec.trustPemPath, result.trustPemPath)
    }

    @Test
    fun `a truststore never prints its password`() {
        assertFalse(Truststore(Path.of("/tmp/store.p12"), "pw-secret").toString().contains("pw-secret"))
    }

    @Test
    fun `authentication failure is vendor code 1045`() {
        assertTrue(MysqlDirect.isAuthenticationFailure(SQLException("x", "28000", 1045)))
        assertFalse(MysqlDirect.isAuthenticationFailure(SQLException("x", "42000", 1049)))
        assertFalse(MysqlDirect.isAuthenticationFailure(SQLException("x", "28000")))
    }

    @Test
    fun `tls query reads Ssl_version`() {
        assertEquals("SHOW SESSION STATUS LIKE 'Ssl_version'", MysqlDirect.TLS_QUERY)
    }

    private val transportKeys = listOf(
        "socketFactory",
        "socksProxyHost",
        "socksProxyPort",
        "socksProxyRemoteDns",
        "protocol",
        "path",
        "namedPipePath",
        "propertiesTransform",
    )

    private fun transportDetail(url: String, properties: Map<String, String> = emptyMap()): String? {
        val e = assertThrows<DirectConfigException> { MysqlDirect.spec(url, null, properties, SslSettings.NONE) }
        assertEquals(Reason.TRANSPORT_OVERRIDE, e.reason)
        return e.detail
    }

    @Test
    fun `every transport key is refused in the url query and in the driver properties`() {
        for (key in transportKeys) {
            assertEquals(key, transportDetail("$url?$key=x"), "url $key")
            assertEquals(key, transportDetail(url, mapOf(key to "x")), "properties $key")
            assertEquals(key, transportDetail("$url?a=1&$key"), "url without value $key")
        }
    }

    @Test
    fun `transport keys are refused in another case`() {
        for (key in transportKeys) {
            val upper = key.uppercase()
            assertEquals(key, transportDetail("$url?$upper=x"), "url $upper")
            assertEquals(key, transportDetail(url, mapOf(upper to "x")), "properties $upper")
        }
    }

    @Test
    fun `a transport key is refused before the legacy and conflict checks and never echoes a value`() {
        assertEquals("socketFactory", transportDetail("$url?useSSL=true&socketFactory=s3cr3t-marker"))
        assertEquals(
            "socksProxyHost",
            transportDetail("$url?sslMode=REQUIRED", mapOf("sslMode" to "DISABLED", "socksProxyHost" to "s3cr3t-marker")),
        )
        val e = assertThrows<DirectConfigException> {
            MysqlDirect.spec("$url?path=s3cr3t-marker", null, emptyMap(), SslSettings.NONE)
        }
        assertFalse(e.message!!.contains("s3cr3t-marker"))
    }

    @Test
    fun `a key that only contains a transport key is not refused`() {
        val spec = MysqlDirect.spec("$url?pathology=1&myprotocol=2", null, mapOf("socketTimeout" to "5"), SslSettings.NONE)
        assertEquals(Encryption.NOT_GUARANTEED, spec.encryption)
    }

    @Test
    fun `a repeated query key keeps its last value`() {
        assertEquals(Encryption.NOT_GUARANTEED, encryptionOf("sslMode=VERIFY_IDENTITY&sslMode=DISABLED"))
        assertEquals(Encryption.FULL_VERIFIED, encryptionOf("sslMode=DISABLED&sslMode=VERIFY_IDENTITY"))
    }

    @Test
    fun `a fragment or a bracketed host list is an unsupported url form`() {
        for (u in listOf(
            "jdbc:mysql://h/app?x=1#&sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://h#x/app",
            "jdbc:mysql://[localhost,prod.example.com]/app",
            "jdbc:mysql://[h1:3306,h2]/app",
        )) {
            val e = assertThrows<DirectConfigException> { MysqlDirect.spec(u, null, emptyMap(), SslSettings.NONE) }
            assertEquals(Reason.UNSUPPORTED_URL_FORM, e.reason, u)
        }
    }

    @Test
    fun `a transport key with surrounding whitespace is refused as the driver trims it`() {
        for (key in transportKeys) {
            assertEquals(key, transportDetail("$url?$key =x"), key)
            assertEquals(key, transportDetail("$url? $key=x"), key)
            assertEquals(key, transportDetail("$url?a=1&\t$key=x"), key)
        }
    }

    @Test
    fun `a percent encoded transport key is refused`() {
        assertEquals("socksProxyHost", transportDetail("$url?%73ocksProxyHost=x"))
    }

    @Test
    fun `the driver trims the keys and values of the query before reading them`() {
        assertEquals(Encryption.NOT_GUARANTEED, encryptionOf("sslMode=VERIFY_IDENTITY&sslMode =DISABLED"))
        assertEquals(Encryption.NOT_GUARANTEED, encryptionOf("sslMode=VERIFY_IDENTITY& sslMode=DISABLED"))
        assertEquals(Encryption.FULL_VERIFIED, encryptionOf("sslMode=VERIFY_IDENTITY "))
    }

    @Test
    fun `one source holding the same ssl key in two cases with different values is a conflict`() {
        val e = assertThrows<DirectConfigException> {
            MysqlDirect.spec(
                "jdbc:mysql://prod.example.com/db?sslMode=VERIFY_IDENTITY",
                null,
                linkedMapOf("SSLMODE" to "VERIFY_IDENTITY", "sslMode" to "REQUIRED"),
                SslSettings.NONE,
            )
        }
        assertEquals(Reason.CONFLICTING_SSL_KEY, e.reason)
        assertEquals("sslMode", e.detail)
        assertFalse(e.message!!.contains("REQUIRED"))
    }

    @Test
    fun `the same conflict with the values swapped between the url and the properties`() {
        val e = assertThrows<DirectConfigException> {
            MysqlDirect.spec(
                "jdbc:mysql://prod.example.com/db?sslMode=REQUIRED",
                null,
                linkedMapOf("SSLMODE" to "REQUIRED", "sslMode" to "VERIFY_IDENTITY"),
                SslSettings.NONE,
            )
        }
        assertEquals(Reason.CONFLICTING_SSL_KEY, e.reason)
        assertEquals("sslMode", e.detail)
    }

    @Test
    fun `the same ssl key in two cases with the same value across sources is not a conflict`() {
        val spec = MysqlDirect.spec(
            "jdbc:mysql://prod.example.com/db?sslMode=REQUIRED",
            null,
            linkedMapOf("SSLMODE" to "REQUIRED", "sslMode" to "REQUIRED"),
            SslSettings.NONE,
        )
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
    }

    @Test
    fun `tls version is null for a null or blank value`() {
        assertNull(MysqlDirect.tlsVersion(null))
        assertNull(MysqlDirect.tlsVersion(""))
        assertNull(MysqlDirect.tlsVersion("   "))
    }

    @Test
    fun `tls version is the value of an encrypted session`() {
        assertEquals("TLSv1.3", MysqlDirect.tlsVersion("TLSv1.3"))
        assertEquals("TLSv1.2", MysqlDirect.tlsVersion(" TLSv1.2 "))
    }
}
