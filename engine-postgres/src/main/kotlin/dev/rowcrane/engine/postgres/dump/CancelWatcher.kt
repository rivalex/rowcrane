package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.dump.CancelToken
import org.postgresql.PGConnection
import java.sql.Connection
import java.sql.SQLException

/**
 * Polls [cancel] every 200 ms and, while [running] executes an action, cancels the running statement of [connection]
 * once. The polling thread is a daemon named [threadName].
 */
internal class CancelWatcher(
    private val connection: Connection,
    private val cancel: CancelToken,
    private val threadName: String,
) {
    private val lock = Any()
    private var inAction = false
    private var sent = false

    @Volatile
    private var stopped = false
    private var thread: Thread? = null

    fun start() {
        thread = Thread({
            try {
                while (!stopped) {
                    Thread.sleep(WATCH_INTERVAL_MILLIS)
                    if (cancel.cancelled) cancelRunningStatement()
                }
            } catch (_: InterruptedException) {
                // stop() asked the watcher to end.
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    fun <T> running(action: () -> T): T {
        synchronized(lock) {
            inAction = true
            sent = false
        }
        try {
            return action()
        } finally {
            synchronized(lock) { inAction = false }
        }
    }

    /** Never throws: an interrupt of the caller is remembered and set again once the watcher has ended. */
    fun stop() {
        stopped = true
        val watcher = thread ?: return
        watcher.interrupt()
        var interrupted = false
        while (watcher.isAlive) {
            try {
                watcher.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun cancelRunningStatement() {
        synchronized(lock) {
            if (!inAction || sent) return
            sent = true
            try {
                connection.unwrap(PGConnection::class.java).cancelQuery()
            } catch (_: SQLException) {
                // The statement ends on its own or fails with its own error.
            }
        }
    }

    private companion object {
        const val WATCH_INTERVAL_MILLIS = 200L
    }
}
