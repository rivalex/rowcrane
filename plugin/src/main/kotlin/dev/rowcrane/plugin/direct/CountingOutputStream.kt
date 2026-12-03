package dev.rowcrane.plugin.direct

import java.io.OutputStream

/**
 * Discards every byte written to it and counts them.
 */
class CountingOutputStream : OutputStream() {
    var count: Long = 0
        private set

    override fun write(b: Int) {
        count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        count += len
    }
}
