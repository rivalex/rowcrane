package dev.rowcrane.engine.core.dump

import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

/** Creates dump files. */
public object DumpFile {
    /**
     * Creates [path] atomically with a single handle (owner read and write only on POSIX file systems, before any byte is written) and opens it for a
     * gzip compressed dump at compression [level]. Fails when the file already exists.
     */
    public fun open(path: Path, level: Int = Deflater.DEFAULT_COMPRESSION): DumpOutput {
        val options = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val channel = if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.newByteChannel(
                path,
                options,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
        } else {
            Files.newByteChannel(path, options)
        }
        try {
            return DumpOutput(path, Channels.newOutputStream(channel), level)
        } catch (e: Throwable) {
            try {
                channel.close()
            } finally {
                Files.deleteIfExists(path)
            }
            throw e
        }
    }
}

/** An open dump file. Write uncompressed bytes to [stream], then call [finish]; on any failure call [abort]. */
public class DumpOutput internal constructor(private val path: Path, file: OutputStream, level: Int = Deflater.DEFAULT_COMPRESSION) {
    private val counter = CountingStream(
        object : GZIPOutputStream(BufferedOutputStream(file, BUFFER_SIZE), BUFFER_SIZE) {
            init {
                def.setLevel(level)
            }
        },
    )
    private var closed = false

    /** Receives the uncompressed dump bytes. */
    public val stream: OutputStream get() = counter

    /** Uncompressed bytes written so far. */
    public val bytesWritten: Long get() = counter.count

    /** Completes the gzip stream and closes the file. @return the number of uncompressed bytes written. */
    public fun finish(): Long {
        if (!closed) {
            closed = true
            counter.close()
        }
        return counter.count
    }

    /** Closes the stream and deletes the file. Safe to call more than once and after [finish]. */
    public fun abort() {
        closed = true
        try {
            counter.close()
        } catch (_: java.io.IOException) {
            // The file is deleted anyway.
        } finally {
            Files.deleteIfExists(path)
        }
    }

    private class CountingStream(private val delegate: OutputStream) : OutputStream() {
        var count: Long = 0
            private set

        override fun write(b: Int) {
            delegate.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            count += len
        }

        override fun flush() = delegate.flush()

        override fun close() = delegate.close()
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
    }
}
