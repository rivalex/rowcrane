package dev.rowcrane.engine.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CoalescingRunnerTest {

    /** Keeps the runnables for the test to run by hand. */
    private class QueueExecutor : Executor {
        val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            queue.addLast(command)
        }
    }

    @Test
    fun `runs the first task`() {
        val executor = QueueExecutor()
        val runner = CoalescingRunner(executor)
        val ran = mutableListOf<String>()
        runner.submit { ran += "A" }
        assertEquals(1, executor.queue.size)
        executor.queue.removeFirst().run()
        assertEquals(listOf("A"), ran)
    }

    @Test
    fun `only the last task submitted while one runs starts after it`() {
        val executor = QueueExecutor()
        val runner = CoalescingRunner(executor)
        val ran = mutableListOf<String>()
        runner.submit { ran += "A" }
        runner.submit { ran += "B" }
        runner.submit { ran += "C" }
        assertEquals(1, executor.queue.size)
        executor.queue.removeFirst().run()
        assertEquals(listOf("A"), ran)
        assertEquals(1, executor.queue.size)
        executor.queue.removeFirst().run()
        assertEquals(listOf("A", "C"), ran)
        assertTrue(executor.queue.isEmpty())
    }

    @Test
    fun `is idle after the last task`() {
        val executor = QueueExecutor()
        val runner = CoalescingRunner(executor)
        val ran = mutableListOf<String>()
        runner.submit { ran += "A" }
        runner.submit { ran += "C" }
        executor.queue.removeFirst().run()
        executor.queue.removeFirst().run()
        runner.submit { ran += "D" }
        assertEquals(1, executor.queue.size)
        executor.queue.removeFirst().run()
        assertEquals(listOf("A", "C", "D"), ran)
    }

    @Test
    fun `a throwing task still starts the waiting one`() {
        val executor = QueueExecutor()
        val runner = CoalescingRunner(executor)
        val ran = mutableListOf<String>()
        runner.submit { throw IllegalStateException("boom") }
        runner.submit { ran += "B" }
        val failing = executor.queue.removeFirst()
        try {
            failing.run()
        } catch (_: IllegalStateException) {
        }
        assertEquals(1, executor.queue.size)
        executor.queue.removeFirst().run()
        assertEquals(listOf("B"), ran)
    }

    @Test
    fun `a rejected execute is rethrown and a later submit runs`() {
        var rejecting = true
        val executor = Executor { command ->
            if (rejecting) {
                rejecting = false
                throw RejectedExecutionException("full")
            }
            command.run()
        }
        val runner = CoalescingRunner(executor)
        val ran = mutableListOf<String>()
        assertThrows<RejectedExecutionException> { runner.submit { ran += "A" } }
        assertTrue(ran.isEmpty())
        runner.submit { ran += "B" }
        assertEquals(listOf("B"), ran)
    }

    @Test
    fun `concurrent submits leave one task running at a time`() {
        val pool = Executors.newFixedThreadPool(4)
        val submitters = Executors.newFixedThreadPool(8)
        try {
            val runner = CoalescingRunner(pool)
            val active = AtomicInteger()
            val overlaps = AtomicInteger()
            val executed = AtomicInteger()
            val start = CountDownLatch(1)
            val submitted = CountDownLatch(8)
            val task = Runnable {
                if (active.incrementAndGet() != 1) overlaps.incrementAndGet()
                executed.incrementAndGet()
                repeat(1_000) { Thread.onSpinWait() }
                active.decrementAndGet()
            }
            repeat(8) {
                submitters.execute {
                    start.await()
                    repeat(100) { runner.submit(task) }
                    submitted.countDown()
                }
            }
            start.countDown()
            assertTrue(submitted.await(30, TimeUnit.SECONDS))
            // Nothing is submitted after this one, so it is never replaced and always runs.
            val last = CountDownLatch(1)
            runner.submit {
                task.run()
                last.countDown()
            }
            assertTrue(last.await(30, TimeUnit.SECONDS))
            assertEquals(0, overlaps.get())
            assertTrue(executed.get() >= 1)
        } finally {
            submitters.shutdownNow()
            pool.shutdownNow()
        }
    }
}
