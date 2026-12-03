package dev.rowcrane.engine.core.direct

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TlsReportTest {

    @Test
    fun `a version reported by the server is seen`() {
        assertEquals(TlsReport.Seen("TLSv1.3"), TlsReport.of("TLSv1.3", Encryption.FULL_VERIFIED))
    }

    @Test
    fun `a version reported without guaranteed encryption is still seen`() {
        assertEquals(TlsReport.Seen("TLSv1.2"), TlsReport.of("TLSv1.2", Encryption.NOT_GUARANTEED))
    }

    @Test
    fun `no version with guaranteed encryption ends before the server`() {
        assertEquals(TlsReport.EndsBeforeServer, TlsReport.of(null, Encryption.UNVERIFIED))
    }

    @Test
    fun `no version without guaranteed encryption is none`() {
        assertEquals(TlsReport.None, TlsReport.of(null, Encryption.NOT_GUARANTEED))
    }
}
