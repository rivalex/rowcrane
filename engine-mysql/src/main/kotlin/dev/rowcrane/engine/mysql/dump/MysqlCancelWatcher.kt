package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.CancelToken
import java.sql.SQLException
import java.sql.Statement

/**
 * Polls [cancel] every 200 ms and, while [running] executes an action on a statement, cancels that statement once.
 * The polling thread is a daemon named [threadName].
 */
internal class MysqlCancelWatcher(
    private val cancel: CancelToken,
    private val threadName: String,
) {
    private val lock = Any()
    private var current: Statement? = null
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

    fun <T> running(statement: Statement, action: () -> T): T {
        synchronized(lock) {
            current = statement
            sent = false
        }
        try {
            return action()
        } finally {
            synchronized(lock) { current = null }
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
            val statement = current
            if (statement == null || sent) return
            sent = true
            try {
                statement.cancel()
            } catch (_: SQLException) {
                // The statement ends on its own or fails with its own error.
            }
        }
    }

    private companion object {
        const val WATCH_INTERVAL_MILLIS = 200L
    }
}
