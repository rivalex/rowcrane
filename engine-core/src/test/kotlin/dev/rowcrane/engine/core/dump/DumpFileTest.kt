package dev.rowcrane.engine.core.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.GZIPInputStream

class DumpFileTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `the file is created owner read and write only`() {
        assumeTrue(dir.fileSystem.supportedFileAttributeViews().contains("posix"))
        val path = dir.resolve("a.sql.gz")
        val out = DumpFile.open(path)
        try {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
        } finally {
            out.abort()
        }
    }

    @Test
    fun `an existing file is refused and left untouched`() {
        val path = dir.resolve("a.sql.gz")
        Files.writeString(path, "keep")
        org.junit.jupiter.api.assertThrows<java.nio.file.FileAlreadyExistsException> { DumpFile.open(path) }
        assertEquals("keep", Files.readString(path))
    }

    @Test
    fun `abort deletes the file`() {
        val path = dir.resolve("a.sql.gz")
        val out = DumpFile.open(path)
        out.stream.write("partial".toByteArray())
        out.abort()
        assertFalse(Files.exists(path))
    }

    @Test
    fun `gzip content decodes to what was written and the byte count is the uncompressed size`() {
        val path = dir.resolve("a.sql.gz")
        val text = "-- header\nSELECT 1;\n" + "caffè ".repeat(1000)
        val out = DumpFile.open(path)
        out.stream.write(text.toByteArray())
        val count = out.finish()
        assertEquals(text.toByteArray().size.toLong(), count)
        val decoded = GZIPInputStream(Files.newInputStream(path)).use { String(it.readAllBytes()) }
        assertEquals(text, decoded)
        assertTrue(Files.size(path) < count)
    }

    @Test
    fun `a file at level 1 and at level 9 decompress to the same text`() {
        val text = "-- header\nINSERT INTO t VALUES (1);\n".repeat(2000)
        val decoded = listOf(1, 9).map { level ->
            val path = dir.resolve("l$level.sql.gz")
            val out = DumpFile.open(path, level)
            out.stream.write(text.toByteArray())
            out.finish()
            GZIPInputStream(Files.newInputStream(path)).use { String(it.readAllBytes()) }
        }
        assertEquals(listOf(text, text), decoded)
        assertTrue(Files.size(dir.resolve("l1.sql.gz")) > Files.size(dir.resolve("l9.sql.gz")))
    }

    @Test
    fun `abort after finish still deletes the file`() {
        val path = dir.resolve("a.sql.gz")
        val out = DumpFile.open(path)
        out.finish()
        out.abort()
        assertFalse(Files.exists(path))
    }
}
