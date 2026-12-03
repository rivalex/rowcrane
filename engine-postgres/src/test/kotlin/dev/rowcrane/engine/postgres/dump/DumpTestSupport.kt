package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpProgress
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.postgres.PostgresIntrospector
import dev.rowcrane.engine.postgres.PostgresServers
import java.sql.Connection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals

/** Helpers shared by the dump tests that restore with psql and compare databases. */
object DumpTestSupport {

    val ALL = DumpOptions(DumpContent.STRUCTURE_AND_DATA, null, emptySet())

    val NEVER = object : CancelToken {
        override val cancelled: Boolean = false
    }

    open class NoProgress : DumpProgress {
        override fun phase(name: String) {}
        override fun table(name: String, index: Int, total: Int) {}
        override fun rows(count: Long) {}
        override fun bytes(count: Long) {}
    }

    fun scalar(c: Connection, sql: String): String? =
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    fun exec(image: String, database: String, sql: String) {
        PostgresServers.connect(image, database).use { c -> c.createStatement().use { it.execute(sql) } }
    }

    /** A new database on [image] filled with [sql]. */
    fun database(image: String, sql: String): String {
        val name = PostgresServers.emptyDatabase(image)
        exec(image, name, sql)
        return name
    }

    /** Restores [sql] with `psql -v ON_ERROR_STOP=1` into [database] and checks the exit code. */
    fun restoreInto(image: String, database: String, sql: String) {
        val (exit, output) = PostgresServers.runPsqlFileOn(image, database, sql.toByteArray(Charsets.UTF_8))
        assertEquals(0, exit, output)
    }

    /** Restores [sql] into a new empty database and returns its name. */
    fun restore(image: String, sql: String): String {
        val name = PostgresServers.emptyDatabase(image)
        restoreInto(image, name, sql)
        return name
    }

    fun drop(image: String, vararg databases: String?) = databases.filterNotNull().forEach { PostgresServers.dropDatabase(image, it) }

    fun model(image: String, database: String): SchemaModel = PostgresServers.session(image, database).use { session ->
        val m = PostgresDumpCatalog.withoutExtensionMembers(session, PostgresIntrospector(session).introspect())
        m.copy(
            schemas = m.schemas.map { s ->
                s.copy(
                    owner = null,
                    tables = s.tables.map { it.copy(owner = null) },
                    sequences = s.sequences.map { it.copy(owner = null) },
                    views = s.views.map { it.copy(owner = null) },
                )
            },
        )
    }

    /** `md5` of the rows of each table in [tables] (already quoted, qualified names). */
    fun checksums(image: String, database: String, tables: List<String>): Map<String, String?> =
        PostgresServers.connect(image, database).use { c ->
            tables.associateWith { scalar(c, "SELECT md5(string_agg(t::text, '|' ORDER BY t::text)) FROM $it t") }
        }

    fun counts(image: String, database: String, tables: List<String>): Map<String, String?> =
        PostgresServers.connect(image, database).use { c -> tables.associateWith { scalar(c, "SELECT count(*) FROM $it") } }

    fun sequenceValues(image: String, database: String): Map<String, String?> =
        PostgresServers.connect(image, database).use { c ->
            c.createStatement().use { st ->
                st.executeQuery(
                    "SELECT schemaname || '.' || sequencename, last_value FROM pg_sequences " +
                        "WHERE schemaname NOT IN ('pg_catalog', 'information_schema') ORDER BY 1",
                ).use { rs ->
                    val out = LinkedHashMap<String, String?>()
                    while (rs.next()) out[rs.getString(1)] = rs.getString(2)
                    out
                }
            }
        }

    /**
     * Makes the dump's `COPY` of [table] (`schema.name`) wait on a lock, deterministically: when the dump announces
     * that table, a second session takes an ACCESS EXCLUSIVE lock on it and a helper thread waits until `pg_locks`
     * shows the `COPY` as a waiter. Only then [whenBlocked] runs (with a third connection), so the action always hits
     * a `COPY` that is running. The lock is freed after 10 s whatever happens, so a missing reaction fails the
     * assertions of the test instead of hanging it. Use [progress] as the dump's progress and [close] in `finally`.
     */
    class CopyBlocker(
        private val image: String,
        private val database: String,
        private val table: String,
        private val whenBlocked: (Connection) -> Unit,
    ) : AutoCloseable {
        val failure = AtomicReference<String?>(null)
        private var locker: Connection? = null
        private var helper: Thread? = null
        private val done = CountDownLatch(1)

        val progress: DumpProgress = object : NoProgress() {
            override fun table(name: String, index: Int, total: Int) {
                if (name != table) return
                val lockSession = PostgresServers.connect(image, database)
                locker = lockSession
                lockSession.autoCommit = false
                // NOWAIT: fails loudly if the dump transaction already holds a conflicting lock on the table.
                lockSession.createStatement().use { it.execute("LOCK TABLE $table IN ACCESS EXCLUSIVE MODE NOWAIT") }
                helper = Thread({
                    try {
                        PostgresServers.connect(image, database).use { poller ->
                            val deadline = System.nanoTime() + 30_000_000_000L
                            var waiting = "0"
                            while (waiting != "1" && System.nanoTime() < deadline) {
                                waiting = scalar(
                                    poller,
                                    "SELECT count(*) FROM pg_locks WHERE relation = '$table'::regclass AND NOT granted",
                                ) ?: "0"
                                if (waiting != "1") Thread.sleep(20)
                            }
                            if (waiting != "1") failure.set("the COPY never waited on the lock of $table") else whenBlocked(poller)
                        }
                    } catch (t: Throwable) {
                        failure.set(t.toString())
                    } finally {
                        done.await(10, TimeUnit.SECONDS)
                        try {
                            lockSession.rollback()
                        } catch (_: java.sql.SQLException) {
                        }
                    }
                }, "rowcrane-test-lock-helper").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        override fun close() {
            done.countDown()
            try {
                helper?.join()
            } finally {
                try {
                    locker?.rollback()
                } finally {
                    locker?.close()
                }
            }
        }
    }
}
