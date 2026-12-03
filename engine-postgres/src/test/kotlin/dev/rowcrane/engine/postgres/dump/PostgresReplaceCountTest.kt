package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.ReplacedTable
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.postgres.PostgresServers
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The exact row count of the replace plan against real servers, on every image: it runs only when asked, it has a
 * time limit and falls back to the estimate, it leaves an open transaction usable, and `precheck` and `replaceTables`
 * never run it. The lock of a second session is held before the call and released after it.
 */
class PostgresReplaceCountTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        private val SETS = "SET client_encoding = 'UTF8';\nSET standard_conforming_strings = on;\n" +
            "SET check_function_bodies = false;\nSET search_path = '';\n"

        private val P = TableRef("public", "p")

        /** The lowered time limit of a count, in seconds (0 would mean no limit). */
        private const val LIMIT = 1

        /** A plan, a precheck or a replace that waited for the lock instead of skipping the count takes at least this. */
        private const val TOO_SLOW_MILLIS = 3_000L

        private const val BLOCKED_BODY = "CREATE TABLE public.p (id integer);\nCREATE VIEW public.v AS\nSELECT 1 AS x;\n"
        private const val BLOCKED_TARGET = "CREATE TABLE p (id int); CREATE VIEW v AS SELECT 1 AS x;"
    }

    @TempDir
    lateinit var dir: Path

    private var counter = 0

    private fun hand(body: String): PostgresDumpInventory {
        fun count(pattern: String) = Regex(pattern, RegexOption.MULTILINE).findAll(body).count()
        val header = DumpHeader(
            rowcraneVersion = "test",
            engine = Engine.POSTGRESQL,
            serverVersion = "18.0",
            database = "d",
            createdUtc = Instant.parse("2026-11-06T10:00:00Z"),
            content = DumpContent.STRUCTURE_AND_DATA,
            ownersAndGrants = false,
            masked = false,
            objectCounts = linkedMapOf(
                "tables" to count("^CREATE (UNLOGGED )?TABLE "),
                "views" to count("^CREATE VIEW "),
                "sequences" to count("^CREATE SEQUENCE "),
                "extensions" to count("^CREATE EXTENSION "),
            ),
        )
        val path = dir.resolve("hand${counter++}.sql.gz")
        GZIPOutputStream(Files.newOutputStream(path)).use { it.write((header.render() + "\n" + SETS + "\n" + body).toByteArray(Charsets.UTF_8)) }
        return PostgresDumpReader.inventory(path)
    }

    private fun <T> onTarget(image: String, sql: String, action: (Connection) -> T): T {
        val database = PostgresServers.emptyDatabase(image)
        try {
            return PostgresServers.connect(image, database).use { c ->
                c.createStatement().use { it.execute(sql) }
                action(c)
            }
        } finally {
            DumpTestSupport.drop(image, database)
        }
    }

    /** [action] with `ACCESS EXCLUSIVE` on table `p` of the database of [target] held by a second session. */
    private fun <T> locked(image: String, target: Connection, action: () -> T): T {
        val database = DumpTestSupport.scalar(target, "SELECT current_database()")!!
        val second = PostgresServers.connect(image, database)
        try {
            second.autoCommit = false
            // A count without a query timeout would wait for ever: this makes it fail instead of hanging.
            second.createStatement().use { it.execute("SET idle_in_transaction_session_timeout = '10s'") }
            second.createStatement().use { it.execute("LOCK TABLE p IN ACCESS EXCLUSIVE MODE") }
            return action()
        } finally {
            runCatching { second.rollback() }
            second.close()
        }
    }

    private fun <T> timed(action: () -> T): Pair<T, Long> {
        val start = System.nanoTime()
        val value = action()
        return value to (System.nanoTime() - start) / 1_000_000
    }

    private val noProgress = object : RestoreProgress {
        override fun phase(name: String) {}
        override fun statement(kind: String, objectName: String?) {}
        override fun table(name: String, index: Int, total: Int) {}
        override fun rows(count: Long) {}
        override fun read(compressedBytes: Long, totalCompressedBytes: Long) {}
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a plan without the flag does not count and reports an estimate`(image: String) {
        val inventory = hand("CREATE TABLE public.p (id integer);\n")
        onTarget(image, "CREATE TABLE p (id int); INSERT INTO p SELECT g FROM generate_series(1, 7) g;") { c ->
            val table = PostgresRestore.replacePlan(c, inventory).replaced.single()
            assertEquals(P, table.table)
            assertEquals(false, table.exact)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a count blocked by a lock returns the estimate with exact false within the limit`(image: String) {
        val inventory = hand("CREATE TABLE public.p (id integer);\n")
        onTarget(image, "CREATE TABLE p (id int); INSERT INTO p SELECT g FROM generate_series(1, 7) g;") { c ->
            val estimate = DumpTestSupport.scalar(c, "SELECT reltuples::bigint FROM pg_class WHERE oid = 'p'::regclass")!!.toLong()
            val (plan, millis) = locked(image, c) { timed { PostgresRestore.replacePlanWithLimits(c, inventory, true, LIMIT) } }
            assertEquals(listOf(ReplacedTable(P, estimate, false)), plan.replaced)
            assertTrue(millis < TOO_SLOW_MILLIS, "took $millis ms")
            // Once the lock is released the same call counts exactly.
            assertEquals(listOf(ReplacedTable(P, 7, true)), PostgresRestore.replacePlanWithLimits(c, inventory, true, LIMIT).replaced)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a count that fails without auto-commit leaves the transaction usable`(image: String) {
        onTarget(image, "CREATE TABLE p (id int); INSERT INTO p SELECT g FROM generate_series(1, 7) g;") { c ->
            c.autoCommit = false
            locked(image, c) { assertNull(PostgresRestore.countRows(c, P, LIMIT)) }
            assertEquals("1", DumpTestSupport.scalar(c, "SELECT 1"))
            assertEquals(7L, PostgresRestore.countRows(c, P, LIMIT))
            assertEquals("1", DumpTestSupport.scalar(c, "SELECT 1"))
            c.rollback()
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `precheck and replaceTables run no count`(image: String) {
        assertTrue(PostgresRestore.COUNT_TIMEOUT_SECONDS * 1000L > TOO_SLOW_MILLIS, "a count would not be slower than the threshold")
        val inventory = hand(BLOCKED_BODY)
        onTarget(image, BLOCKED_TARGET) { c ->
            locked(image, c) {
                val (blockers, precheckMillis) = timed { PostgresRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory) }
                assertTrue(blockers.isNotEmpty())
                assertTrue(precheckMillis < TOO_SLOW_MILLIS, "precheck took $precheckMillis ms")
                // The blockers stop the replace right after its plan, before the backup touches the locked table.
                val database = DumpTestSupport.scalar(c, "SELECT current_database()")!!
                val (failure, replaceMillis) = timed {
                    runCatching {
                        PostgresRestore.replaceTables(
                            c, database, dir.resolve("none.sql.gz"), inventory, dir.resolve("backup.sql.gz"), "test", noProgress,
                            CancelToken.never, OrphanDecider { emptyMap() }, Clock.systemUTC(),
                        )
                    }.exceptionOrNull()
                }
                assertTrue(failure is RestoreBlockedException, failure.toString())
                assertTrue(replaceMillis < TOO_SLOW_MILLIS, "replaceTables took $replaceMillis ms")
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a locked table with a column default gives TABLES_IN_USE instead of waiting, and lock_timeout is put back`(image: String) {
        val inventory = hand("CREATE TABLE public.p (id integer DEFAULT 7);\n")
        onTarget(image, "CREATE TABLE p (id int DEFAULT 7);") { c ->
            val (plan, millis) = locked(image, c) { timed { PostgresRestore.replacePlanWithLimits(c, inventory, true, LIMIT, LIMIT) } }
            assertTrue(plan.blockers.any { it.kind == BlockerKind.TABLES_IN_USE }, plan.blockers.toString())
            assertTrue(millis < TOO_SLOW_MILLIS + 2_000L, "took $millis ms")
            assertEquals("0", DumpTestSupport.scalar(c, "SELECT current_setting('lock_timeout')"))
            // Without the lock the same check is clean.
            assertTrue(PostgresRestore.replacePlanWithLimits(c, inventory, true, LIMIT, LIMIT).blockers.none { it.kind == BlockerKind.TABLES_IN_USE })
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `several locked tables share one total limit`(image: String) {
        val names = (1..5).map { "t$it" }
        val inventory = hand(names.joinToString("") { "CREATE TABLE public.$it (id integer);\n" })
        onTarget(image, names.joinToString(" ") { "CREATE TABLE $it (id int);" }) { c ->
            val database = DumpTestSupport.scalar(c, "SELECT current_database()")!!
            val second = PostgresServers.connect(image, database)
            try {
                second.autoCommit = false
                second.createStatement().use { it.execute("SET idle_in_transaction_session_timeout = '30s'") }
                second.createStatement().use { it.execute("LOCK TABLE ${names.joinToString(", ")} IN ACCESS EXCLUSIVE MODE") }
                val (plan, millis) = timed { PostgresRestore.replacePlanWithLimits(c, inventory, true, LIMIT) }
                assertEquals(5, plan.replaced.size)
                assertTrue(plan.replaced.none { it.exact })
                // Five counts of one second each would take five seconds; the shared limit is two.
                assertTrue(millis < 4_000L, "took $millis ms")
            } finally {
                runCatching { second.rollback() }
                second.close()
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an estimate of exactly 100000 keeps exact false`(image: String) {
        val inventory = hand("CREATE TABLE public.p (id integer);\n")
        onTarget(image, "CREATE TABLE p (id int); INSERT INTO p SELECT g FROM generate_series(1, 5) g; UPDATE pg_class SET reltuples = 100000 WHERE oid = 'p'::regclass;") { c ->
            assertEquals(listOf(ReplacedTable(P, 100_000, false)), PostgresRestore.replacePlan(c, inventory, true).replaced)
        }
    }
}
