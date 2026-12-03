package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.OrphanForeignKey
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.ALL
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.checksums
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.counters
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.database
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.dump
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.model
import java.nio.file.Path
import java.sql.Connection
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

/** Helpers of the load tests (new database, empty database, orphan keys): fixtures, progress, tokens and server state. */
internal object MysqlRestoreLoadSupport {

    /** A cancel token the test flips. */
    class Flag : CancelToken {
        @Volatile
        var on = false
        override val cancelled: Boolean get() = on
    }

    /** Records every call of the progress. */
    class Recorder : RestoreProgress {
        val phases = ArrayList<String>()
        val statements = ArrayList<Pair<String, String?>>()
        val tables = ArrayList<Triple<String, Int, Int>>()
        var rows = 0L
        var lastRead: Pair<Long, Long>? = null
        var onTable: (String) -> Unit = {}

        override fun phase(name: String) {
            phases.add(name)
        }

        override fun statement(kind: String, objectName: String?) {
            statements.add(kind to objectName)
        }

        override fun table(name: String, index: Int, total: Int) {
            tables.add(Triple(name, index, total))
            onTable(name)
        }

        override fun rows(count: Long) {
            rows += count
        }

        override fun read(compressedBytes: Long, totalCompressedBytes: Long) {
            lastRead = compressedBytes to totalCompressedBytes
        }
    }

    /** A decider that must not be called. */
    val NEVER_ASKED = OrphanDecider { error("the decider must not be called") }

    /** A decider that gives [choice] to every key and records what it was asked. */
    class Choosing(private val choice: (OrphanForeignKey) -> OrphanChoice) : OrphanDecider {
        val asked = ArrayList<List<OrphanForeignKey>>()
        override fun decide(orphans: List<OrphanForeignKey>): Map<OrphanForeignKey, OrphanChoice> {
            asked.add(orphans)
            return orphans.associateWith(choice)
        }
    }

    fun newName(prefix: String = "rc_t"): String = prefix + "_" + UUID.randomUUID().toString().replace("-", "").take(16)

    /** A source database with the fixture of the dump tests, and its dump (whole). */
    class Fixture(val image: String, val source: String, val file: Path, val inventory: MysqlDumpInventory)

    fun fixture(image: String, dir: Path, scripts: ((String) -> List<String>)? = null): Fixture {
        val source = database(image, scripts ?: { MysqlDumpFidelityTest.fixture(image, it) })
        val file = dir.resolve("d-" + UUID.randomUUID() + ".sql.gz")
        dump(image, source, ALL, file)
        return Fixture(image, source, file, MysqlDumpReader.inventory(file))
    }

    /** The dump restored with the `mysql` client into a database of the same default character set the restore makes. */
    fun reference(image: String, file: Path): String {
        val name = newName("rc_ref")
        MysqlServers.rawConnection(image).use { MysqlRestoreTestSupport.execute(it, "CREATE DATABASE `$name` CHARACTER SET utf8mb4") }
        MysqlDumpSupport.restoreOk(image, name, file)
        return name
    }

    fun rows(image: String, db: String, sql: String): List<String> =
        MysqlDumpSupport.connect(image, db).use { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    val out = ArrayList<String>()
                    while (rs.next()) out.add((1..rs.metaData.columnCount).joinToString("|") { rs.getString(it) ?: "NULL" })
                    out
                }
            }
        }

    /** Every database of the server. */
    fun schemas(image: String): Set<String> =
        MysqlServers.rawConnection(image).use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT SCHEMA_NAME FROM information_schema.SCHEMATA").use { rs ->
                    val out = HashSet<String>()
                    while (rs.next()) out.add(rs.getString(1))
                    out
                }
            }
        }

    fun stages(image: String): Set<String> = schemas(image).filter { it.startsWith("rowcrane_stage_") }.toSet()

    /** The names of the base tables and views of [db]. */
    fun objects(image: String, db: String): List<String> =
        rows(image, db, "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME")

    /** The catalog, auto-commit and the pinned session variables of [c]. */
    fun session(c: Connection): List<String?> {
        val out = arrayListOf<String?>(c.catalog, c.autoCommit.toString())
        c.createStatement().use { st ->
            st.executeQuery(
                "SELECT @@session.time_zone, @@session.sql_mode, @@session.foreign_key_checks, @@session.unique_checks, " +
                    "@@session.character_set_client, @@session.character_set_connection, @@session.character_set_results, " +
                    "@@session.collation_connection",
            ).use { rs ->
                rs.next()
                for (i in 1..8) out.add(rs.getString(i))
            }
        }
        return out
    }

    /** Puts [c] in a session that differs from what a dump sets in every pinned variable. */
    fun unusualSession(c: Connection) {
        MysqlRestoreTestSupport.execute(
            c,
            "SET @@session.time_zone = '+05:00'",
            "SET @@session.sql_mode = 'ANSI_QUOTES,STRICT_TRANS_TABLES'",
            "SET @@session.foreign_key_checks = 1",
            "SET @@session.unique_checks = 1",
            "SET @@session.character_set_results = 'latin1'",
        )
    }

    /**
     * Asserts that [target] holds what [source] holds: the checksums, the AUTO_INCREMENT counters, the rows of the tables the
     * checksum cannot compare, and the model of [reference], which is the dump restored by the `mysql` client.
     */
    fun assertLikeSource(image: String, source: String, target: String, reference: String) {
        assertEquals(checksums(image, source, MysqlDumpFidelityTest.tables(image)), checksums(image, target, MysqlDumpFidelityTest.tables(image)))
        assertEquals(counters(image, source), counters(image, target))
        assertEquals(model(image, reference).schemas.single(), model(image, target).schemas.single())
        val jsons = "SELECT CONCAT_WS('|', id, IFNULL(CAST(js AS CHAR), 'n')) FROM jsons ORDER BY id"
        assertEquals(rows(image, source, jsons), rows(image, target, jsons))
        assertTrue(rows(image, target, jsons)[0].contains("中é"))
        val kinds = "SELECT CONCAT_WS('|', id, IFNULL(d, 'n'), IFNULL(dt, 'n'), IFNULL(ts, 'n'), IFNULL(HEX(bl), 'n'), IFNULL(txt, 'n')) FROM kinds ORDER BY id"
        assertEquals(rows(image, source, kinds), rows(image, target, kinds))
        assertTrue("0000-00-00" in rows(image, target, kinds)[0])
        for (view in listOf("v1", "v2")) {
            assertEquals(rows(image, source, "SELECT * FROM $view ORDER BY id"), rows(image, target, "SELECT * FROM $view ORDER BY id"))
        }
        assertEquals(3, rows(image, target, "SELECT * FROM v1").size)
        // The FULLTEXT index works and the foreign keys of the source are in the target.
        assertEquals(
            rows(image, source, "SELECT CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA = DATABASE() AND CONSTRAINT_TYPE = 'FOREIGN KEY' ORDER BY 1"),
            rows(image, target, "SELECT CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA = DATABASE() AND CONSTRAINT_TYPE = 'FOREIGN KEY' ORDER BY 1"),
        )
        assertEquals(
            rows(image, source, "SELECT COUNT(*) FROM kinds WHERE MATCH (txt) AGAINST ('plain')"),
            rows(image, target, "SELECT COUNT(*) FROM kinds WHERE MATCH (txt) AGAINST ('plain')"),
        )
    }

    /**
     * Holds a write lock on `[db].[table]` from a second connection from the moment [lock] is called, flips [flag] after
     * 600 ms and lets the lock go 1.5 s later. A statement of the restore that needs the table waits, and the cancel of
     * the watcher is what ends it.
     */
    class SlowTable(private val image: String, private val flag: Flag) {
        fun lock(db: String, table: String) {
            val c = MysqlServers.rawConnection(image)
            c.createStatement().use { it.execute("LOCK TABLES `$db`.`$table` WRITE") }
            Thread {
                Thread.sleep(600)
                flag.on = true
                Thread.sleep(1500)
                c.close()
            }.apply { isDaemon = true }.start()
        }
    }
}
