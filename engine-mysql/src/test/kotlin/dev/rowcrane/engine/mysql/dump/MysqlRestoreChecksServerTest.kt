package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.RestoreBlockedException
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Flag
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.NEVER_ASKED
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.Recorder
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.Data
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.ORDERS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.ORDER_ROWS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.whole
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.assertKinds
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.execute
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.inventory
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.isMysql57
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.kinds
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.named
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.server
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.withAccount
import dev.rowcrane.engine.mysql.dump.MysqlRestoreTestSupport.withDatabase
import java.nio.file.Path
import java.time.Clock
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** `MysqlRestore.precheck` on MySQL 5.7, 8.0 and 8.4: each blocker produced once, and no blocker for a clean target. */
class MysqlRestoreChecksServerTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images
    }

    @TempDir
    lateinit var dir: Path

    private fun newName() = "rc_new_" + UUID.randomUUID().toString().replace("-", "").take(16)

    private val tablesOnly = listOf(
        "CREATE TABLE customers (id INT NOT NULL PRIMARY KEY, name VARCHAR(50), email VARCHAR(100))",
    )

    @ParameterizedTest
    @MethodSource("images")
    fun `a clean target has no blocker in the new and empty modes`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        server(image).use { c ->
            assertEquals(emptyList<Any>(), MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, newName()))
            withDatabase(image) { empty ->
                assertEquals(emptyList<Any>(), MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, empty))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a clean target has no blocker in replace mode but the version on 5_7`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        val scripts = tablesOnly + "CREATE TABLE `order` (id INT NOT NULL PRIMARY KEY, customer_id INT, title VARCHAR(80), note TEXT)"
        withDatabase(image, scripts) { target ->
            server(image).use { c ->
                val blockers = MysqlRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory, target)
                if (isMysql57(image)) assertKinds(blockers, BlockerKind.REPLACE_NOT_SUPPORTED) else assertEquals(emptyList<Any>(), blockers)
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `replace is not supported below 8_0 and only there, with the version as name`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        withDatabase(image) { target ->
            server(image).use { c ->
                val blockers = MysqlRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory, target)
                val version = MysqlDumpSupport.scalar(c, "SELECT VERSION()")
                if (isMysql57(image)) {
                    assertEquals(listOf(version), named(blockers, BlockerKind.REPLACE_NOT_SUPPORTED))
                } else {
                    assertFalse(BlockerKind.REPLACE_NOT_SUPPORTED in kinds(blockers))
                }
                // The other modes never give it.
                for (mode in listOf(RestoreMode.NEW_DATABASE, RestoreMode.EMPTY_DATABASE)) {
                    assertFalse(BlockerKind.REPLACE_NOT_SUPPORTED in kinds(MysqlRestore.precheck(c, mode, inventory, newName())))
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a read-only connection is a blocker`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        server(image).use { c ->
            c.isReadOnly = true
            val blockers = MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, newName())
            assertKinds(blockers, BlockerKind.TARGET_READ_ONLY)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an invalid new name and an existing database are blockers`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        server(image).use { c ->
            for (bad in listOf("", "a/b", "a.b", "a ", "a".repeat(65))) {
                assertKinds(MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, bad), BlockerKind.INVALID_DATABASE_NAME)
            }
            withDatabase(image) { existing ->
                val blockers = MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, existing)
                assertKinds(blockers, BlockerKind.DATABASE_EXISTS)
                assertEquals(listOf(existing), named(blockers, BlockerKind.DATABASE_EXISTS))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a collation the server lacks is a blocker, utf8mb4_0900_ai_ci is missing on 5_7`(image: String) {
        val wanted = MysqlDumpFixtures.table(
            "customers",
            listOf(MysqlDumpFixtures.column("id", autoIncrement = true), MysqlDumpFixtures.column("name", "varchar(50)")),
            collation = "utf8mb4_0900_ai_ci",
        )
        val inventory = inventory(dir, DumpContent.STRUCTURE, listOf(Data(wanted, emptyList())))
        assertTrue("utf8mb4_0900_ai_ci" in inventory.collations, inventory.collations.toString())
        server(image).use { c ->
            val blockers = MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, newName())
            if (isMysql57(image)) {
                assertKinds(blockers, BlockerKind.COLLATION_UNAVAILABLE)
                assertEquals(listOf("utf8mb4_0900_ai_ci"), named(blockers, BlockerKind.COLLATION_UNAVAILABLE))
            } else {
                assertEquals(emptyList<Any>(), blockers)
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump written on the same image restores its collations`(image: String) {
        val own = if (isMysql57(image)) "latin1_swedish_ci" else "utf8mb4_0900_ai_ci"
        val charset = own.substringBefore('_')
        val scripts = listOf(
            "CREATE TABLE a1 (id INT NOT NULL PRIMARY KEY, v VARCHAR(10))",
            "CREATE TABLE a2 (id INT NOT NULL PRIMARY KEY, v VARCHAR(10)) DEFAULT CHARSET=$charset COLLATE=$own",
            "INSERT INTO a1 VALUES (1, 'a')",
        )
        withDatabase(image, scripts) { source ->
            val file = dir.resolve("same-${UUID.randomUUID()}.sql.gz")
            MysqlDumpSupport.dump(image, source, MysqlDumpSupport.ALL, file)
            val inventory = MysqlDumpReader.inventory(file)
            assertTrue(own in inventory.collations, inventory.collations.toString())
            assertTrue("utf8mb4_unicode_ci" in inventory.collations, inventory.collations.toString())
            server(image).use { c ->
                assertEquals(emptyList<Any>(), MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, newName()))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump naming utf8_general_ci has no COLLATION_UNAVAILABLE, the server may list only utf8mb3_general_ci`(image: String) {
        val old = MysqlDumpFixtures.table(
            "customers",
            listOf(MysqlDumpFixtures.column("id", autoIncrement = true), MysqlDumpFixtures.column("name", "varchar(50)")),
            charset = "utf8",
            collation = "utf8_general_ci",
        )
        val inventory = inventory(dir, DumpContent.STRUCTURE, listOf(Data(old, emptyList())))
        assertTrue("utf8_general_ci" in inventory.collations, inventory.collations.toString())
        server(image).use { c ->
            assertEquals(emptyList<Any>(), MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, newName()))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a data-only dump is CONTENT_NOT_RESTORABLE_IN_MODE in the new and empty modes, named DATA, and not in replace mode`(image: String) {
        val inventory = inventory(dir, DumpContent.DATA, whole())
        server(image).use { c ->
            val newDb = MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, newName())
            assertKinds(newDb, BlockerKind.CONTENT_NOT_RESTORABLE_IN_MODE)
            assertEquals(listOf("DATA"), named(newDb, BlockerKind.CONTENT_NOT_RESTORABLE_IN_MODE))
            withDatabase(image) { empty ->
                val emptyDb = MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, empty)
                assertKinds(emptyDb, BlockerKind.CONTENT_NOT_RESTORABLE_IN_MODE)
            }
            withDatabase(image, tablesOnly + "CREATE TABLE `order` (id INT NOT NULL PRIMARY KEY, customer_id INT, title VARCHAR(80), note TEXT)") { target ->
                assertFalse(BlockerKind.CONTENT_NOT_RESTORABLE_IN_MODE in kinds(MysqlRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory, target)))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a target database that does not exist is DATABASE_MISSING in the empty mode, and the load does not create anything`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        val missing = newName()
        server(image).use { c ->
            val blockers = MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, missing)
            assertKinds(blockers, BlockerKind.DATABASE_MISSING)
            assertEquals(listOf(missing), named(blockers, BlockerKind.DATABASE_MISSING))
            // The new mode creates the database: it is no blocker there.
            assertFalse(BlockerKind.DATABASE_MISSING in kinds(MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, missing)))
            val before = MysqlRestoreChecks.schemaNames(c)
            val failure = assertThrows(RestoreBlockedException::class.java) {
                MysqlRestore.intoEmptyDatabase(
                    c, missing, dir.resolve("unused.sql.gz"), inventory, Recorder(), Flag(), NEVER_ASKED, Clock.systemUTC(),
                )
            }
            assertEquals(listOf(BlockerKind.DATABASE_MISSING), kinds(failure.blockers))
            assertEquals(before, MysqlRestoreChecks.schemaNames(c))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a statement larger than the packet minus one KiB is a blocker with the table, the size and the limit`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        server(image).use { c ->
            val limit = MysqlDumpSupport.scalar(c, "SELECT @@max_allowed_packet")!!.toLong()
            val fits = inventory.copy(largestStatement = MysqlLargestStatement(limit - 1024, TableRef(null, "order")))
            assertEquals(emptyList<Any>(), MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, fits, newName()))
            val tooLarge = inventory.copy(largestStatement = MysqlLargestStatement(limit - 1023, TableRef(null, "order")))
            val blockers = MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, tooLarge, newName())
            assertKinds(blockers, BlockerKind.STATEMENT_TOO_LARGE)
            assertEquals(listOf("order", (limit - 1023).toString(), limit.toString()), named(blockers, BlockerKind.STATEMENT_TOO_LARGE))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a foreign key towards a table the dump does not create is a blocker in the new and empty modes`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(ORDERS, ORDER_ROWS, 4)))
        assertTrue(inventory.foreignKeys.single().outside)
        server(image).use { c ->
            val expected = listOf("order.fk_order_customer -> customers")
            val newDb = MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, newName())
            assertKinds(newDb, BlockerKind.OUTSIDE_FOREIGN_KEY)
            assertEquals(expected, named(newDb, BlockerKind.OUTSIDE_FOREIGN_KEY))
            withDatabase(image) { empty ->
                val emptyDb = MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, empty)
                assertKinds(emptyDb, BlockerKind.OUTSIDE_FOREIGN_KEY)
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an empty target with a table or a view is OBJECTS_PRESENT`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        val scripts = tablesOnly + "CREATE VIEW v_c AS SELECT id FROM customers"
        withDatabase(image, scripts) { target ->
            server(image).use { c ->
                val blockers = MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, target)
                assertKinds(blockers, BlockerKind.OBJECTS_PRESENT)
                assertEquals(listOf("customers", "v_c"), named(blockers, BlockerKind.OBJECTS_PRESENT))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an empty target with a routine or an event is ROUTINE_OR_EVENT_PRESENT`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        val scripts = listOf(
            "CREATE PROCEDURE p1() BEGIN SELECT 1; END",
            "CREATE FUNCTION f1() RETURNS INT DETERMINISTIC RETURN 1",
            "CREATE EVENT e1 ON SCHEDULE EVERY 1 DAY DO SELECT 1",
        )
        withDatabase(image, scripts) { target ->
            server(image).use { c ->
                val blockers = MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, target)
                assertKinds(blockers, BlockerKind.ROUTINE_OR_EVENT_PRESENT)
                assertEquals(
                    listOf("function f1", "procedure p1", "event e1"),
                    named(blockers, BlockerKind.ROUTINE_OR_EVENT_PRESENT),
                )
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an account with table privileges only cannot stage`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        withDatabase(image) { target ->
            val grants = { user: String -> listOf("GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER ON `$target`.* TO '$user'@'%'") }
            withAccount(image, grants) { c ->
                for (mode in listOf(RestoreMode.EMPTY_DATABASE, RestoreMode.REPLACE_TABLES)) {
                    val blockers = MysqlRestore.precheck(c, mode, inventory, target)
                    assertTrue(BlockerKind.STAGING_NOT_POSSIBLE in kinds(blockers), "$mode $blockers")
                }
                val empty = MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, target)
                assertKinds(empty, BlockerKind.STAGING_NOT_POSSIBLE)
                val names = named(empty, BlockerKind.STAGING_NOT_POSSIBLE)
                assertEquals(1, names.size)
                assertTrue(names.single().startsWith("rowcrane_stage_"))
                // New-database mode does not stage.
                assertFalse(BlockerKind.STAGING_NOT_POSSIBLE in kinds(MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, newName())))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an account with create and drop on the scratch names or globally can stage`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        withDatabase(image) { target ->
            val scoped = { user: String -> listOf("GRANT CREATE, DROP ON `rowcrane\\_%`.* TO '$user'@'%'") }
            withAccount(image, scoped) { c ->
                assertFalse(BlockerKind.STAGING_NOT_POSSIBLE in kinds(MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, target)))
            }
            val onlyCreate = { user: String -> listOf("GRANT CREATE ON `rowcrane\\_%`.* TO '$user'@'%'") }
            withAccount(image, onlyCreate) { c ->
                assertTrue(BlockerKind.STAGING_NOT_POSSIBLE in kinds(MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, target)))
            }
            val global = { user: String -> listOf("GRANT CREATE, DROP ON *.* TO '$user'@'%'") }
            withAccount(image, global) { c ->
                assertFalse(BlockerKind.STAGING_NOT_POSSIBLE in kinds(MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, target)))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a scratch name that exists is STAGING_NOT_POSSIBLE with that name`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        val scratch = MysqlRestoreChecks.scratchNames()
        withDatabase(image) { target ->
            server(image).use { c ->
                execute(c, "CREATE DATABASE `${scratch.stage}`")
                try {
                    val blockers = MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, inventory, target, scratch)
                    assertKinds(blockers, BlockerKind.STAGING_NOT_POSSIBLE)
                    assertEquals(listOf(scratch.stage), named(blockers, BlockerKind.STAGING_NOT_POSSIBLE))
                } finally {
                    execute(c, "DROP DATABASE `${scratch.stage}`")
                }
                execute(c, "CREATE DATABASE `${scratch.old}`")
                try {
                    // Replace mode needs both names; on 5.7 it also gives the version blocker.
                    val blockers = MysqlRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory, target, scratch)
                    assertEquals(listOf(scratch.old), named(blockers, BlockerKind.STAGING_NOT_POSSIBLE))
                    assertEquals(
                        if (isMysql57(image)) 2 else 1,
                        blockers.size,
                        blockers.toString(),
                    )
                } finally {
                    execute(c, "DROP DATABASE `${scratch.old}`")
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a connection with auto-commit off is refused`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, whole())
        server(image).use { c ->
            c.autoCommit = false
            assertThrows(IllegalArgumentException::class.java) { MysqlRestore.precheck(c, RestoreMode.NEW_DATABASE, inventory, newName()) }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `all the checks run and all the blockers come back together`(image: String) {
        val inventory = inventory(dir, DumpContent.STRUCTURE_AND_DATA, listOf(Data(ORDERS, ORDER_ROWS, 4)))
        val tooLarge = inventory.copy(largestStatement = MysqlLargestStatement(Long.MAX_VALUE / 2, TableRef(null, "order")))
        withDatabase(image, tablesOnly + listOf("CREATE PROCEDURE p1() BEGIN SELECT 1; END")) { target ->
            server(image).use { c ->
                c.isReadOnly = true
                val blockers = MysqlRestore.precheck(c, RestoreMode.EMPTY_DATABASE, tooLarge, target)
                assertKinds(
                    blockers,
                    BlockerKind.TARGET_READ_ONLY,
                    BlockerKind.STATEMENT_TOO_LARGE,
                    BlockerKind.OUTSIDE_FOREIGN_KEY,
                    BlockerKind.OBJECTS_PRESENT,
                    BlockerKind.ROUTINE_OR_EVENT_PRESENT,
                )
            }
        }
    }
}
