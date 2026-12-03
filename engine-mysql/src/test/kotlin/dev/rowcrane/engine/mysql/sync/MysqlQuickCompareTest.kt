package dev.rowcrane.engine.mysql.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.compare.CompareMode
import dev.rowcrane.engine.core.compare.CompareOutcome
import dev.rowcrane.engine.core.compare.CountsReason
import dev.rowcrane.engine.core.compare.QuickCompareRun
import dev.rowcrane.engine.core.compare.TableComparison
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.Delete
import dev.rowcrane.engine.core.sync.Insert
import dev.rowcrane.engine.core.sync.Update
import dev.rowcrane.engine.mysql.MysqlIntrospector
import dev.rowcrane.engine.mysql.MysqlServers
import java.security.MessageDigest
import java.sql.Connection
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class MysqlQuickCompareTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images
    }

    private class Cancelled : RuntimeException()

    private val run = QuickCompareRun(MysqlSyncDialect, MysqlSyncDialect)

    /** Two fresh databases on the server of [image], one connection each, with the same tables filled as the tests expect. */
    private class Env(image: String) : AutoCloseable {
        val schemaA = "a_" + UUID.randomUUID().toString().replace("-", "")
        val schemaB = "b_" + UUID.randomUUID().toString().replace("-", "")
        val a: Connection = MysqlServers.rawConnection(image)
        val b: Connection = MysqlServers.rawConnection(image)

        init {
            exec(
                a,
                "CREATE DATABASE `$schemaA` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci",
                "CREATE TABLE `$schemaA`.t_same (id int PRIMARY KEY, name text)",
                "INSERT INTO `$schemaA`.t_same VALUES (1, 'one'), (2, 'two'), (3, 'three')",
                "CREATE TABLE `$schemaA`.t_diff (id int PRIMARY KEY, name text, doc json)",
                "INSERT INTO `$schemaA`.t_diff VALUES (1, 'a1', '{\"k\": 1}'), (2, 'a2', '{\"k\": 2}'), " +
                    "(3, 'old3', '{\"k\": 3}'), (4, 'old4', '{\"k\": 4}'), (5, 'five', '{\"k\": 5}'), " +
                    "(6, 'six', '{\"a\": 1, \"b\": 2}'), (7, 'seven', '{\"k\": 7}')",
                "CREATE TABLE `$schemaA`.t_nopk (id int, name text)",
                "INSERT INTO `$schemaA`.t_nopk VALUES (1, 'x'), (2, 'y')",
                "CREATE TABLE `$schemaA`.t_pkdiff (id int, code int, PRIMARY KEY (id))",
                "INSERT INTO `$schemaA`.t_pkdiff VALUES (1, 10), (2, 20)",
                "CREATE TABLE `$schemaA`.t_extra (id int PRIMARY KEY, name text, extra text)",
                "INSERT INTO `$schemaA`.t_extra VALUES (1, 'n1', 'e1'), (2, 'n2', 'e2')",
                "CREATE TABLE `$schemaA`.t_only_a (id int PRIMARY KEY)",
                "INSERT INTO `$schemaA`.t_only_a VALUES (1), (2), (3), (4)",
            )
            exec(
                b,
                "CREATE DATABASE `$schemaB` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci",
                "CREATE TABLE `$schemaB`.t_same (id int PRIMARY KEY, name text)",
                "INSERT INTO `$schemaB`.t_same VALUES (1, 'one'), (2, 'two'), (3, 'three')",
                "CREATE TABLE `$schemaB`.t_diff (id int PRIMARY KEY, name text, doc json)",
                "INSERT INTO `$schemaB`.t_diff VALUES (3, 'new3', '{\"k\": 3}'), (4, 'new4', '{\"k\": 4}'), " +
                    "(5, 'five', '{\"k\": 50}'), (6, 'six', '{\"b\": 2, \"a\": 1}'), (7, 'seven', '{\"k\": 7}'), " +
                    "(8, 'b8', '{\"k\": 8}')",
                "CREATE TABLE `$schemaB`.t_nopk (id int, name text)",
                "INSERT INTO `$schemaB`.t_nopk VALUES (1, 'x'), (2, 'y'), (3, 'z')",
                "CREATE TABLE `$schemaB`.t_pkdiff (id int, code int, PRIMARY KEY (code))",
                "INSERT INTO `$schemaB`.t_pkdiff VALUES (1, 10), (2, 20), (3, 30)",
                "CREATE TABLE `$schemaB`.t_extra (id int PRIMARY KEY, name text)",
                "INSERT INTO `$schemaB`.t_extra VALUES (1, 'n1'), (2, 'n2')",
                "CREATE TABLE `$schemaB`.t_only_b (id int PRIMARY KEY)",
                "INSERT INTO `$schemaB`.t_only_b VALUES (1), (2)",
            )
        }

        private fun exec(connection: Connection, vararg statements: String) {
            connection.createStatement().use { st -> statements.forEach { st.execute(it) } }
        }

        fun defs(connection: Connection, schema: String): List<TableDef> {
            val target = Target("t-$schema", schema, Engine.MYSQL, SafetyMetadata(readOnly = false), schema)
            return MysqlIntrospector(JdbcDbSession(target, connection)).introspect(setOf(schema)).schemas.single().tables
        }

        /** The row count and a checksum of every table of [schema], by table name. */
        fun fingerprint(connection: Connection, schema: String): Map<String, Pair<Long, String>> =
            defs(connection, schema).associate { def ->
                val rows = connection.createStatement().use { st ->
                    st.executeQuery("SELECT * FROM `$schema`.`${def.name}`").use { rs ->
                        val width = rs.metaData.columnCount
                        buildList { while (rs.next()) add((1..width).joinToString("|") { rs.getString(it).toString() }) }
                    }
                }
                val digest = MessageDigest.getInstance("SHA-256").digest(rows.sorted().joinToString("\n").toByteArray())
                def.name to (rows.size.toLong() to digest.joinToString("") { "%02x".format(it) })
            }

        override fun close() {
            listOf(a, b).forEach { runCatching { it.close() } }
        }
    }

    private fun Env.compare(
        sameEngine: Boolean = true,
        listLimit: Int = 100,
        checkCanceled: () -> Unit = {},
    ): Map<String, TableComparison> =
        run.run(a, b, defs(a, schemaA), defs(b, schemaB), sameEngine, listLimit, checkCanceled)
            .associateBy { (it.pair.a ?: it.pair.b)!!.name }

    @ParameterizedTest
    @MethodSource("images")
    fun `an identical table is IDENTICAL with every row the same`(image: String) {
        Env(image).use { env ->
            val result = env.compare().getValue("t_same")
            assertEquals(CompareMode.ROWS, result.pair.mode)
            assertEquals(CompareOutcome.IDENTICAL, result.outcome)
            assertEquals(3L, result.rowsA)
            assertEquals(3L, result.rowsB)
            assertEquals(3L, result.rows!!.same)
            assertTrue(result.rows!!.listed.isEmpty())
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `rows only in A, only in B and different are counted and listed in key order and equal JSON is the same`(image: String) {
        Env(image).use { env ->
            val result = env.compare().getValue("t_diff")
            val rows = result.rows!!
            assertEquals(CompareOutcome.DIFFERENT, result.outcome)
            assertEquals(2L, rows.onlyA)
            assertEquals(1L, rows.onlyB)
            assertEquals(3L, rows.different)
            assertEquals(2L, rows.same)
            assertEquals(7L, result.rowsA)
            assertEquals(6L, result.rowsB)
            assertEquals(listOf(1, 2, 3, 4, 5, 8), rows.listed.map { it.key.single() })
            assertTrue(rows.listed[0] is Insert)
            assertTrue(rows.listed[1] is Insert)
            assertTrue(rows.listed[5] is Delete)
            assertEquals(listOf("name"), (rows.listed[2] as Update).changed)
            assertEquals(listOf("name"), (rows.listed[3] as Update).changed)
            assertEquals(listOf("doc"), (rows.listed[4] as Update).changed)
            assertEquals("t_diff", result.layout!!.name)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table without a primary key is compared by count`(image: String) {
        Env(image).use { env ->
            val result = env.compare().getValue("t_nopk")
            assertEquals(CompareMode.COUNTS, result.pair.mode)
            assertEquals(CountsReason.NO_PRIMARY_KEY, result.pair.reason)
            assertEquals(CompareOutcome.COUNT_DIFFERS, result.outcome)
            assertEquals(2L, result.rowsA)
            assertEquals(3L, result.rowsB)
            assertNull(result.rows)
            assertNull(result.layout)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table whose primary key differs is compared by count`(image: String) {
        Env(image).use { env ->
            val result = env.compare().getValue("t_pkdiff")
            assertEquals(CompareMode.COUNTS, result.pair.mode)
            assertEquals(CountsReason.DIFFERENT_PRIMARY_KEY, result.pair.reason)
            assertEquals(CompareOutcome.COUNT_DIFFERS, result.outcome)
            assertEquals(2L, result.rowsA)
            assertEquals(3L, result.rowsB)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table only in A and a table only in B give their row count and no partner count`(image: String) {
        Env(image).use { env ->
            val all = env.compare()
            val onlyA = all.getValue("t_only_a")
            assertEquals(CompareOutcome.ONLY_A, onlyA.outcome)
            assertEquals(4L, onlyA.rowsA)
            assertNull(onlyA.rowsB)
            val onlyB = all.getValue("t_only_b")
            assertEquals(CompareOutcome.ONLY_B, onlyB.outcome)
            assertNull(onlyB.rowsA)
            assertEquals(2L, onlyB.rowsB)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a column only in A is listed as not compared and the rows are still compared`(image: String) {
        Env(image).use { env ->
            val result = env.compare().getValue("t_extra")
            assertEquals(CompareMode.ROWS, result.pair.mode)
            assertEquals(listOf("extra"), result.pair.notCompared)
            assertEquals(listOf("id", "name"), result.pair.columns)
            assertEquals(CompareOutcome.IDENTICAL, result.outcome)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a list limit of 2 keeps two differences and the full counts`(image: String) {
        Env(image).use { env ->
            val rows = env.compare(listLimit = 2).getValue("t_diff").rows!!
            assertEquals(listOf(1, 2), rows.listed.map { it.key.single() })
            assertEquals(2L, rows.onlyA)
            assertEquals(1L, rows.onlyB)
            assertEquals(3L, rows.different)
            assertEquals(2L, rows.same)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `with another engine on the two sides every pair is compared by count`(image: String) {
        Env(image).use { env ->
            val paired = env.compare(sameEngine = false).values.filter { it.pair.a != null && it.pair.b != null }
            assertEquals(5, paired.size)
            for (result in paired) {
                assertEquals(CompareMode.COUNTS, result.pair.mode)
                assertEquals(CountsReason.DIFFERENT_ENGINES, result.pair.reason)
                assertTrue(result.outcome == CompareOutcome.SAME_COUNT || result.outcome == CompareOutcome.COUNT_DIFFERS)
            }
            assertEquals(CompareOutcome.COUNT_DIFFERS, env.compare(sameEngine = false).getValue("t_diff").outcome)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a cancel on the second check propagates and leaves both connections as they were`(image: String) {
        Env(image).use { env ->
            val settings = { c: Connection -> Triple(c.autoCommit, c.isReadOnly, c.transactionIsolation) }
            val beforeA = settings(env.a)
            val beforeB = settings(env.b)
            var calls = 0
            assertThrows(Cancelled::class.java) {
                env.compare { if (++calls == 2) throw Cancelled() }
            }
            assertEquals(2, calls)
            assertEquals(beforeA, settings(env.a))
            assertEquals(beforeB, settings(env.b))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `nothing is written on either side`(image: String) {
        Env(image).use { env ->
            val beforeA = env.fingerprint(env.a, env.schemaA)
            val beforeB = env.fingerprint(env.b, env.schemaB)
            env.compare()
            env.compare(sameEngine = false)
            assertEquals(beforeA, env.fingerprint(env.a, env.schemaA))
            assertEquals(beforeB, env.fingerprint(env.b, env.schemaB))
        }
    }
}
