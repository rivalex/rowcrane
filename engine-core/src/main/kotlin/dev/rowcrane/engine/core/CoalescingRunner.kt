package dev.rowcrane.engine.core

import java.util.concurrent.Executor

/**
 * Runs at most one task at a time on [executor]. A task submitted while another runs replaces any task already
 * waiting, so only the latest one starts when the running task ends, normally or by exception.
 */
public class CoalescingRunner(private val executor: Executor) {
    private val lock = Any()
    private var running = false
    private var waiting: Runnable? = null

    /** Runs [task] on the executor now when idle, otherwise keeps it as the next task, dropping an older waiting one. */
    public fun submit(task: Runnable) {
        synchronized(lock) {
            if (running) {
                waiting = task
                return
            }
            running = true
        }
        start(task)
    }

    private fun start(task: Runnable) {
        try {
            executor.execute {
                try {
                    task.run()
                } finally {
                    next()
                }
            }
        } catch (e: Throwable) {
            synchronized(lock) {
                running = false
                waiting = null
            }
            throw e
        }
    }

    private fun next() {
        val following = synchronized(lock) {
            val task = waiting
            waiting = null
            if (task == null) running = false
            task
        }
        if (following != null) start(following)
    }
}
