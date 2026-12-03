package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.ALL
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.atLeast
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.checksums
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.clientAccount
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.connect
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.counters
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.database
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.drop
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.dump
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.gunzip
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.model
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.restore
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.scalar
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** A dump of a database with every value kind and object kind restores into another database with equal contents. */
class MysqlDumpFidelityTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        /** The fixture of the dump server tests: every column kind, every index kind, keys, views, engines, charsets. */
        fun fixture(image: String, db: String): List<String> {
            val invisible = if (atLeast(image, 8, 0, 23)) ", inv INT NULL INVISIBLE" else ""
            val descending = if (atLeast(image, 8, 0, 0)) ", KEY dsc (dec6 DESC, id)" else ""
            val extra = ArrayList<String>()
            // A string literal holding a quote and a backslash (the SQL text has two backslashes: one in the value).
            if (atLeast(image, 8, 0, 13)) {
                extra.add("CREATE TABLE expr (id INT NOT NULL PRIMARY KEY, v VARCHAR(50) NOT NULL DEFAULT ('it''s \\\\ ok'))")
                extra.add("INSERT INTO expr (id) VALUES (1)")
            }
            if (atLeast(image, 8, 0, 16)) {
                extra.add("CREATE TABLE chk (id INT NOT NULL PRIMARY KEY, v VARCHAR(50) NOT NULL, CONSTRAINT chk_v CHECK (v <> 'it''s \\\\ bad'))")
                extra.add("INSERT INTO chk VALUES (1, 'fine')")
            }
            return listOf(
                // TINYINT(1) is a number for the server and BIT for the driver; BIT(1) and BIT(5) are bytes.
                """
                CREATE TABLE flags (
                  id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  t1 TINYINT(1) NOT NULL,
                  tu TINYINT(1) UNSIGNED NOT NULL,
                  b1 BIT(1) NOT NULL,
                  b5 BIT(5) NULL
                ) ENGINE=InnoDB
                """,
                "INSERT INTO flags (t1, tu, b1, b5) VALUES (0, 0, b'0', b'10101'), (1, 1, b'1', b'00001'), (5, 5, b'1', NULL)",
                """
                CREATE TABLE kinds (
                  id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  d DATE NULL,
                  dt DATETIME(3) NULL,
                  ts TIMESTAMP NULL DEFAULT NULL,
                  tm TIME(2) NULL,
                  yr YEAR NULL,
                  bl BLOB NULL,
                  vb VARBINARY(64) NULL,
                  pt POINT NULL,
                  en ENUM('a', 'b c') NULL,
                  st SET('x', 'y', 'z') NULL,
                  dec6 DECIMAL(20, 6) NULL,
                  dbl DOUBLE NULL COMMENT 'a double with a comment',
                  fl FLOAT NULL,
                  txt TEXT NULL$invisible,
                  gs INT GENERATED ALWAYS AS (CHAR_LENGTH(txt) * 2) STORED,
                  gv INT GENERATED ALWAYS AS (IFNULL(dec6, 0) + 1) VIRTUAL,
                  FULLTEXT KEY ft (txt),
                  KEY pfx (txt(10)),
                  KEY pfxb (vb(8)),
                  UNIQUE KEY uq_dec (dec6)$descending
                ) ENGINE=InnoDB AUTO_INCREMENT=1000 COMMENT='every kind of value'
                """,
                """
                INSERT INTO kinds (id, d, dt, ts, tm, yr, bl, vb, pt, en, st, dec6, dbl, fl, txt) VALUES
                  (1, '0000-00-00', '0000-00-00 00:00:00.000', '0000-00-00 00:00:00', '-838:59:59.00', 2026,
                   X'00275C1A41', X'FF00FE', ST_GeomFromText('POINT(1 2)'), 'b c', 'x,z',
                   12345678901234.123456, 1e308, 1.5, 'plain text with ''quotes'' and \\ backslash'),
                  (2, '2026-11-11', '2026-11-11 10:11:12.345', '2026-11-11 10:11:12', '-12:34:56.78', 1901,
                   X'', X'', ST_GeomFromText('POINT(-3.5 4.25)'), 'a', '', -0.000001, -1e308, 12345.5, 'line' ),
                  (3, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)
                """,
                if (invisible.isNotEmpty()) "UPDATE kinds SET inv = id * 10" else "SELECT 1",
                // JSON lives in its own table: on mysql:5.7 CHECKSUM TABLE EXTENDED of a JSON column is not stable (see tables()).
                "CREATE TABLE jsons (id INT NOT NULL PRIMARY KEY, js JSON NULL)",
                "INSERT INTO jsons VALUES (1, '{\"k\": \"中é\", \"n\": [1, 2]}'), (2, '{}'), (3, NULL)",
                "CREATE TABLE p (a INT NOT NULL, b INT NOT NULL, label VARCHAR(10) NULL, PRIMARY KEY (a, b))",
                """
                CREATE TABLE ch (
                  id INT NOT NULL PRIMARY KEY, a INT NOT NULL, b INT NOT NULL,
                  CONSTRAINT fk_ch FOREIGN KEY (a, b) REFERENCES p (a, b) ON DELETE CASCADE
                )
                """,
                // An explicit ON UPDATE RESTRICT (8.x keeps it apart from NO ACTION; 5.7 reads it as NO ACTION after a restore).
                """
                CREATE TABLE rs (
                  id INT NOT NULL PRIMARY KEY, a INT NOT NULL, b INT NOT NULL,
                  CONSTRAINT fk_rs FOREIGN KEY (a, b) REFERENCES p (a, b) ON UPDATE RESTRICT
                )
                """,
                "CREATE TABLE tree (id INT NOT NULL PRIMARY KEY, parent_id INT NULL, CONSTRAINT fk_tree FOREIGN KEY (parent_id) REFERENCES tree (id))",
                "INSERT INTO p VALUES (1, 1, 'one'), (1, 2, 'two')",
                "INSERT INTO ch VALUES (10, 1, 1), (11, 1, 2)",
                "INSERT INTO rs VALUES (20, 1, 1)",
                "INSERT INTO tree VALUES (1, NULL), (2, 1), (3, 2)",
                "CREATE TABLE myi (id INT NOT NULL PRIMARY KEY, v VARCHAR(10) NULL) ENGINE=MyISAM",
                "INSERT INTO myi VALUES (1, 'my'), (2, 'isam')",
                "CREATE TABLE u3 (id INT NOT NULL PRIMARY KEY, v VARCHAR(50) NULL) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci",
                "INSERT INTO u3 VALUES (1, 'caffè'), (2, 'plain')",
                "CREATE TABLE l1 (id INT NOT NULL PRIMARY KEY, v VARCHAR(50) NULL) CHARACTER SET latin1 COLLATE latin1_swedish_ci",
                "INSERT INTO l1 VALUES (1, 'café'), (2, 'plain')",
                "CREATE VIEW v1 AS SELECT id, t1, b1 FROM `$db`.flags",
                "CREATE ALGORITHM=MERGE VIEW v2 AS SELECT id, t1 FROM v1 WHERE t1 >= 0 WITH CASCADED CHECK OPTION",
            ) + extra
        }

        /** The base tables that exist on every image; [tables] adds the ones that need a newer server. */
        private val COMMON_TABLES = listOf("ch", "flags", "jsons", "kinds", "l1", "myi", "p", "rs", "tree", "u3")

        /**
         * The tables whose checksum is compared. On mysql:5.7 the table with the JSON column is left out: probed there,
         * `CHECKSUM TABLE ... EXTENDED` of the same one-row JSON table read twice on two connections gives different values,
         * so it says nothing about the dump; the JSON values are compared as text instead.
         */
        fun tables(image: String): List<String> =
            (COMMON_TABLES.filter { it != "jsons" || MysqlDumpSupport.version(image)[0] >= 8 } + (if (atLeast(image, 8, 0, 13)) listOf("expr") else emptyList()) +
                (if (atLeast(image, 8, 0, 16)) listOf("chk") else emptyList())).sorted()

        private const val RESTRICT = "RESTRICT"
        private const val NO_ACTION = "NO ACTION"

        private fun rows(image: String, db: String, sql: String): List<String> =
            connect(image, db).use { c ->
                c.createStatement().use { st ->
                    st.executeQuery(sql).use { rs ->
                        val out = ArrayList<String>()
                        while (rs.next()) out.add((1..rs.metaData.columnCount).joinToString("|") { rs.getString(it) ?: "NULL" })
                        out
                    }
                }
            }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a database with every kind of value restores into another database with the same content`(image: String, @TempDir dir: Path) {
        val source = database(image) { fixture(image, it) }
        var target: String? = null
        try {
            val out = dir.resolve("d.sql.gz")
            val result = dump(image, source, ALL, out)
            val text = gunzip(out)
            assertEquals(listOf("myi"), result.warnings)
            // No statement names the source database; only its header line may.
            assertFalse(text.lines().filterNot { it.startsWith("-- ") }.any { source in it }, text)

            target = restore(image, out)

            val sourceModel = model(image, source).schemas.single()
            val targetModel = model(image, target).schemas.single()
            assertEquals(sourceModel.tables.map { it.name }, targetModel.tables.map { it.name })
            val comparable = if (MysqlDumpSupport.version(image)[0] == 5) {
                // mysql:5.7 only: a foreign key rule RESTRICT may read NO ACTION after the restore. The observed pairs
                // are asserted, then the source side of those pairs is compared as NO ACTION.
                val observed = LinkedHashSet<String>()
                sourceModel.tables.zip(targetModel.tables).forEach { (a, b) ->
                    a.foreignKeys.zip(b.foreignKeys).forEach { (fa, fb) ->
                        if (fa.onUpdate == RESTRICT) { assertEquals(NO_ACTION, fb.onUpdate, "${a.name}.${fa.name} onUpdate"); observed.add("${fa.name}.onUpdate") }
                        if (fa.onDelete == RESTRICT) { assertEquals(NO_ACTION, fb.onDelete, "${a.name}.${fa.name} onDelete"); observed.add("${fa.name}.onDelete") }
                    }
                }
                assertTrue(setOf("fk_rs.onUpdate", "fk_rs.onDelete", "fk_tree.onUpdate", "fk_ch.onUpdate").all { it in observed }, observed.toString())
                sourceModel.copy(
                    tables = sourceModel.tables.map { t ->
                        t.copy(
                            foreignKeys = t.foreignKeys.map {
                                it.copy(
                                    onUpdate = if (it.onUpdate == RESTRICT) NO_ACTION else it.onUpdate,
                                    onDelete = if (it.onDelete == RESTRICT) NO_ACTION else it.onDelete,
                                )
                            },
                        )
                    },
                )
            } else {
                sourceModel
            }
            comparable.tables.zip(targetModel.tables).forEach { (a, b) -> assertEquals(a, b, "table ${a.name}") }
            assertEquals(comparable, targetModel)
            // The assertions read the restored data: a TINYINT(1) written as hex of its text would read 48, 49 and 53.
            val flags = "SELECT CONCAT_WS(',', id, t1 + 0, tu + 0, b1 + 0, IFNULL(HEX(b5), 'null')) FROM flags ORDER BY id"
            val expectedFlags = listOf("1,0,0,0,15", "2,1,1,1,1", "3,5,5,1,null")
            assertEquals(expectedFlags, rows(image, source, flags))
            assertEquals(expectedFlags, rows(image, target, flags))
            assertEquals(checksums(image, source, tables(image)), checksums(image, target, tables(image)))
            val before = counters(image, source)
            assertEquals("1000", before["kinds"])
            assertEquals(before, counters(image, target))

            val kinds = "SELECT CONCAT_WS('|', id, IFNULL(d, 'n'), IFNULL(dt, 'n'), IFNULL(ts, 'n'), IFNULL(tm, 'n'), IFNULL(yr, 'n'), " +
                "IFNULL(HEX(bl), 'n'), IFNULL(HEX(vb), 'n'), IFNULL(ST_AsText(pt), 'n'), IFNULL(en, 'n'), " +
                "IFNULL(st, 'n'), IFNULL(dec6, 'n'), IFNULL(dbl, 'n'), IFNULL(fl, 'n'), IFNULL(txt, 'n'), gs, gv) FROM kinds ORDER BY id"
            val sourceKinds = rows(image, source, kinds)
            assertEquals(sourceKinds, rows(image, target, kinds))
            assertTrue("0000-00-00" in sourceKinds[0] && "-838:59:59.00" in sourceKinds[0] && "00275C1A41" in sourceKinds[0], sourceKinds[0])
            assertTrue("|1e308|" in sourceKinds[0] && "-12:34:56.78" in sourceKinds[1], sourceKinds.toString())
            val jsons = "SELECT CONCAT_WS('|', id, IFNULL(CAST(js AS CHAR), 'n')) FROM jsons ORDER BY id"
            assertEquals(3, rows(image, source, jsons).size)
            assertEquals(rows(image, source, jsons), rows(image, target, jsons))
            assertTrue(rows(image, target, jsons)[0].contains("中é"), rows(image, target, jsons).toString())
            if (atLeast(image, 8, 0, 13)) {
                // The default expression, with its quote and backslash, is the same at the restored table.
                assertEquals("it's \\ ok", rows(image, target, "SELECT v FROM expr").single())
            }
            if (atLeast(image, 8, 0, 16)) {
                val bad = connect(image, target).use { c ->
                    runCatching { c.createStatement().use { it.execute("INSERT INTO chk VALUES (2, 'it''s \\\\ bad')") } }.isFailure
                }
                assertTrue(bad, "the restored CHECK still refuses the value")
            }
            if (atLeast(image, 8, 0, 23)) {
                val invisible = "SELECT GROUP_CONCAT(inv ORDER BY id) FROM kinds"
                assertEquals("10,20,30", rows(image, target, invisible).single())
            }

            // Both views read what they read at the source.
            for (view in listOf("v1", "v2")) {
                assertEquals(rows(image, source, "SELECT * FROM $view ORDER BY id"), rows(image, target, "SELECT * FROM $view ORDER BY id"))
                assertEquals(3, rows(image, target, "SELECT * FROM $view").size)
                val create = rows(image, target, "SHOW CREATE VIEW $view").single()
                assertFalse(source in create, create)
                val (user, host) = clientAccount(image).let { it.substringBeforeLast('@') to it.substringAfterLast('@') }
                assertTrue("DEFINER=`$user`@`$host`" in create, create)
            }
            val v2 = rows(image, target, "SHOW CREATE VIEW v2").single()
            assertTrue("ALGORITHM=MERGE" in v2 && "WITH CASCADED CHECK OPTION" in v2, v2)
            // The foreign keys cascade after the restore as they did at the source.
            // (rs has a plain RESTRICT key on p(1, 1): it goes first.)
            connect(image, target).use { c -> c.createStatement().use { it.execute("DELETE FROM rs; DELETE FROM p WHERE b = 1") } }
            assertEquals("1", scalar(image, target, "SELECT COUNT(*) FROM ch"))
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a generated column whose expression holds a string literal restores`(image: String, @TempDir dir: Path) {
        val source = database(image) {
            listOf(
                "CREATE TABLE g (id INT NOT NULL PRIMARY KEY, txt TEXT NULL, " +
                    "gs INT GENERATED ALWAYS AS (CHAR_LENGTH(IFNULL(txt, 'it''s'))) STORED)",
                "INSERT INTO g (id, txt) VALUES (1, 'abc'), (2, NULL)",
            )
        }
        var target: String? = null
        try {
            val out = dir.resolve("d.sql.gz")
            dump(image, source, ALL, out)
            target = restore(image, out)
            assertEquals(checksums(image, source, listOf("g")), checksums(image, target, listOf("g")))
            assertEquals("4", scalar(image, target, "SELECT gs FROM g WHERE id = 2"))
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table with several FULLTEXT indexes restores with every index`(image: String, @TempDir dir: Path) {
        val source = database(image) {
            listOf(
                "CREATE TABLE ft (id INT NOT NULL PRIMARY KEY, a VARCHAR(50) NOT NULL, b VARCHAR(50) NOT NULL, " +
                    "c VARCHAR(50) NOT NULL, KEY by_a (a), FULLTEXT KEY ft_a (a), FULLTEXT KEY ft_bc (b, c), " +
                    "UNIQUE KEY u_c (c), FULLTEXT KEY ft_c (c)) ENGINE=InnoDB",
                "INSERT INTO ft VALUES (1, 'red fox', 'quick brown', 'one'), (2, 'blue whale', 'slow grey', 'two')",
            )
        }
        var target: String? = null
        try {
            val out = dir.resolve("d.sql.gz")
            dump(image, source, ALL, out)
            target = restore(image, out)
            assertEquals(model(image, source).schemas.single().tables, model(image, target).schemas.single().tables)
            assertEquals(checksums(image, source, listOf("ft")), checksums(image, target, listOf("ft")))
            assertEquals("2", scalar(image, target, "SELECT id FROM ft WHERE MATCH (b, c) AGAINST ('grey')"))
        } finally {
            drop(image, source, target)
        }
    }
}
