package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.direct.DirectConfigException
import dev.rowcrane.engine.core.direct.DirectConfigException.Reason
import dev.rowcrane.engine.core.direct.Encryption
import dev.rowcrane.engine.core.direct.SslMode
import dev.rowcrane.engine.core.direct.SslSettings
import dev.rowcrane.engine.core.direct.SslSource
import java.sql.SQLException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PostgresDirectTest {

    private val url = "jdbc:postgresql://db.example.com:5432/app"

    private fun tab(
        mode: SslMode?,
        enabled: Boolean = true,
        ca: String? = null,
        cert: String? = null,
        key: String? = null,
    ) = SslSettings(enabled, mode, ca, cert, key)

    @Test
    fun `rejects a url of another engine`() {
        val e = assertThrows<DirectConfigException> {
            PostgresDirect.spec("jdbc:mysql://h/db", null, emptyMap(), SslSettings.NONE)
        }
        assertEquals(Reason.NOT_THIS_ENGINE_URL, e.reason)
    }

    @Test
    fun `rejects the short form url`() {
        val e = assertThrows<DirectConfigException> {
            PostgresDirect.spec("jdbc:postgresql:app", null, emptyMap(), SslSettings.NONE)
        }
        assertEquals(Reason.NOT_THIS_ENGINE_URL, e.reason)
    }

    @Test
    fun `reports an unparsable url`() {
        val e = assertThrows<DirectConfigException> {
            PostgresDirect.spec("jdbc:postgresql://h:notaport/db", null, emptyMap(), SslSettings.NONE)
        }
        assertEquals(Reason.UNPARSABLE_URL, e.reason)
    }

    @Test
    fun `reads the hosts of a multi host url`() {
        val spec = PostgresDirect.spec("jdbc:postgresql://h1:5432,h2:5433/app", null, emptyMap(), SslSettings.NONE)
        assertEquals(listOf("h1", "h2"), spec.hosts)
    }

    @Test
    fun `sets the database and keeps the query`() {
        val spec = PostgresDirect.spec("jdbc:postgresql://h/app?connectTimeout=5", "other", emptyMap(), SslSettings.NONE)
        assertEquals("jdbc:postgresql://h/other?connectTimeout=5", spec.url)
    }

    @Test
    fun `keeps the url when the database is null`() {
        assertEquals(url, PostgresDirect.spec(url, null, emptyMap(), SslSettings.NONE).url)
    }

    @Test
    fun `drops user and password case insensitively`() {
        val spec = PostgresDirect.spec(
            url,
            null,
            mapOf("user" to "u", "PASSWORD" to "p", "Password" to "q", "ApplicationName" to "x"),
            SslSettings.NONE,
        )
        assertEquals(mapOf("ApplicationName" to "x"), spec.properties)
    }

    @Test
    fun `no ssl settings`() {
        val spec = PostgresDirect.spec(url, null, emptyMap(), SslSettings.NONE)
        assertEquals(SslSource.NONE, spec.sslSource)
        assertEquals(Encryption.NOT_GUARANTEED, spec.encryption)
        assertTrue(spec.properties.isEmpty())
    }

    @Test
    fun `a tab without a mode is none`() {
        val spec = PostgresDirect.spec(url, null, emptyMap(), tab(null))
        assertEquals(SslSource.NONE, spec.sslSource)
        assertEquals(Encryption.NOT_GUARANTEED, spec.encryption)
    }

    @Test
    fun `a disabled tab is none`() {
        val spec = PostgresDirect.spec(url, null, emptyMap(), tab(SslMode.VERIFY_FULL, enabled = false))
        assertEquals(SslSource.NONE, spec.sslSource)
        assertTrue(spec.properties.isEmpty())
    }

    @Test
    fun `tab require without a CA`() {
        val spec = PostgresDirect.spec(url, null, emptyMap(), tab(SslMode.REQUIRE))
        assertEquals(SslSource.SSL_TAB, spec.sslSource)
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
        assertEquals(mapOf("sslmode" to "require"), spec.properties)
    }

    @Test
    fun `tab require with a CA stays unverified`() {
        val spec = PostgresDirect.spec(url, null, emptyMap(), tab(SslMode.REQUIRE, ca = "/ca.pem"))
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
        assertEquals(mapOf("sslmode" to "require", "sslrootcert" to "/ca.pem"), spec.properties)
    }

    @Test
    fun `tab verify-ca with a CA`() {
        val spec = PostgresDirect.spec(url, null, emptyMap(), tab(SslMode.VERIFY_CA, ca = "/ca.pem"))
        assertEquals(Encryption.CA_VERIFIED, spec.encryption)
        assertEquals(mapOf("sslmode" to "verify-ca", "sslrootcert" to "/ca.pem"), spec.properties)
    }

    @Test
    fun `tab verify-full with a CA`() {
        val spec = PostgresDirect.spec(url, null, emptyMap(), tab(SslMode.VERIFY_FULL, ca = "/ca.pem"))
        assertEquals(Encryption.FULL_VERIFIED, spec.encryption)
        assertEquals(mapOf("sslmode" to "verify-full", "sslrootcert" to "/ca.pem"), spec.properties)
    }

    @Test
    fun `tab verify-ca without a CA uses the Java default trust store`() {
        val spec = PostgresDirect.spec(url, null, emptyMap(), tab(SslMode.VERIFY_CA))
        assertEquals(Encryption.CA_VERIFIED, spec.encryption)
        assertEquals(
            mapOf("sslmode" to "verify-ca", "sslfactory" to "org.postgresql.ssl.DefaultJavaSSLFactory"),
            spec.properties,
        )
    }

    @Test
    fun `tab verify-full without a CA uses the Java default trust store`() {
        val spec = PostgresDirect.spec(url, null, emptyMap(), tab(SslMode.VERIFY_FULL))
        assertEquals(Encryption.FULL_VERIFIED, spec.encryption)
        assertEquals("org.postgresql.ssl.DefaultJavaSSLFactory", spec.properties["sslfactory"])
    }

    @Test
    fun `tab maps the client certificate and key`() {
        val spec = PostgresDirect.spec(
            url,
            null,
            mapOf("user" to "u"),
            tab(SslMode.VERIFY_FULL, ca = "/ca.pem", cert = "/c.pem", key = "/k.pk8"),
        )
        assertEquals(
            mapOf(
                "sslmode" to "verify-full",
                "sslrootcert" to "/ca.pem",
                "sslcert" to "/c.pem",
                "sslkey" to "/k.pk8",
            ),
            spec.properties,
        )
    }

    @Test
    fun `url ssl key wins over the tab and nothing is added`() {
        val spec = PostgresDirect.spec(
            "$url?sslmode=verify-ca",
            null,
            mapOf("ApplicationName" to "x"),
            tab(SslMode.VERIFY_FULL, ca = "/ca.pem"),
        )
        assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource)
        assertEquals(Encryption.CA_VERIFIED, spec.encryption)
        assertEquals(mapOf("ApplicationName" to "x"), spec.properties)
    }

    @Test
    fun `driver property ssl key wins over the tab`() {
        val spec = PostgresDirect.spec(url, null, mapOf("sslmode" to "require"), tab(SslMode.VERIFY_FULL))
        assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource)
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
        assertEquals(mapOf("sslmode" to "require"), spec.properties)
    }

    @Test
    fun `an ssl key in another case is detected but not mapped`() {
        val spec = PostgresDirect.spec("$url?SSLMODE=verify-full", null, emptyMap(), tab(SslMode.VERIFY_FULL))
        assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource)
        assertEquals(Encryption.NOT_GUARANTEED, spec.encryption)
        assertEquals(emptyMap<String, String>(), spec.properties)
    }

    @Test
    fun `a custom socket factory lowers a verified mode to unverified`() {
        val spec = PostgresDirect.spec(
            "$url?sslmode=verify-full&sslfactory=org.postgresql.ssl.NonValidatingFactory",
            null,
            emptyMap(),
            SslSettings.NONE,
        )
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
    }

    @Test
    fun `a hostname verifier lowers a verified mode to unverified`() {
        val spec = PostgresDirect.spec(
            "$url?sslmode=verify-ca&sslhostnameverifier=com.example.Verifier",
            null,
            emptyMap(),
            SslSettings.NONE,
        )
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
    }

    @Test
    fun `the default java and libpq socket factories keep the verification`() {
        for (factory in listOf("org.postgresql.ssl.DefaultJavaSSLFactory", "org.postgresql.ssl.LibPQFactory")) {
            val spec = PostgresDirect.spec(
                "$url?sslmode=verify-full&sslfactory=$factory",
                null,
                emptyMap(),
                SslSettings.NONE,
            )
            assertEquals(Encryption.FULL_VERIFIED, spec.encryption, factory)
        }
    }

    @Test
    fun `sslmode verify-full from the url`() {
        val spec = PostgresDirect.spec("$url?sslmode=verify-full", null, emptyMap(), SslSettings.NONE)
        assertEquals(Encryption.FULL_VERIFIED, spec.encryption)
    }

    @Test
    fun `sslmode disable allow and prefer are not guaranteed`() {
        for (mode in listOf("disable", "allow", "prefer")) {
            val spec = PostgresDirect.spec("$url?sslmode=$mode", null, emptyMap(), SslSettings.NONE)
            assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource, mode)
            assertEquals(Encryption.NOT_GUARANTEED, spec.encryption, mode)
        }
    }

    @Test
    fun `unknown sslmode that looks like a verifying mode is not guaranteed`() {
        val spec = PostgresDirect.spec("$url?sslmode=verify_full", null, emptyMap(), SslSettings.NONE)
        assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource)
        assertEquals(Encryption.NOT_GUARANTEED, spec.encryption)
    }

    @Test
    fun `ssl true without a mode is fully verified`() {
        val spec = PostgresDirect.spec("$url?ssl=true", null, emptyMap(), SslSettings.NONE)
        assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource)
        assertEquals(Encryption.FULL_VERIFIED, spec.encryption)
    }

    @Test
    fun `ssl present and empty without a mode is fully verified`() {
        for (query in listOf("?ssl", "?ssl=")) {
            val spec = PostgresDirect.spec("$url$query", null, emptyMap(), SslSettings.NONE)
            assertEquals(SslSource.URL_OR_DRIVER_PROPERTIES, spec.sslSource, query)
            assertEquals(Encryption.FULL_VERIFIED, spec.encryption, query)
        }
    }

    @Test
    fun `ssl true in the driver properties is fully verified`() {
        val spec = PostgresDirect.spec(url, null, mapOf("ssl" to "true"), SslSettings.NONE)
        assertEquals(Encryption.FULL_VERIFIED, spec.encryption)
    }

    @Test
    fun `ssl true with sslmode prefer is not guaranteed`() {
        val spec = PostgresDirect.spec("$url?ssl=true&sslmode=prefer", null, emptyMap(), SslSettings.NONE)
        assertEquals(Encryption.NOT_GUARANTEED, spec.encryption)
    }

    @Test
    fun `ssl false is not guaranteed`() {
        val spec = PostgresDirect.spec("$url?ssl=false", null, emptyMap(), SslSettings.NONE)
        assertEquals(Encryption.NOT_GUARANTEED, spec.encryption)
    }

    @Test
    fun `the url sslmode wins over the driver property sslmode`() {
        val spec = PostgresDirect.spec(
            "$url?sslmode=require",
            null,
            mapOf("sslmode" to "require"),
            SslSettings.NONE,
        )
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
    }

    @Test
    fun `a conflicting ssl key reports the key and never the value`() {
        val e = assertThrows<DirectConfigException> {
            PostgresDirect.spec(
                "$url?sslmode=require",
                null,
                mapOf("SSLMODE" to "verify-full-secret"),
                SslSettings.NONE,
            )
        }
        assertEquals(Reason.CONFLICTING_SSL_KEY, e.reason)
        assertEquals("sslmode", e.detail)
        assertFalse(e.message!!.contains("verify-full-secret"))
        assertFalse(e.message!!.contains("require"))
    }

    @Test
    fun `the same ssl key with the same value is not a conflict`() {
        val spec = PostgresDirect.spec("$url?sslmode=require", null, mapOf("sslmode" to "require"), SslSettings.NONE)
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
    }

    @Test
    fun `every value of an ssl key is compared across sources`() {
        val e = assertThrows<DirectConfigException> {
            PostgresDirect.spec(
                "$url?sslmode=verify-full",
                null,
                linkedMapOf("SSLMODE" to "verify-full", "sslmode" to "require"),
                SslSettings.NONE,
            )
        }
        assertEquals(Reason.CONFLICTING_SSL_KEY, e.reason)
        assertEquals("sslmode", e.detail)
    }

    @Test
    fun `every value of an ssl key is compared across sources when the first matches`() {
        val e = assertThrows<DirectConfigException> {
            PostgresDirect.spec(
                "$url?sslmode=require",
                null,
                linkedMapOf("sslmode" to "require", "SSLMODE" to "verify-full"),
                SslSettings.NONE,
            )
        }
        assertEquals(Reason.CONFLICTING_SSL_KEY, e.reason)
        assertEquals("sslmode", e.detail)
    }

    @Test
    fun `the same value in two cases across sources is not a conflict`() {
        val spec = PostgresDirect.spec(
            "$url?sslmode=require",
            null,
            linkedMapOf("SSLMODE" to "require", "sslmode" to "require"),
            SslSettings.NONE,
        )
        assertEquals(Encryption.UNVERIFIED, spec.encryption)
    }

    @Test
    fun `an ssl key only in the other place is not a conflict`() {
        val spec = PostgresDirect.spec(
            "$url?sslmode=verify-ca",
            null,
            mapOf("sslrootcert" to "/ca.pem"),
            SslSettings.NONE,
        )
        assertEquals(Encryption.CA_VERIFIED, spec.encryption)
    }

    @Test
    fun `authentication failure SQLStates`() {
        assertTrue(PostgresDirect.isAuthenticationFailure(SQLException("x", "28P01")))
        assertTrue(PostgresDirect.isAuthenticationFailure(SQLException("x", "28000")))
        assertFalse(PostgresDirect.isAuthenticationFailure(SQLException("x", "3D000")))
        assertFalse(PostgresDirect.isAuthenticationFailure(SQLException("x")))
    }

    @Test
    fun `tls query reads pg_stat_ssl`() {
        assertTrue(PostgresDirect.TLS_QUERY.contains("pg_stat_ssl"))
        assertNull(PostgresDirect.spec(url, null, emptyMap(), SslSettings.NONE).trustPemPath)
    }

    @Test
    fun `tls version is null unless ssl is true`() {
        assertNull(PostgresDirect.tlsVersion(false, "TLSv1.3"))
        assertNull(PostgresDirect.tlsVersion(null, "TLSv1.3"))
        assertNull(PostgresDirect.tlsVersion("f", "TLSv1.3"))
        assertNull(PostgresDirect.tlsVersion("false", "TLSv1.3"))
        assertNull(PostgresDirect.tlsVersion("", "TLSv1.3"))
        assertNull(PostgresDirect.tlsVersion(1, "TLSv1.3"))
    }

    @Test
    fun `tls version of an encrypted session`() {
        assertEquals("TLSv1.3", PostgresDirect.tlsVersion(true, "TLSv1.3"))
        assertEquals("TLSv1.2", PostgresDirect.tlsVersion("true", "TLSv1.2"))
        assertEquals("TLSv1.2", PostgresDirect.tlsVersion("TRUE", "TLSv1.2"))
        assertEquals("TLSv1.2", PostgresDirect.tlsVersion("t", "TLSv1.2"))
        assertEquals("TLSv1.2", PostgresDirect.tlsVersion(" T ", " TLSv1.2 "))
    }

    @Test
    fun `tls version of an encrypted session without a version is empty, not null`() {
        assertEquals("", PostgresDirect.tlsVersion(true, null))
        assertEquals("", PostgresDirect.tlsVersion(true, ""))
        assertEquals("", PostgresDirect.tlsVersion("t", "  "))
    }

    private val transportKeys = listOf("socketFactory", "socketFactoryArg", "service")

    private fun transportDetail(url: String, properties: Map<String, String> = emptyMap()): String? {
        val e = assertThrows<DirectConfigException> { PostgresDirect.spec(url, null, properties, SslSettings.NONE) }
        assertEquals(Reason.TRANSPORT_OVERRIDE, e.reason)
        return e.detail
    }

    @Test
    fun `every transport key is refused in the url query and in the driver properties`() {
        for (key in transportKeys) {
            assertEquals(key, transportDetail("$url?$key=x"), "url $key")
            assertEquals(key, transportDetail(url, mapOf(key to "x")), "properties $key")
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
    fun `a transport key is refused before the conflict check and never echoes a value`() {
        assertEquals(
            "socketFactory",
            transportDetail("$url?sslmode=require&socketFactory=s3cr3t-marker", mapOf("sslmode" to "disable")),
        )
        val e = assertThrows<DirectConfigException> {
            PostgresDirect.spec("$url?service=s3cr3t-marker", null, emptyMap(), SslSettings.NONE)
        }
        assertFalse(e.message!!.contains("s3cr3t-marker"))
    }
}
