package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.ReplaceForeignKey
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.CUSTOMERS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.CUSTOMER_ROWS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.Data
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.ORDERS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.ORDER_ROWS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.VIEW
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.whole
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.assertKinds
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.execute
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.inventory
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.isMysql57
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.kinds
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.named
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.server
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.withDatabase
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.testcontainers.mysql.MySQLContainer

/** `MysqlRestore.replacePlan` on MySQL 5.7, 8.0 and 8.4, and the name matching of a server with `lower_case_table_names` 1. */
class MysqlRestorePlanTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        private val lowerCase: MySQLContainer by lazy {
            MySQLContainer("mysql:8.0").withUsername("root").withCommand("--lower-case-table-names=1").also { it.start() }
        }

        @AfterAll
        @JvmStatic
        fun stopLowerCase() {
            if (lowerCaseStarted) lowerCase.stop()
        }

        @Volatile
        private var lowerCaseStarted = false

        private fun lowerCaseServer(): Connection {
            val container = lowerCase
            lowerCaseStarted = true
            return DriverManager.getConnection(container.jdbcUrl, container.username, container.password)
        }
    }

    @TempDir
    lateinit var dir: Path

    private val customersTable =
        "CREATE TABLE customers (id INT NOT NULL PRIMARY KEY, name VARCHAR(50), email VARCHAR(100))"
    private val orderTable =
        "CREATE TABLE `order` (id INT NOT NULL PRIMARY KEY, customer_id INT, CONSTRAINT fk_o FOREIGN KEY (customer_id) REFERENCES customers (id))"
    private val keptTable =
        "CREATE TABLE kept (id INT NOT NULL PRIMARY KEY, cid INT, CONSTRAINT fk_k FOREIGN KEY (cid) REFERENCES customers (id))"

    /** The blockers of a plan on [image]: [expected] plus the version blocker on 5.7, each once. */
    private fun assertPlanKinds(image: String, blockers: List<dev.rowcrane.engine.core.dump.RestoreBlocker>, vararg expected: BlockerKind) {
        val all = if (isMysql57(image)) expected.toList() + BlockerKind.REPLACE_NOT_SUPPORTED else expected.toList()
        assertKinds(blockers, *all.toTypedArray())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the replaced set is the dump tables that exist and the created set the others`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole(), listOf(VIEW))
        withDatabase(image, listOf(customersTable, "INSERT INTO customers VALUES (1, 'a', 'x'), (2, 'b', 'y')")) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, inventory, target, exactCounts = true)
                assertEquals(listOf(TableRef(null, "customers")), plan.replaced.map { it.table })
                assertEquals(2L, plan.replaced.single().estimatedRows)
                assertTrue(plan.replaced.single().exact)
                assertEquals(listOf(TableRef(null, "order")), plan.created)
                assertEquals(emptyList<ReplaceForeignKey>(), plan.foreignKeys)
                assertPlanKinds(image, plan.blockers)
                val estimate = MysqlRestore.replacePlan(c, inventory, target)
                assertFalse(estimate.replaced.single().exact)
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a data-only dump needs its tables in the target`(image: String) {
        val inventory = inventory(dir, DumpContent.DATA, whole())
        withDatabase(image, listOf(customersTable)) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, inventory, target)
                assertEquals(listOf(TableRef(null, "customers")), plan.replaced.map { it.table })
                assertEquals(emptyList<TableRef>(), plan.created)
                assertPlanKinds(image, plan.blockers, BlockerKind.REPLACE_TABLE_MISSING)
                assertEquals(listOf("order"), named(plan.blockers, BlockerKind.REPLACE_TABLE_MISSING))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump table or view named like a view of the target, or a dump view named like a table, is NAME_TAKEN`(image: String) {
        val withView = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole(), listOf(VIEW))
        // A dump table whose name is a view of the target.
        withDatabase(image, listOf("CREATE VIEW customers AS SELECT 1 AS id")) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, withView, target)
                assertPlanKinds(image, plan.blockers, BlockerKind.NAME_TAKEN)
                assertEquals(listOf("customers"), named(plan.blockers, BlockerKind.NAME_TAKEN))
                assertFalse(TableRef(null, "customers") in plan.created)
                assertFalse(plan.replaced.any { it.table.name == "customers" })
            }
        }
        // A dump view whose name is a table of the target: NAME_TAKEN but not VIEW_EXISTS.
        withDatabase(image, listOf("CREATE TABLE v_orders (id INT NOT NULL PRIMARY KEY)")) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, withView, target)
                assertPlanKinds(image, plan.blockers, BlockerKind.NAME_TAKEN)
                assertEquals(listOf("v_orders"), named(plan.blockers, BlockerKind.NAME_TAKEN))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump view that exists is VIEW_EXISTS and NAME_TAKEN`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole(), listOf(VIEW))
        withDatabase(image, listOf("CREATE VIEW v_orders AS SELECT 1 AS id")) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, inventory, target)
                assertPlanKinds(image, plan.blockers, BlockerKind.NAME_TAKEN, BlockerKind.VIEW_EXISTS)
                assertEquals(listOf("v_orders"), named(plan.blockers, BlockerKind.VIEW_EXISTS))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a view of the target over a replaced table is DEPENDENT_OBJECTS from 8_0`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4)))
        withDatabase(image, listOf(customersTable, "CREATE VIEW v_c AS SELECT id FROM customers", "CREATE TABLE other (id INT)", "CREATE VIEW v_o AS SELECT id FROM other")) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, inventory, target)
                if (isMysql57(image)) {
                    // The usage table does not exist before 8.0.13: nothing to read, and replace is refused anyway.
                    assertKinds(plan.blockers, BlockerKind.REPLACE_NOT_SUPPORTED)
                } else {
                    assertKinds(plan.blockers, BlockerKind.DEPENDENT_OBJECTS)
                    assertEquals(listOf("v_c"), named(plan.blockers, BlockerKind.DEPENDENT_OBJECTS))
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a foreign key of another database towards a replaced table is DEPENDENT_OBJECTS with its full name`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4)))
        withDatabase(image, listOf(customersTable, "CREATE TABLE unrelated (id INT NOT NULL PRIMARY KEY)")) { target ->
            withDatabase(image) { other ->
                server(image).use { c ->
                    execute(
                        c,
                        "CREATE TABLE `$other`.child (id INT NOT NULL PRIMARY KEY, cid INT, CONSTRAINT fk_x FOREIGN KEY (cid) REFERENCES `$target`.customers (id))",
                        "CREATE TABLE `$other`.child2 (id INT NOT NULL PRIMARY KEY, uid INT, CONSTRAINT fk_y FOREIGN KEY (uid) REFERENCES `$target`.unrelated (id))",
                    )
                    val plan = MysqlRestore.replacePlan(c, inventory, target)
                    assertPlanKinds(image, plan.blockers, BlockerKind.DEPENDENT_OBJECTS)
                    // Only the key towards the replaced table, not the one towards the kept table.
                    assertEquals(listOf("$other.child.fk_x"), named(plan.blockers, BlockerKind.DEPENDENT_OBJECTS))
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a target database that does not exist is DATABASE_MISSING in replace mode`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        val missing = "rc_missing_" + UUID.randomUUID().toString().replace("-", "").take(12)
        server(image).use { c ->
            val plan = MysqlRestore.replacePlan(c, inventory, missing)
            assertPlanKinds(image, plan.blockers, BlockerKind.DATABASE_MISSING)
            assertEquals(listOf(missing), named(plan.blockers, BlockerKind.DATABASE_MISSING))
            assertEquals(emptyList<ReplaceForeignKey>(), plan.foreignKeys)
            assertPlanKinds(image, MysqlRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory, missing), BlockerKind.DATABASE_MISSING)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a target the backup dump would refuse is BACKUP_NOT_POSSIBLE with the census lines, when something is replaced`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4)))
        withDatabase(image, listOf(customersTable, "CREATE PROCEDURE p1() BEGIN SELECT 1; END")) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, inventory, target)
                assertPlanKinds(image, plan.blockers, BlockerKind.BACKUP_NOT_POSSIBLE)
                assertEquals(listOf("procedure p1"), named(plan.blockers, BlockerKind.BACKUP_NOT_POSSIBLE))
            }
        }
        // A foreign key towards another database, on a kept table: the census is database-wide.
        withDatabase(image, listOf("CREATE TABLE parent (id INT NOT NULL PRIMARY KEY)")) { other ->
            val scripts = listOf(
                customersTable,
                "CREATE TABLE child (id INT NOT NULL PRIMARY KEY, pid INT, CONSTRAINT fk_far FOREIGN KEY (pid) REFERENCES `$other`.parent (id))",
            )
            withDatabase(image, scripts) { target ->
                server(image).use { c ->
                    val plan = MysqlRestore.replacePlan(c, inventory, target)
                    assertPlanKinds(image, plan.blockers, BlockerKind.BACKUP_NOT_POSSIBLE)
                    assertEquals(listOf("foreign key to another database child.fk_far"), named(plan.blockers, BlockerKind.BACKUP_NOT_POSSIBLE))
                }
            }
        }
        // Nothing replaced, no backup, no census.
        withDatabase(image, listOf("CREATE PROCEDURE p1() BEGIN SELECT 1; END")) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, inventory, target)
                assertEquals(emptyList<TableRef>(), plan.replaced.map { it.table })
                assertPlanKinds(image, plan.blockers)
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `only a table estimated below 100000 rows is counted exactly`(image: String) {
        val big = MysqlDumpFixtures.table("big", listOf(MysqlDumpFixtures.column("id"), MysqlDumpFixtures.column("v")))
        val small = MysqlDumpFixtures.table("small", listOf(MysqlDumpFixtures.column("id"), MysqlDumpFixtures.column("v")))
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(big, emptyList()), Data(small, emptyList())))
        val scripts = listOf(
            "CREATE TABLE big (id INT NOT NULL PRIMARY KEY AUTO_INCREMENT, v INT)",
            "CREATE TABLE small (id INT NOT NULL PRIMARY KEY, v INT)",
            "INSERT INTO small VALUES (1, 1), (2, 2), (3, 3)",
            "CREATE TABLE seed (n INT)",
            "INSERT INTO seed VALUES (1)",
        ) + List(9) { "INSERT INTO seed SELECT n FROM seed" } + listOf(
            "INSERT INTO big (v) SELECT a.n FROM seed a CROSS JOIN seed b",
            "ANALYZE TABLE big",
        )
        withDatabase(image, scripts) { target ->
            server(image).use { c ->
                if (!isMysql57(image)) execute(c, "SET SESSION information_schema_stats_expiry = 0")
                val plan = MysqlRestore.replacePlan(c, inventory, target, exactCounts = true)
                val bigRows = plan.replaced.single { it.table.name == "big" }
                val smallRows = plan.replaced.single { it.table.name == "small" }
                assertTrue(bigRows.estimatedRows >= 100_000, "estimate ${bigRows.estimatedRows}")
                assertFalse(bigRows.exact)
                assertTrue(smallRows.exact)
                assertEquals(3L, smallRows.estimatedRows)
                assertPlanKinds(image, plan.blockers)
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `all the exact counts share one time limit and each waits at most its own`(image: String) {
        val columns = listOf(MysqlDumpFixtures.column("id"))
        val inventory = inventory(
            dir,
            DumpContent.STRUCTURE_AND_DATA,
            listOf(Data(MysqlDumpFixtures.table("t1", columns), emptyList()), Data(MysqlDumpFixtures.table("t2", columns), emptyList())),
        )
        val scripts = listOf("CREATE TABLE t1 (id INT NOT NULL PRIMARY KEY)", "CREATE TABLE t2 (id INT NOT NULL PRIMARY KEY)")
        withDatabase(image, scripts) { target ->
            val server = MysqlServers.container(image)
            val url = "jdbc:mysql://${server.host}:${server.firstMappedPort}/$target"
            DriverManager.getConnection(url, server.username, server.password).use { locker ->
                execute(locker, "LOCK TABLES t1 WRITE, t2 WRITE")
                try {
                    server(image).use { c ->
                        val before = MysqlDumpSupport.scalar(c, "SELECT @@session.lock_wait_timeout")
                        val started = System.nanoTime()
                        // One count may wait 3 s and all together 4 s: the second table gets the 1 s that is left.
                        val plan = MysqlRestore.planReplace(c, inventory, target, true, 10, MysqlRestoreChecks.scratchNames(), 3, 4)
                        val seconds = (System.nanoTime() - started) / 1_000_000_000.0
                        assertTrue(seconds >= 3.5, "waited $seconds s")
                        assertTrue(seconds < 5.5, "waited $seconds s")
                        assertPlanKinds(image, plan.blockers, BlockerKind.TABLES_IN_USE)
                        assertEquals(listOf(false, false), plan.replaced.map { it.exact })
                        assertEquals(before, MysqlDumpSupport.scalar(c, "SELECT @@session.lock_wait_timeout"))
                    }
                } finally {
                    execute(locker, "UNLOCK TABLES")
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `one exact count waits at most its own limit when the total limit is far away`(image: String) {
        val columns = listOf(MysqlDumpFixtures.column("id"))
        val inventory = inventory(
            dir,
            DumpContent.STRUCTURE_AND_DATA,
            listOf(Data(MysqlDumpFixtures.table("t1", columns), emptyList()), Data(MysqlDumpFixtures.table("t2", columns), emptyList())),
        )
        val scripts = listOf("CREATE TABLE t1 (id INT NOT NULL PRIMARY KEY)", "CREATE TABLE t2 (id INT NOT NULL PRIMARY KEY)")
        withDatabase(image, scripts) { target ->
            val server = MysqlServers.container(image)
            val url = "jdbc:mysql://${server.host}:${server.firstMappedPort}/$target"
            DriverManager.getConnection(url, server.username, server.password).use { locker ->
                execute(locker, "LOCK TABLES t1 WRITE, t2 WRITE")
                try {
                    server(image).use { c ->
                        val before = MysqlDumpSupport.scalar(c, "SELECT @@session.lock_wait_timeout")
                        val started = System.nanoTime()
                        // One count may wait 1 s and all together 10 s: each of the two tables waits 1 s.
                        val plan = MysqlRestore.planReplace(c, inventory, target, true, 10, MysqlRestoreChecks.scratchNames(), 1, 10)
                        val seconds = (System.nanoTime() - started) / 1_000_000_000.0
                        assertTrue(seconds >= 1.5, "waited $seconds s")
                        assertTrue(seconds < 3.5, "waited $seconds s")
                        assertPlanKinds(image, plan.blockers, BlockerKind.TABLES_IN_USE)
                        assertEquals(listOf(false, false), plan.replaced.map { it.exact })
                        assertEquals(before, MysqlDumpSupport.scalar(c, "SELECT @@session.lock_wait_timeout"))
                    }
                } finally {
                    execute(locker, "UNLOCK TABLES")
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a trigger on a replaced table is TRIGGER_PRESENT, a trigger on a kept table is not`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4)))
        val scripts = listOf(
            customersTable,
            "CREATE TABLE other (id INT, v INT)",
            "CREATE TRIGGER tg_c BEFORE INSERT ON customers FOR EACH ROW SET NEW.name = NEW.name",
            "CREATE TRIGGER tg_o BEFORE INSERT ON other FOR EACH ROW SET NEW.v = 1",
        )
        withDatabase(image, scripts) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, inventory, target)
                // The backup dump refuses a target with any trigger, so BACKUP_NOT_POSSIBLE comes with it.
                assertPlanKinds(image, plan.blockers, BlockerKind.TRIGGER_PRESENT, BlockerKind.BACKUP_NOT_POSSIBLE)
                assertEquals(listOf("tg_c"), named(plan.blockers, BlockerKind.TRIGGER_PRESENT))
                assertEquals(listOf("trigger tg_c", "trigger tg_o"), named(plan.blockers, BlockerKind.BACKUP_NOT_POSSIBLE))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `foreign keys with a replaced table on either side are listed and added again when one side is kept`(image: String) {
        val scripts = listOf(customersTable, orderTable, keptTable, "CREATE TABLE unrelated (id INT NOT NULL PRIMARY KEY)")
        withDatabase(image, scripts) { target ->
            server(image).use { c ->
                // customers and order replaced, kept stays: fk_k is added again, fk_o (both replaced) comes from the dump.
                val structure = MysqlRestore.replacePlan(c, inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole()), target)
                assertEquals(
                    listOf(
                        ReplaceForeignKey("fk_k", TableRef(null, "kept"), TableRef(null, "customers"), true),
                        ReplaceForeignKey("fk_o", TableRef(null, "order"), TableRef(null, "customers"), false),
                    ),
                    structure.foreignKeys,
                )
                // Only customers replaced: both keys have a kept side.
                val one = MysqlRestore.replacePlan(c, inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4))), target)
                assertEquals(listOf(true, true), one.foreignKeys.map { it.addedAgain })
                // A data-only dump: every key is added again.
                val data = MysqlRestore.replacePlan(c, inventory(dir, DumpContent.DATA, whole()), target)
                assertEquals(listOf(true, true), data.foreignKeys.map { it.addedAgain })
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a key towards a table of the target that the dump does not create is no blocker in replace mode`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(ORDERS, ORDER_ROWS, 4)))
        withDatabase(image, listOf(customersTable)) { target ->
            server(image).use { c ->
                assertPlanKinds(image, MysqlRestore.replacePlan(c, inventory, target).blockers)
            }
        }
        withDatabase(image) { target ->
            server(image).use { c ->
                val plan = MysqlRestore.replacePlan(c, inventory, target)
                assertPlanKinds(image, plan.blockers, BlockerKind.OUTSIDE_FOREIGN_KEY)
                assertEquals(listOf("order.fk_order_customer -> customers"), named(plan.blockers, BlockerKind.OUTSIDE_FOREIGN_KEY))
                // The same answer through precheck, which does not repeat it.
                assertEquals(plan.blockers.map { it.kind }.toSet(), kinds(MysqlRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory, target)).toSet())
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table another session holds locked gives TABLES_IN_USE within the wait and the wait is put back`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4)))
        withDatabase(image, listOf(customersTable)) { target ->
            val server = MysqlServers.container(image)
            val url = "jdbc:mysql://${server.host}:${server.firstMappedPort}/$target"
            DriverManager.getConnection(url, server.username, server.password).use { locker ->
                execute(locker, "LOCK TABLES customers WRITE")
                try {
                    server(image).use { c ->
                        val before = MysqlDumpSupport.scalar(c, "SELECT @@session.lock_wait_timeout")
                        val started = System.nanoTime()
                        val plan = MysqlRestore.replacePlan(c, inventory, target, exactCounts = true, lockWaitSeconds = 1)
                        val seconds = (System.nanoTime() - started) / 1_000_000_000.0
                        assertTrue(seconds < 10, "waited $seconds s")
                        assertPlanKinds(image, plan.blockers, BlockerKind.TABLES_IN_USE)
                        assertFalse(plan.replaced.single().exact)
                        assertEquals(before, MysqlDumpSupport.scalar(c, "SELECT @@session.lock_wait_timeout"))
                    }
                } finally {
                    execute(locker, "UNLOCK TABLES")
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a connection with auto-commit off is refused by the plan`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        server(image).use { c ->
            c.autoCommit = false
            assertThrows(IllegalArgumentException::class.java) { MysqlRestore.replacePlan(c, inventory, "x") }
        }
    }

    // ---- lower_case_table_names ----

    private val usersTable = MysqlDumpFixtures.table(
        "Users",
        listOf(MysqlDumpFixtures.column("id", autoIncrement = true), MysqlDumpFixtures.column("name", "varchar(50)")),
    )

    private val usersDump get() = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(usersTable, listOf(listOf("1", "a")), 2)))

    @Test
    fun `a target started with lower_case_table_names 1 matches Users with users`() {
        val name = "rc_lc_" + UUID.randomUUID().toString().replace("-", "").take(12)
        lowerCaseServer().use { c ->
            execute(c, "CREATE DATABASE `$name`", "CREATE TABLE `$name`.`Users` (id INT NOT NULL PRIMARY KEY, name VARCHAR(50))")
            try {
                assertEquals(1, MysqlDumpSupport.scalar(c, "SELECT @@lower_case_table_names")!!.toInt())
                assertEquals("users", MysqlDumpSupport.scalar(c, "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = '$name'"))
                val inventory = usersDump
                val plan = MysqlRestore.replacePlan(c, inventory, name, exactCounts = true)
                assertEquals(listOf(TableRef(null, "Users")), plan.replaced.map { it.table })
                assertEquals(emptyList<TableRef>(), plan.created)
                assertEquals(emptyList<Any>(), plan.blockers)
                // The database name is matched without case too, in the new mode and in the replace mode.
                assertKinds(MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, name.uppercase()), BlockerKind.DATABASE_EXISTS)
                assertEquals(emptyList<Any>(), MysqlRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory, name.uppercase()))
                // An empty-mode target holding the table is not empty whatever the case of its name.
                assertKinds(MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, name.uppercase()), BlockerKind.OBJECTS_PRESENT)
            } finally {
                execute(c, "DROP DATABASE IF EXISTS `$name`")
            }
        }
    }

    @Test
    fun `a server with read_only on is TARGET_READ_ONLY on a connection that is not read-only`() {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        val name = "rc_ro_" + UUID.randomUUID().toString().replace("-", "").take(12)
        lowerCaseServer().use { c ->
            assertFalse(c.isReadOnly)
            execute(c, "SET GLOBAL read_only = ON")
            try {
                assertKinds(MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, name), BlockerKind.TARGET_READ_ONLY)
            } finally {
                execute(c, "SET GLOBAL read_only = OFF")
            }
            assertEquals(emptyList<Any>(), MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, name))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a target that keeps case does not match Users with users`(image: String) {
        withDatabase(image, listOf("CREATE TABLE users (id INT NOT NULL PRIMARY KEY, name VARCHAR(50))")) { target ->
            server(image).use { c ->
                assertEquals(0, MysqlDumpSupport.scalar(c, "SELECT @@lower_case_table_names")!!.toInt())
                val plan = MysqlRestore.replacePlan(c, usersDump, target)
                assertEquals(emptyList<TableRef>(), plan.replaced.map { it.table })
                assertEquals(listOf(TableRef(null, "Users")), plan.created)
                assertEquals(
                    emptyList<Any>(),
                    MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, usersDump, target.uppercase()),
                )
            }
        }
    }
}
