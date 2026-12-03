package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipException

class DumpInputTest {

    @TempDir
    lateinit var dir: Path

    private fun gzip(text: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(text.toByteArray()) }
        return bytes.toByteArray()
    }

    @Test
    fun `a plain text file is refused as not gzip`() {
        val path = dir.resolve("a.sql")
        Files.writeString(path, "-- header\nSELECT 1;\n")
        val e = assertThrows<RestoreFormatException> { DumpInput.open(path) }
        assertEquals(FormatReason.NOT_GZIP, e.reason)
        assertEquals(0L, e.line)
        assertNull(e.detail)
    }

    @Test
    fun `an empty file is refused as not gzip`() {
        val path = dir.resolve("a.sql.gz")
        Files.write(path, ByteArray(0))
        assertEquals(FormatReason.NOT_GZIP, assertThrows<RestoreFormatException> { DumpInput.open(path) }.reason)
    }

    @Test
    fun `a gzip file is read to the end`() {
        val path = dir.resolve("a.sql.gz")
        Files.write(path, gzip("-- header\nSELECT 1;\n"))
        DumpInput.open(path).use { assertEquals("-- header\nSELECT 1;\n", String(it.stream.readAllBytes())) }
    }

    @Test
    fun `a truncated gzip is reported as truncated at the line the caller gives when read to the end`() {
        val path = dir.resolve("a.sql.gz")
        val full = gzip("line\n".repeat(20000))
        Files.write(path, full.copyOf(full.size / 2))
        DumpInput.open(path).use { input ->
            val failure = assertThrows<java.io.IOException> { input.stream.readAllBytes() }
            assertTrue(failure is EOFException || failure is ZipException)
            val mapped = input.truncated(42)
            assertEquals(FormatReason.TRUNCATED, mapped.reason)
            assertEquals(42L, mapped.line)
            assertNull(mapped.detail)
        }
    }

    @Test
    fun `a gzip header cut short is reported as truncated`() {
        val path = dir.resolve("a.sql.gz")
        Files.write(path, byteArrayOf(0x1f, 0x8b.toByte(), 8))
        val e = assertThrows<RestoreFormatException> { DumpInput.open(path) }
        assertEquals(FormatReason.TRUNCATED, e.reason)
    }

    @Test
    fun `two concatenated gzip members are both read`() {
        val path = dir.resolve("a.sql.gz")
        Files.write(path, gzip("first\n") + gzip("second\n"))
        DumpInput.open(path).use { assertEquals("first\nsecond\n", String(it.stream.readAllBytes())) }
    }

    @Test
    fun `compressedRead reaches compressedTotal at the end`() {
        val path = dir.resolve("a.sql.gz")
        val noise = java.util.Base64.getEncoder().encodeToString(ByteArray(200_000).also { java.util.Random(7).nextBytes(it) })
        val bytes = gzip(noise) + gzip("tail\n")
        Files.write(path, bytes)
        DumpInput.open(path).use { input ->
            assertEquals(bytes.size.toLong(), input.compressedTotal)
            assertTrue(input.compressedRead < input.compressedTotal)
            input.stream.readAllBytes()
            assertEquals(input.compressedTotal, input.compressedRead)
        }
    }

    @Test
    fun `the stamp is the size and modification time of the file`() {
        val path = dir.resolve("a.sql.gz")
        Files.write(path, gzip("x"))
        DumpInput.open(path).use { assertEquals(FileStamp.of(path), it.stamp) }
    }

    @Test
    fun `FileStamp changes after the file is rewritten with another size`() {
        val path = dir.resolve("a.sql.gz")
        Files.write(path, gzip("short"))
        val before = FileStamp.of(path)
        Files.write(path, gzip("a much longer content ".repeat(100)))
        val after = FileStamp.of(path)
        assertNotEquals(before, after)
        assertNotEquals(before.size, after.size)
    }

    @Test
    fun `an error message holds only the fields of its class`() {
        val table = TableRef("public", "orders")
        val data = RestoreDataException(table, 3, 17, "total", "22P02", "invalid_text_representation", "orders_pk")
        assertEquals(
            "Restore stopped, data error in public.orders, row 3, file line 17, column total, " +
                "SQLState 22P02 (invalid_text_representation), constraint orders_pk",
            data.message,
        )
        val bare = RestoreDataException(table, null, null, null, null, null, null)
        assertEquals("Restore stopped, data error in public.orders", bare.message)
        assertEquals(
            "Restore stopped at line 5, CREATE TABLE t, SQLState 42P07: relation exists",
            RestoreStatementException(5, "CREATE TABLE", "t", "42P07", "relation exists").message,
        )
        assertEquals("Dump refused: NOT_GZIP", RestoreFormatException(0, FormatReason.NOT_GZIP, null).message)
        assertEquals("Restore cancelled", RestoreCancelledException().message)
        assertEquals("Restore aborted", RestoreAbortedException().message)
        assertEquals(
            "Restore blocked: DATABASE_EXISTS (shop); CLIENT_ENCODING_NOT_UTF8",
            RestoreBlockedException(
                listOf(RestoreBlocker(BlockerKind.DATABASE_EXISTS, listOf("shop")), RestoreBlocker(BlockerKind.CLIENT_ENCODING_NOT_UTF8, emptyList())),
            ).message,
        )
        assertEquals("Restore stopped, lock timeout on: public.orders", RestoreLockTimeoutException(listOf(table)).message)
    }

    @Test
    fun `detail is cut at 80 characters and control characters become question marks`() {
        val statement = "CREATE TABLE t (a text DEFAULT 'x\ty\nz\u0000');" + "-".repeat(100)
        val e = RestoreFormatException(9, FormatReason.UNSUPPORTED_STATEMENT, statement)
        assertEquals(80, e.detail!!.length)
        assertEquals(statement.take(80).map { if (it.isISOControl()) '?' else it }.joinToString(""), e.detail)
        assertTrue(e.detail.contains("x?y?z?"))
        assertFalse(e.message!!.any { it.isISOControl() })
        assertFalse(e.message!!.contains("-".repeat(80)))
    }
}
