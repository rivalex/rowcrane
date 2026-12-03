package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.direct.DirectConfigException
import dev.rowcrane.engine.core.direct.DirectConfigException.Reason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MysqlUrlsTest {

    private fun reason(url: String): Reason = assertThrows<DirectConfigException> { MysqlUrls.hosts(url) }.reason

    @Test
    fun `reads one host with and without a port`() {
        assertEquals(listOf("db.example.com"), MysqlUrls.hosts("jdbc:mysql://db.example.com:3306/app"))
        assertEquals(listOf("db.example.com"), MysqlUrls.hosts("jdbc:mysql://db.example.com/app"))
        assertEquals(listOf("db.example.com"), MysqlUrls.hosts("jdbc:mysql://db.example.com"))
        assertEquals(listOf("db.example.com"), MysqlUrls.hosts("jdbc:mysql://db.example.com?x=1"))
    }

    @Test
    fun `reads several hosts`() {
        assertEquals(listOf("h1", "h2", "h3"), MysqlUrls.hosts("jdbc:mysql://h1:3306,h2,h3:3307/app"))
    }

    @Test
    fun `reads ipv6 hosts without the brackets`() {
        assertEquals(listOf("::1"), MysqlUrls.hosts("jdbc:mysql://[::1]:3306/app"))
        assertEquals(listOf("::1", "2001:db8::2"), MysqlUrls.hosts("jdbc:mysql://[::1],[2001:db8::2]:3307/app"))
    }

    @Test
    fun `an empty authority has no host`() {
        assertEquals(emptyList<String>(), MysqlUrls.hosts("jdbc:mysql:///app"))
    }

    @Test
    fun `no host contains a comma`() {
        for (host in MysqlUrls.hosts("jdbc:mysql://h1,[::1],h3:1/app")) {
            assertEquals(false, host.contains(','))
        }
    }

    @Test
    fun `unsupported forms`() {
        for (url in listOf(
            "jdbc:mysql:loadbalance://h1,h2/app",
            "jdbc:mysql:replication://h1,h2/app",
            "jdbc:mysql+srv://h/app",
            "mysqlx://h/app",
            "jdbc:mysqlx://h/app",
            "jdbc:mysql://address=(host=h)(port=3306)/app",
            "jdbc:mysql://(host=h,port=3306)/app",
            "jdbc:mysql://user@h/app",
            "jdbc:mysql://user:pw@h/app",
        )) {
            assertEquals(Reason.UNSUPPORTED_URL_FORM, reason(url), url)
        }
    }

    @Test
    fun `another engine`() {
        assertEquals(Reason.NOT_THIS_ENGINE_URL, reason("jdbc:postgresql://h/app"))
        assertEquals(Reason.NOT_THIS_ENGINE_URL, reason("h/app"))
    }

    @Test
    fun `unparsable authorities`() {
        for (url in listOf(
            "jdbc:mysql://h:notaport/app",
            "jdbc:mysql://h:99999/app",
            "jdbc:mysql://h:/app",
            "jdbc:mysql://[::1/app",
            "jdbc:mysql://h1,,h2/app",
            "jdbc:mysql://:3306/app",
        )) {
            assertEquals(Reason.UNPARSABLE_URL, reason(url), url)
        }
    }

    @Test
    fun `replaces the existing database`() {
        assertEquals("jdbc:mysql://h:3306/test4", MysqlUrls.withDatabase("jdbc:mysql://h:3306/app", "test4"))
    }

    @Test
    fun `adds the database when the path is missing or a bare slash`() {
        assertEquals("jdbc:mysql://h:3306/test4", MysqlUrls.withDatabase("jdbc:mysql://h:3306", "test4"))
        assertEquals("jdbc:mysql://h:3306/test4", MysqlUrls.withDatabase("jdbc:mysql://h:3306/", "test4"))
    }

    @Test
    fun `keeps the query string byte for byte`() {
        assertEquals(
            "jdbc:mysql://h/test4?sslMode=REQUIRED&a=%20b+c&x",
            MysqlUrls.withDatabase("jdbc:mysql://h/app?sslMode=REQUIRED&a=%20b+c&x", "test4"),
        )
        assertEquals("jdbc:mysql://h/test4?x=1", MysqlUrls.withDatabase("jdbc:mysql://h?x=1", "test4"))
    }

    @Test
    fun `keeps a multi host and ipv6 authority`() {
        assertEquals(
            "jdbc:mysql://h1:3306,[::1]:3307/test4",
            MysqlUrls.withDatabase("jdbc:mysql://h1:3306,[::1]:3307/app", "test4"),
        )
    }

    @Test
    fun `percent encodes the database`() {
        assertEquals("jdbc:mysql://h/my%20db%3Fx", MysqlUrls.withDatabase("jdbc:mysql://h/app", "my db?x"))
    }

    @Test
    fun `withDatabase refuses what hosts refuses`() {
        assertEquals(
            Reason.UNSUPPORTED_URL_FORM,
            assertThrows<DirectConfigException> { MysqlUrls.withDatabase("jdbc:mysql:loadbalance://h/a", "x") }.reason,
        )
        assertEquals(
            Reason.NOT_THIS_ENGINE_URL,
            assertThrows<DirectConfigException> { MysqlUrls.withDatabase("jdbc:postgresql://h/a", "x") }.reason,
        )
    }

    @Test
    fun `rejects a blank database`() {
        assertThrows<IllegalArgumentException> { MysqlUrls.withDatabase("jdbc:mysql://h/app", " ") }
    }

    @Test
    fun `a url with a fragment is unsupported`() {
        for (url in listOf(
            "jdbc:mysql://h/app?x=1#&sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://h#x/app",
            "jdbc:mysql://h/app#",
        )) {
            assertEquals(Reason.UNSUPPORTED_URL_FORM, reason(url), url)
        }
        assertEquals(Reason.NOT_THIS_ENGINE_URL, reason("jdbc:postgresql://h/app#x"))
    }

    @Test
    fun `a bracketed host is ipv6 only with a colon and no comma`() {
        for (url in listOf(
            "jdbc:mysql://[localhost,prod.example.com]/app",
            "jdbc:mysql://[h1:3306,h2]/app",
            "jdbc:mysql://[localhost]/app",
            "jdbc:mysql://[]/app",
        )) {
            assertEquals(Reason.UNSUPPORTED_URL_FORM, reason(url), url)
        }
        assertEquals(listOf("::1"), MysqlUrls.hosts("jdbc:mysql://[::1]/app"))
    }

    @Test
    fun `withDatabase refuses a fragment`() {
        assertEquals(
            Reason.UNSUPPORTED_URL_FORM,
            assertThrows<DirectConfigException> { MysqlUrls.withDatabase("jdbc:mysql://h/app?x=1#y", "x") }.reason,
        )
    }
}
