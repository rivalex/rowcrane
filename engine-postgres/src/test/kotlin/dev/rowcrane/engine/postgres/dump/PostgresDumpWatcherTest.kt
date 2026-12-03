package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpCancelledException
import dev.rowcrane.engine.postgres.PostgresServers
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.ALL
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.CopyBlocker
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.NEVER
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.NoProgress
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.database
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.drop
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** The cancel watcher thread of a dump: it ends with the dump, and it never swallows the caller's interrupt. */
class PostgresDumpWatcherTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        private const val WATCHER = "rowcrane-dump-cancel"

        private const val SMALL = "CREATE TABLE public.big AS SELECT g AS id FROM generate_series(1, 1000) g"

        private fun watchers(): List<Thread> = Thread.getAllStackTraces().keys.filter { it.name == WATCHER && it.isAlive }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump run with the interrupt flag set ends with the flag still set`(image: String, @TempDir dir: Path) {
        val source = database(image, SMALL)
        try {
            val flagAfter = AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>(null)
            val connection = PostgresServers.connect(image, source)
            val runner = Thread({
                Thread.currentThread().interrupt()
                try {
                    PostgresDump.dump(connection, source, ALL, dir.resolve("d.gz"), NoProgress(), NEVER, Clock.systemUTC(), "t")
                } catch (t: Throwable) {
                    failure.set(t)
                }
                flagAfter.set(Thread.currentThread().isInterrupted)
            }, "rowcrane-test-interrupted-dump")
            runner.start()
            runner.join(60_000)
            connection.close()
            assertFalse(runner.isAlive, "the dump did not end within 60 s")
            // The output channel of the dump is interruptible: it refuses to write on an interrupted thread.
            assertTrue(failure.get() is ClosedByInterruptException, failure.get()?.toString())
            assertTrue(flagAfter.get(), "the interrupt flag was cleared")
            assertFalse(Files.exists(dir.resolve("d.gz")))
            assertEquals(emptyList<Thread>(), watchers())
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `no cancel watcher thread is alive after a dump returns`(image: String, @TempDir dir: Path) {
        val source = database(image, SMALL)
        try {
            PostgresServers.connect(image, source).use {
                PostgresDump.dump(it, source, ALL, dir.resolve("d.gz"), NoProgress(), NEVER, Clock.systemUTC(), "t")
            }
            assertEquals(emptyList<Thread>(), watchers())
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `no cancel watcher thread is alive after a dump is cancelled during a COPY`(image: String, @TempDir dir: Path) {
        val source = database(image, SMALL)
        try {
            val flag = AtomicBoolean(false)
            val token = object : CancelToken {
                override val cancelled: Boolean get() = flag.get()
            }
            val out = dir.resolve("d.gz")
            PostgresServers.connect(image, source).use { c ->
                CopyBlocker(image, source, "public.big") { flag.set(true) }.use { blocker ->
                    assertThrows(DumpCancelledException::class.java) {
                        PostgresDump.dump(c, source, ALL, out, blocker.progress, token, Clock.systemUTC(), "t")
                    }
                    assertNull(blocker.failure.get())
                }
            }
            assertFalse(Files.exists(out))
            assertEquals(emptyList<Thread>(), watchers())
        } finally {
            drop(image, source)
        }
    }
}
