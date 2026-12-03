package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.FileStamp
import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreFormatException
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.CUSTOMERS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.CUSTOMER_ROWS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.Data
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.END_LINES
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.ORDERS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.ORDER_ROWS
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.VIEW
import dev.rowcrane.engine.mysql.dump.MysqlDumpFixtures.whole
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.Random
import java.util.stream.Stream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** The MySQL dump reader on generated gzip files (no server). */
class MysqlDumpReaderTest {

    @TempDir
    lateinit var dir: Path

    private var counter = 0

    private fun file(text: String): Path = MysqlDumpFixtures.write(dir, "d${counter++}.sql.gz", text)

    private fun readAll(path: Path, inventory: MysqlDumpInventory = MysqlDumpReader.inventory(path)): List<MysqlStatement> {
        val out = ArrayList<MysqlStatement>()
        MysqlDumpReader.read(path, inventory, CancelToken.never) { out.add(it) }
        return out
    }

    private fun lineOf(text: String, marker: String): Long = 1L + text.substring(0, text.indexOf(marker)).count { it == '\n' }

    private fun refused(text: String, reason: FormatReason): RestoreFormatException {
        val e = assertThrows(RestoreFormatException::class.java) { MysqlDumpReader.inventory(file(text)) }
        assertEquals(reason, e.reason, e.message)
        return e
    }

    /** A dump of one table with the closing lines; [body] goes in just before them. */
    private fun withBody(body: String, content: DumpContent = DumpContent.STRUCTURE_AND_DATA): String {
        val base = MysqlDumpFixtures.text(content, listOf(Data(CUSTOMERS, CUSTOMER_ROWS.take(1), 4)))
        return base.replace("\n${END_LINES[0]}", "\n$body\n${END_LINES[0]}")
    }

    private fun customers(vararg more: Data) = listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4)) + more

    // ---- what the writer writes ----

    @Test
    fun `a whole dump reads with the statements, the inventory and the rows the writer wrote`() {
        val text = MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(VIEW))
        val path = file(text)
        val inventory = MysqlDumpReader.inventory(path)
        val statements = readAll(path, inventory)

        val kinds = statements.map { it.kind }
        assertEquals(
            List(5) { MysqlStatementKind.SET } + List(2) { MysqlStatementKind.CREATE_TABLE } + List(4) { MysqlStatementKind.INSERT } +
                List(3) { MysqlStatementKind.ADD_INDEXES } + MysqlStatementKind.ADD_FOREIGN_KEY + MysqlStatementKind.CREATE_VIEW +
                List(2) { MysqlStatementKind.SET },
            kinds,
        )
        assertEquals(statements.size, inventory.statements)
        assertEquals(DumpContent.STRUCTURE_AND_DATA, inventory.header.content)
        assertEquals(FileStamp.of(path), inventory.stamp)
        assertEquals(listOf(TableRef(null, "customers"), TableRef(null, "order")), inventory.tables)
        assertEquals(listOf(TableRef(null, "v_orders")), inventory.views)
        assertEquals(
            listOf(
                MysqlForeignKeyInfo(
                    "fk_order_customer", TableRef(null, "order"), listOf("customer_id"), TableRef(null, "customers"), listOf("id"), false,
                ),
            ),
            inventory.foreignKeys,
        )
        assertEquals(setOf("utf8mb4_unicode_ci"), inventory.collations)
        assertEquals(mapOf(TableRef(null, "customers") to 3L, TableRef(null, "order") to 3L), inventory.rowsPerTable)

        val inserts = statements.filter { it.kind == MysqlStatementKind.INSERT }
        assertEquals(listOf("customers", "customers", "order", "order"), inserts.map { it.table })
        assertEquals(listOf(0L, 2L, 0L, 2L), inserts.map { it.firstRow })
        assertEquals(listOf(2, 1, 2, 1), inserts.map { it.rows })
        assertEquals(listOf("id", "name", "email"), inserts[0].columns)
        assertNull(statements[0].table)
        assertNull(statements[0].rows)
        assertEquals("SET NAMES utf8mb4", statements[0].text)
        assertEquals(listOf("customers", "order", "order"), statements.filter { it.kind == MysqlStatementKind.ADD_INDEXES }.map { it.table })
        assertEquals("order", statements.single { it.kind == MysqlStatementKind.ADD_FOREIGN_KEY }.table)
        assertEquals("v_orders", statements.single { it.kind == MysqlStatementKind.CREATE_VIEW }.table)

        val largest = statements.maxByOrNull { it.text.toByteArray(Charsets.UTF_8).size }!!
        assertEquals(largest.text.toByteArray(Charsets.UTF_8).size.toLong(), inventory.largestStatement.bytes)
        assertEquals(largest.table?.let { TableRef(null, it) }, inventory.largestStatement.table)
        // Statement lines are the lines of the file.
        for (s in statements) assertTrue(text.lines()[(s.line - 1).toInt()].startsWith(s.text.lines().first()), "line ${s.line}")
    }

    @Test
    fun `a dump of selected tables keeps a foreign key towards a table it does not create and records it as outside`() {
        val text = MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, listOf(Data(ORDERS, ORDER_ROWS, 4)))
        val inventory = MysqlDumpReader.inventory(file(text))
        assertEquals(listOf(TableRef(null, "order")), inventory.tables)
        assertTrue(inventory.views.isEmpty())
        assertEquals(1, inventory.foreignKeys.size)
        val key = inventory.foreignKeys.single()
        assertEquals(TableRef(null, "customers"), key.referenced)
        assertTrue(key.outside)
    }

    @Test
    fun `a structure dump has no insert and no row counts`() {
        val text = MysqlDumpFixtures.text(DumpContent.STRUCTURE, whole(), listOf(VIEW))
        val path = file(text)
        val inventory = MysqlDumpReader.inventory(path)
        val kinds = readAll(path, inventory).map { it.kind }.toSet()
        assertFalse(MysqlStatementKind.INSERT in kinds)
        assertFalse(MysqlStatementKind.AUTO_INCREMENT in kinds)
        assertTrue(inventory.rowsPerTable.isEmpty())
        assertEquals(2, inventory.tables.size)
        assertEquals(1, inventory.views.size)
    }

    @Test
    fun `a data only dump has inserts and counters and creates nothing`() {
        val text = MysqlDumpFixtures.text(DumpContent.DATA, whole())
        val path = file(text)
        val inventory = MysqlDumpReader.inventory(path)
        val statements = readAll(path, inventory)
        assertEquals(
            List(5) { MysqlStatementKind.SET } + List(4) { MysqlStatementKind.INSERT } + List(2) { MysqlStatementKind.AUTO_INCREMENT } +
                List(2) { MysqlStatementKind.SET },
            statements.map { it.kind },
        )
        assertEquals(listOf("customers", "order"), statements.filter { it.kind == MysqlStatementKind.AUTO_INCREMENT }.map { it.table })
        assertTrue(inventory.tables.isEmpty())
        assertEquals(3L, inventory.rowsPerTable[TableRef(null, "customers")])
    }

    @Test
    fun `a name with a dot or a backtick inside is one name`() {
        val odd = MysqlDumpFixtures.table("we`ird.name", listOf(MysqlDumpFixtures.column("id")))
        val path = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, listOf(Data(odd, listOf(listOf("1")), null))))
        val inventory = MysqlDumpReader.inventory(path)
        assertEquals(listOf(TableRef(null, "we`ird.name")), inventory.tables)
        assertEquals("we`ird.name", readAll(path, inventory).first { it.kind == MysqlStatementKind.INSERT }.table)
    }

    @Test
    fun `the value that closes a string in gbk, and a value with a semicolon and comment marks, are read as one statement`() {
        val path = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(VIEW), rowsPerStatement = 1))
        val inventory = MysqlDumpReader.inventory(path)
        val inserts = readAll(path, inventory).filter { it.kind == MysqlStatementKind.INSERT && it.table == "order" }
        assertEquals(listOf(1, 1, 1), inserts.map { it.rows })
        assertTrue(inserts[0].text.contains("'中\\' 中\\\\! touch /tmp/rowcrane-pwned #'"), inserts[0].text)
        assertTrue(inserts[1].text.contains("'a; b */ -- c # d /*! e */ \\\\ f'"), inserts[1].text)
        assertEquals(mapOf(TableRef(null, "customers") to 3L, TableRef(null, "order") to 3L), inventory.rowsPerTable)
    }

    @Test
    fun `collations of tables and columns are collected, and a character set without one stands for its default`() {
        val mixed = MysqlDumpFixtures.table(
            "mixed",
            listOf(
                MysqlDumpFixtures.column("id"),
                MysqlDumpFixtures.column("a", "varchar(5)", charset = "latin1", collation = "latin1_german1_ci"),
                MysqlDumpFixtures.column("b", "varchar(5)", charset = "utf8mb3", collation = null),
            ),
            charset = "latin1",
            collation = null,
        )
        val inventory = MysqlDumpReader.inventory(file(MysqlDumpFixtures.text(DumpContent.STRUCTURE, listOf(Data(mixed, emptyList(), null)))))
        assertEquals(setOf("latin1_german1_ci", "utf8mb3_general_ci", "latin1_swedish_ci"), inventory.collations)
    }

    @Test
    fun `a view whose text uses from inside functions and joins reads fine`() {
        val view = MysqlDumpCatalog.createView(
            "v_stats", "UNDEFINED", "DEFINER", null,
            "select extract(year from `c`.`id`) AS `y`,trim(both 'x' from `c`.`name`) AS `n`,`c`.`id` AS `id` " +
                "from (`customers` `c` join `order` on((`c`.`id` = `order`.`customer_id`))) group by `c`.`id`,`order`.`id`",
        )
        val path = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(view)))
        assertEquals(listOf(TableRef(null, "v_stats")), MysqlDumpReader.inventory(path).views)

        val hinted = MysqlDumpCatalog.createView(
            "v_hint", "UNDEFINED", "DEFINER", null,
            "select straight_join `c`.`id` AS `id`,`c`.`name` AS `n` from `customers` `c`",
        )
        val hintedPath = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(hinted)))
        assertEquals(listOf(TableRef(null, "v_hint")), MysqlDumpReader.inventory(hintedPath).views)
    }

    @Test
    fun `braces inside a string or a backtick name are accepted, and the engines of the census in any case`() {
        val braces = MysqlDumpCatalog.createView(
            "v_braces", "UNDEFINED", "DEFINER", null,
            "select '{x}' AS `{b}`,`c`.`id` AS `id` from `customers` `c`",
        )
        val text = MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(braces))
        assertEquals(listOf(TableRef(null, "v_braces")), MysqlDumpReader.inventory(file(text)).views)
        for (engine in listOf("innodb", "MyISAM", "MEMORY")) {
            val changed = text.replace("ENGINE=InnoDB", "ENGINE=$engine")
            assertEquals(2, MysqlDumpReader.inventory(file(changed)).tables.size, engine)
        }
    }

    // ---- hostile files ----

    companion object {
        private fun view(body: String) = "CREATE ALGORITHM=UNDEFINED SQL SECURITY DEFINER VIEW `v` AS $body;"

        private const val INSERT_HEAD = "INSERT INTO `customers` (`id`, `name`, `email`) VALUES"

        @JvmStatic
        fun hostile(): Stream<Arguments> = Stream.of(
            Arguments.of("DROP DATABASE shop;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("GRANT ALL ON *.* TO 'x'@'%';", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE DATABASE other;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("LOAD DATA INFILE '/etc/passwd' INTO TABLE customers;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("SELECT 1 INTO OUTFILE '/tmp/rowcrane-pwned';", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("SET GLOBAL sql_mode='';", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("ALTER TABLE `customers` DROP COLUMN `name`;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("ALTER TABLE `customers` ADD COLUMN `x` int;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of(";", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE TABLE `x` (`id` int, `r` int REFERENCES `customers` (`id`));", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE TABLE `x` (`id` int) ENGINE=InnoDB DATA DIRECTORY='/tmp';", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE TABLE `x` (`id` int) ENGINE=InnoDB AS SELECT * FROM `customers`;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE TABLE `x` LIKE `customers`;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE VIEW `v` AS select 1;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE ALGORITHM=UNDEFINED DEFINER=`root`@`%` SQL SECURITY DEFINER VIEW `v` AS select 1;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("$INSERT_HEAD (1, LOAD_FILE('/etc/passwd'), 'x');", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("$INSERT_HEAD (1, 'x');", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("$INSERT_HEAD (1, 'x', 'y') ON DUPLICATE KEY UPDATE `id` = 2;", FormatReason.UNSUPPORTED_STATEMENT),
            // A second statement on the same line is read as a statement of its own.
            Arguments.of("$INSERT_HEAD (9, 'x', 'y'); DROP DATABASE shop;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("ALTER TABLE `customers` /* hidden */ AUTO_INCREMENT=5;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("ALTER TABLE `customers` -- hidden\n    AUTO_INCREMENT=5;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE TABLE other.`t` (`id` int);", FormatReason.QUALIFIED_NAME),
            Arguments.of("CREATE TABLE `other`.`t` (`id` int);", FormatReason.QUALIFIED_NAME),
            Arguments.of("INSERT INTO `other`.`customers` (`id`) VALUES (1);", FormatReason.QUALIFIED_NAME),
            Arguments.of(
                "ALTER TABLE `customers` ADD CONSTRAINT `f` FOREIGN KEY (`id`) REFERENCES `other`.`r` (`id`) ON UPDATE RESTRICT ON DELETE CASCADE;",
                FormatReason.QUALIFIED_NAME,
            ),
            Arguments.of("ALTER TABLE `other`.`customers` ADD KEY `k` (`id`);", FormatReason.QUALIFIED_NAME),
            Arguments.of(
                "CREATE ALGORITHM=UNDEFINED SQL SECURITY DEFINER VIEW `v` AS select `c`.`id` from `other`.`t` `c`;",
                FormatReason.QUALIFIED_NAME,
            ),
            Arguments.of(
                "CREATE ALGORITHM=UNDEFINED SQL SECURITY DEFINER VIEW `v` AS select `other`.`t`.`id` AS `id` from `t`;",
                FormatReason.QUALIFIED_NAME,
            ),
            Arguments.of("CREATE ALGORITHM=UNDEFINED SQL SECURITY DEFINER VIEW `other`.`v` AS select 1;", FormatReason.QUALIFIED_NAME),
            Arguments.of(view("select 1 from `customers` `c`, `other`.`t`"), FormatReason.QUALIFIED_NAME),
            Arguments.of(view("select 1 from (`other`.`t` join `customers`)"), FormatReason.QUALIFIED_NAME),
            Arguments.of(view("select 1 from `customers` straight_join `other`.`t`"), FormatReason.QUALIFIED_NAME),
            Arguments.of(
                view("select 1 from `customers` join `order` on((`customers`.`id` = `order`.`id`)), `other`.`t`"),
                FormatReason.QUALIFIED_NAME,
            ),
            Arguments.of(view("(table `other`.`t`)"), FormatReason.QUALIFIED_NAME),
            Arguments.of(view("select 1 from {oj `other`.`t` left join `customers` on(1)}"), FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of(view("select {fn concat('a','b')} AS `x`"), FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE TABLE `x` (`id` int) ENGINE=FEDERATED;", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE TABLE `x` (`id` int) ENGINE=InnoDB CONNECTION='mysql://u@h/db/t';", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of("CREATE TABLE `x` (`id` int) ENGINE=InnoDB INDEX DIRECTORY='/tmp';", FormatReason.UNSUPPORTED_STATEMENT),
            Arguments.of(view("select 1 from `customers` use index for order by (`k`), `other`.`t`"), FormatReason.QUALIFIED_NAME),
            Arguments.of(view("select 1 from `customers` force index for group by (`k`), `other`.`t`"), FormatReason.QUALIFIED_NAME),
            Arguments.of(view("select 1 from `customers` window, `other`.`t`"), FormatReason.QUALIFIED_NAME),
            Arguments.of(view("select straight_join 1 from `customers` straight_join `other`.`t`"), FormatReason.QUALIFIED_NAME),
            Arguments.of(view("select `other`.`f`(1) AS `x`"), FormatReason.QUALIFIED_NAME),
            Arguments.of(
                view("select 1 from `customers` where `customers`.`id` in (select 1 from `customers`, `other`.`t`)"),
                FormatReason.QUALIFIED_NAME,
            ),
            Arguments.of("/*!50001 DROP DATABASE shop */;", FormatReason.EXECUTABLE_COMMENT),
            Arguments.of("/*+ SET_VAR(sql_mode='') */ SELECT 1;", FormatReason.EXECUTABLE_COMMENT),
            Arguments.of("\\! touch /tmp/rowcrane-pwned", FormatReason.CLIENT_COMMAND),
            Arguments.of("\\. /tmp/other.sql", FormatReason.CLIENT_COMMAND),
            Arguments.of("source /tmp/other.sql;", FormatReason.CLIENT_COMMAND),
            Arguments.of("SOURCE /tmp/other.sql;", FormatReason.CLIENT_COMMAND),
            Arguments.of("system touch /tmp/rowcrane-pwned;", FormatReason.CLIENT_COMMAND),
            Arguments.of("use other;", FormatReason.CLIENT_COMMAND),
            Arguments.of("delimiter //", FormatReason.CLIENT_COMMAND),
            Arguments.of("INSERT INTO `ghost` (`id`) VALUES (1);", FormatReason.COPY_TARGET_NOT_IN_DUMP),
            Arguments.of("ALTER TABLE `ghost` ADD KEY `k` (`id`);", FormatReason.COPY_TARGET_NOT_IN_DUMP),
            Arguments.of(
                "ALTER TABLE `ghost` ADD CONSTRAINT `f` FOREIGN KEY (`id`) REFERENCES `customers` (`id`) ON UPDATE RESTRICT ON DELETE CASCADE;",
                FormatReason.COPY_TARGET_NOT_IN_DUMP,
            ),
            Arguments.of("ALTER TABLE `customers` AUTO_INCREMENT=5;", FormatReason.NOT_ALLOWED_FOR_CONTENT),
        )
    }

    @ParameterizedTest
    @MethodSource("hostile")
    fun `a statement the writer never writes is refused with its reason and line, by the inventory and again by the read`(
        body: String,
        reason: FormatReason,
    ) {
        val text = withBody(body)
        val e = refused(text, reason)
        // The body sits on its own lines, just before the closing lines.
        val bodyLine = 2L + text.substring(0, text.indexOf("\n$body\n${END_LINES[0]}")).count { it == '\n' }
        assertEquals(bodyLine, e.line, e.message)
        assertTrue((e.detail?.length ?: 0) <= RestoreFormatException.MAX_DETAIL)
        if (body.startsWith("INSERT") && !body.contains("DROP")) assertNull(e.detail, "an INSERT never puts its text in an error")

        // The read checks every statement again: an inventory forged for the hostile file does not let it through.
        val valid = MysqlDumpReader.inventory(file(withBody("")))
        val hostilePath = file(text)
        val forged = valid.copy(stamp = FileStamp.of(hostilePath))
        val again = assertThrows(RestoreFormatException::class.java) { MysqlDumpReader.read(hostilePath, forged, CancelToken.never) { } }
        assertEquals(reason, again.reason)
        assertEquals(e.line, again.line)
    }

    @Test
    fun `a content the header does not allow is refused`() {
        val structure = MysqlDumpFixtures.text(DumpContent.STRUCTURE, listOf(Data(CUSTOMERS, emptyList(), null)))
        val insert = "$INSERT_HEAD (1, 'a', 'b');"
        refused(structure.replace("\n${END_LINES[0]}", "\n$insert\n${END_LINES[0]}"), FormatReason.NOT_ALLOWED_FOR_CONTENT)

        val data = MysqlDumpFixtures.text(DumpContent.DATA, listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4)))
        for (body in listOf("CREATE TABLE `x` (`id` int);", "ALTER TABLE `customers` ADD KEY `k` (`id`);", VIEW.trim().removeSuffix(";") + ";")) {
            refused(data.replace("\n${END_LINES[0]}", "\n$body\n${END_LINES[0]}"), FormatReason.NOT_ALLOWED_FOR_CONTENT)
        }
    }

    @Test
    fun `an insert needs its table created earlier only in a dump with structure`() {
        val data = MysqlDumpFixtures.text(DumpContent.DATA, listOf(Data(CUSTOMERS, CUSTOMER_ROWS, null)))
        val inventory = MysqlDumpReader.inventory(file(data.replace("\n${END_LINES[0]}", "\nINSERT INTO `ghost` (`id`) VALUES (1);\n${END_LINES[0]}")))
        assertEquals(1L, inventory.rowsPerTable[TableRef(null, "ghost")])
    }

    @Test
    fun `the set lines open and close the file, byte for byte`() {
        val valid = MysqlDumpFixtures.text(DumpContent.STRUCTURE, listOf(Data(CUSTOMERS, emptyList(), null)))
        MysqlDumpReader.inventory(file(valid))
        for ((from, to) in listOf(
            "SET SQL_MODE='NO_AUTO_VALUE_ON_ZERO';" to "SET SQL_MODE='';",
            "SET NAMES utf8mb4;" to "SET  NAMES utf8mb4;",
            "SET UNIQUE_CHECKS=0;" to "SET UNIQUE_CHECKS=0;\nSET @x=1;",
            "SET FOREIGN_KEY_CHECKS=1;\nSET UNIQUE_CHECKS=1;" to "SET UNIQUE_CHECKS=1;\nSET FOREIGN_KEY_CHECKS=1;",
            "SET UNIQUE_CHECKS=1;" to "SET UNIQUE_CHECKS=1;\nSET UNIQUE_CHECKS=1;",
        )) {
            refused(valid.replace(from, to), FormatReason.UNSUPPORTED_STATEMENT)
        }
        val statementFirst = valid.replace("SET NAMES utf8mb4;\n", "")
        refused(statementFirst, FormatReason.UNSUPPORTED_STATEMENT)
    }

    @Test
    fun `a file without its closing lines, or with fewer tables than its header counts, is truncated`() {
        val e = refused(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(VIEW), withClosingLines = false), FormatReason.TRUNCATED)
        assertTrue(e.line > 0)
        val structure = MysqlDumpFixtures.text(DumpContent.STRUCTURE, whole(), listOf(VIEW))
        refused(structure.replace("-- objects.tables: 2", "-- objects.tables: 3"), FormatReason.TRUNCATED)
        refused(structure.replace("-- objects.views: 1", "-- objects.views: 2"), FormatReason.TRUNCATED)
    }

    @Test
    fun `a truncated gzip is truncated`() {
        val path = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(VIEW)))
        val bytes = Files.readAllBytes(path)
        for (cut in listOf(8, 20, bytes.size / 2)) {
            val cutPath = dir.resolve("cut$cut.sql.gz")
            Files.write(cutPath, bytes.copyOf(bytes.size - cut))
            val e = assertThrows(RestoreFormatException::class.java) { MysqlDumpReader.inventory(cutPath) }
            assertEquals(FormatReason.TRUNCATED, e.reason, "cut $cut")
        }
    }

    @Test
    fun `a file that is not gzip, not a dump or of another engine is refused`() {
        val plain = dir.resolve("plain.sql")
        Files.write(plain, "SELECT 1;\n".toByteArray())
        assertEquals(FormatReason.NOT_GZIP, assertThrows(RestoreFormatException::class.java) { MysqlDumpReader.inventory(plain) }.reason)
        assertEquals(FormatReason.NOT_A_ROWCRANE_DUMP, refused("SELECT 1;\n", FormatReason.NOT_A_ROWCRANE_DUMP).reason)
        val valid = MysqlDumpFixtures.text(DumpContent.STRUCTURE, listOf(Data(CUSTOMERS, emptyList(), null)))
        refused(valid.replace("-- engine: MYSQL", "-- engine: POSTGRESQL"), FormatReason.WRONG_ENGINE)
    }

    @Test
    fun `malformed utf8 is not a dump in the header and an unsupported statement after it`() {
        val valid = MysqlDumpFixtures.text(DumpContent.STRUCTURE, listOf(Data(CUSTOMERS, emptyList(), null)))
        fun withByteAfter(marker: String): ByteArray {
            val at = valid.indexOf(marker) + marker.length
            return valid.substring(0, at).toByteArray() + byteArrayOf(0xFF.toByte()) + valid.substring(at).toByteArray()
        }
        val header = withByteAfter("-- database: shop")
        val e1 = assertThrows(RestoreFormatException::class.java) { MysqlDumpReader.inventory(MysqlDumpFixtures.writeBytes(dir, "h.sql.gz", header)) }
        assertEquals(FormatReason.NOT_A_ROWCRANE_DUMP, e1.reason)
        assertEquals(lineOf(valid, "-- database: shop"), e1.line)

        val body = withByteAfter("CREATE TABLE customers (")
        val e2 = assertThrows(RestoreFormatException::class.java) { MysqlDumpReader.inventory(MysqlDumpFixtures.writeBytes(dir, "b.sql.gz", body)) }
        assertEquals(FormatReason.UNSUPPORTED_STATEMENT, e2.reason)
        assertEquals(lineOf(valid, "CREATE TABLE customers ("), e2.line)
    }

    @Test
    fun `a file that changed between the inventory and the read is refused`() {
        val path = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE, listOf(Data(CUSTOMERS, emptyList(), null))))
        val inventory = MysqlDumpReader.inventory(path)
        Files.setLastModifiedTime(path, FileTime.fromMillis(Files.getLastModifiedTime(path).toMillis() + 5_000))
        assertEquals(FormatReason.FILE_CHANGED, assertThrows(RestoreFormatException::class.java) { readAll(path, inventory) }.reason)

        val other = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(VIEW)))
        assertEquals(FormatReason.FILE_CHANGED, assertThrows(RestoreFormatException::class.java) { readAll(other, inventory) }.reason)
    }

    @Test
    fun `a statement larger than the limit is refused at its line, and the largest statement is measured`() {
        val big = "x".repeat(5_000)
        val text = MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, listOf(Data(CUSTOMERS, listOf(listOf("1", big, "e")), 2)))
        val path = file(text)
        val e = assertThrows(RestoreFormatException::class.java) { MysqlDumpReader.inventoryLimited(path, CancelToken.never, 4_000) }
        assertEquals(FormatReason.STATEMENT_TOO_LARGE, e.reason)
        assertEquals(lineOf(text, "INSERT INTO"), e.line)
        val inventory = MysqlDumpReader.inventory(path)
        assertTrue(inventory.largestStatement.bytes > 5_000)
        assertEquals(TableRef(null, "customers"), inventory.largestStatement.table)
    }

    @Test
    fun `a cancelled token stops the read of a large file`() {
        val random = Random(7)
        val rows = List(60_000) { listOf("$it", "n" + random.nextLong().toString(36) + random.nextLong().toString(36), "e" + random.nextLong().toString(36)) }
        val path = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, listOf(Data(CUSTOMERS, rows, null)), rowsPerStatement = 1_000))
        assertTrue(Files.size(path) > 1024 * 1024, "the file must be larger than the 1 MiB between two checks")
        val cancelled = object : CancelToken {
            override val cancelled: Boolean = true
        }
        assertThrows(RestoreCancelledException::class.java) { MysqlDumpReader.inventory(path, cancelled) }
        assertEquals(60_000L, MysqlDumpReader.inventory(path).rowsPerTable[TableRef(null, "customers")])
    }

    // ---- the inventory, the keys of the statements, the view limits, the header and the progress ----

    @Test
    fun `a table of a data only dump that has only a counter is in the inventory with no rows`() {
        val text = MysqlDumpFixtures.text(DumpContent.DATA, listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4), Data(ORDERS, emptyList(), 9)))
        val path = file(text)
        val inventory = MysqlDumpReader.inventory(path)
        assertEquals(mapOf(TableRef(null, "customers") to 3L, TableRef(null, "order") to 0L), inventory.rowsPerTable)
        assertEquals(listOf("customers", "order"), readAll(path, inventory).filter { it.kind == MysqlStatementKind.AUTO_INCREMENT }.map { it.table })
    }

    @Test
    fun `a foreign key statement carries its key and no other statement does`() {
        val path = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(VIEW)))
        val inventory = MysqlDumpReader.inventory(path)
        val statements = readAll(path, inventory)
        assertEquals(inventory.foreignKeys, statements.mapNotNull { it.foreignKey })
        assertEquals(MysqlStatementKind.ADD_FOREIGN_KEY, statements.single { it.foreignKey != null }.kind)

        val outside = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, listOf(Data(ORDERS, ORDER_ROWS, 4))))
        val key = readAll(outside).single { it.kind == MysqlStatementKind.ADD_FOREIGN_KEY }.foreignKey!!
        assertTrue(key.outside)
        assertEquals(TableRef(null, "customers"), key.referenced)
    }

    private fun viewDump(body: String): String =
        MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, whole(), listOf(MysqlDumpCatalog.createView("v_big", "UNDEFINED", "DEFINER", null, body)))

    /** A select list of [tokens] tokens: `select 1,1,1...`. */
    private fun listOfTokens(tokens: Int): String = "select 1" + ",1".repeat((tokens - 2) / 2)

    @Test
    fun `a view body over the token limit or nested deeper than the limit is too large, at the limit it is read`() {
        assertEquals(1, MysqlDumpReader.inventory(file(viewDump(listOfTokens(100_000)))).views.size)
        for (body in listOf(listOfTokens(100_002), listOfTokens(150_000))) {
            assertTimeout(Duration.ofSeconds(2)) { refused(viewDump(body), FormatReason.STATEMENT_TOO_LARGE) }
        }

        fun nested(depth: Int) = "select " + "(".repeat(depth) + "1" + ")".repeat(depth)
        assertEquals(1, MysqlDumpReader.inventory(file(viewDump(nested(256)))).views.size)
        assertTimeout(Duration.ofSeconds(2)) { refused(viewDump(nested(257)), FormatReason.STATEMENT_TOO_LARGE) }
        assertTimeout(Duration.ofSeconds(2)) { refused(viewDump(nested(300)), FormatReason.STATEMENT_TOO_LARGE) }
        assertTimeout(Duration.ofSeconds(2)) { refused(viewDump("(".repeat(300) + "select 1" + ")".repeat(300)), FormatReason.STATEMENT_TOO_LARGE) }
    }

    @Test
    fun `a long list of tables with a qualified name at its end is refused fast`() {
        val tables = (1..20_000).joinToString(",") { "`customers` `c$it`" }
        assertTimeout(Duration.ofSeconds(2)) { refused(viewDump("select 1 from $tables,`other`.`t`"), FormatReason.QUALIFIED_NAME) }
    }

    @Test
    fun `the view body check looks at the cancel token every ten thousand tokens`() {
        var calls = 0
        val counting = object : CancelToken {
            override val cancelled: Boolean
                get() {
                    calls++
                    return false
                }
        }
        MysqlDumpReader.inventory(file(viewDump(listOfTokens(25_000))), counting)
        assertEquals(3, calls)

        val cancelled = object : CancelToken {
            override val cancelled: Boolean = true
        }
        assertThrows(RestoreCancelledException::class.java) { MysqlDumpReader.inventory(file(viewDump(listOfTokens(25_000))), cancelled) }
    }

    @Test
    fun `a dump of another engine is refused at its engine line, however many header lines follow`() {
        val valid = MysqlDumpFixtures.text(DumpContent.STRUCTURE, listOf(Data(CUSTOMERS, emptyList(), null)))
        // The lines of a PostgreSQL header: the header, then one `dropped-foreign-key` line per dropped key.
        val dropped = (1..2_000).joinToString("") { "-- dropped-foreign-key: fk_$it\n" }
        val postgres = valid.replace("-- engine: MYSQL\n", "-- engine: POSTGRESQL\n").replace("-- snapshot-excluded: 0\n", dropped)
        assertTrue(postgres.lines().count { it.startsWith("-- dropped-foreign-key") } == 2_000)
        val e = refused(postgres, FormatReason.WRONG_ENGINE)
        assertEquals(1, e.line)
        // The same many lines in a MySQL header are over the line cap.
        refused(valid.replace("-- snapshot-excluded: 0\n", dropped), FormatReason.NOT_A_ROWCRANE_DUMP)
    }

    @Test
    fun `the progress callback is called at most once per MiB of compressed input, and at the end`() {
        val random = Random(11)
        val rows = List(200_000) { listOf("$it", "n" + random.nextLong().toString(36) + random.nextLong().toString(36) + random.nextLong().toString(36), "e" + random.nextLong().toString(36)) }
        val path = file(MysqlDumpFixtures.text(DumpContent.STRUCTURE_AND_DATA, listOf(Data(CUSTOMERS, rows, null)), rowsPerStatement = 1_000))
        val size = Files.size(path)
        assertTrue(size > 5L * 1024 * 1024, "the file must be larger than 5 MiB: $size")
        val inventory = MysqlDumpReader.inventory(path)
        val calls = ArrayList<Pair<Long, Long>>()
        MysqlDumpReader.read(path, inventory, CancelToken.never, { read, total -> calls.add(read to total) }) { }
        assertTrue(calls.size >= 5, "calls: ${calls.size}")
        assertTrue(calls.size <= size / (1024 * 1024) + 1, "calls: ${calls.size} for $size bytes")
        assertEquals(size, calls.last().second)
        assertEquals(size, calls.last().first)
        assertTrue(calls.zipWithNext().all { (a, b) -> a.first <= b.first })
    }

    // ---- the writer and the reader agree ----

    @Test
    fun `the fixed lines of the fixtures and of the reader are the writer's`() {
        fun writer(name: String): Any? = MysqlDump::class.java.getDeclaredField(name).apply { isAccessible = true }.get(null)
        assertEquals(writer("SET_LINES"), MysqlDumpFixtures.SET_LINES)
        assertEquals(writer("END_LINES"), MysqlDumpFixtures.END_LINES)
        assertEquals(writer("RESTORE_LINE"), MysqlDumpFixtures.RESTORE_LINE)
        assertEquals(MysqlDumpFixtures.SET_LINES.map { it.removeSuffix(";") }, MysqlStatementClassifier.OPENING_SETS)
        assertEquals(MysqlDumpFixtures.END_LINES.map { it.removeSuffix(";") }, MysqlStatementClassifier.CLOSING_SETS)
    }
}
