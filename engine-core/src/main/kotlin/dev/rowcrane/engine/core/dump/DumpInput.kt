package dev.rowcrane.engine.core.dump

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/** Size and modification time of a file, to tell whether it changed. */
public data class FileStamp(public val size: Long, public val lastModifiedMillis: Long) {
    public companion object {
        public fun of(path: Path): FileStamp =
            FileStamp(Files.size(path), Files.getLastModifiedTime(path).toMillis())
    }
}

/** An open gzip compressed dump file. Read the uncompressed bytes from [stream]; call [close] at the end. */
public class DumpInput private constructor(
    private val counter: CountingInput,
    /** The uncompressed dump bytes. A gzip stream that ends early throws [EOFException] or [ZipException]: map it with [truncated]. */
    public val stream: InputStream,
    /** Size of the file in bytes. */
    public val compressedTotal: Long,
    /** Size and modification time of the file when it was opened. */
    public val stamp: FileStamp,
) : AutoCloseable {
    /** Bytes read from the file so far. */
    public val compressedRead: Long get() = counter.count

    /** The failure to report when the gzip stream ended early at [line]. */
    public fun truncated(line: Long): RestoreFormatException = RestoreFormatException(line, FormatReason.TRUNCATED, null)

    /** Closes the stream and the file. */
    override fun close() {
        stream.close()
    }

    private class CountingInput(delegate: InputStream) : FilterInputStream(delegate) {
        var count: Long = 0
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) count++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) count += n
            return n
        }

        override fun skip(n: Long): Long {
            val skipped = super.skip(n)
            if (skipped > 0) count += skipped
            return skipped
        }

        override fun markSupported(): Boolean = false
    }

    public companion object {
        private const val BUFFER_SIZE = 64 * 1024

        /**
         * Opens [path]. Throws [RestoreFormatException] with [FormatReason.NOT_GZIP] when the first two bytes are not
         * `1f 8b`, and with [FormatReason.TRUNCATED] (line 0) when the gzip header itself is cut or damaged.
         */
        public fun open(path: Path): DumpInput {
            val stamp = FileStamp.of(path)
            val counter = CountingInput(Files.newInputStream(path))
            try {
                val buffered = BufferedInputStream(counter, BUFFER_SIZE)
                buffered.mark(2)
                val first = buffered.read()
                val second = buffered.read()
                if (first != 0x1f || second != 0x8b) throw RestoreFormatException(0, FormatReason.NOT_GZIP, null)
                buffered.reset()
                val gzip = try {
                    GZIPInputStream(buffered, BUFFER_SIZE)
                } catch (_: EOFException) {
                    throw RestoreFormatException(0, FormatReason.TRUNCATED, null)
                } catch (_: ZipException) {
                    throw RestoreFormatException(0, FormatReason.TRUNCATED, null)
                }
                return DumpInput(counter, gzip, stamp.size, stamp)
            } catch (e: Throwable) {
                counter.close()
                throw e
            }
        }
    }
}
