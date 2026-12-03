package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.ALL
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.checksums
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.counters
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.database
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.dump
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.rows
import dev.rowcrane.engine.mysql.dump.MysqlRestoreLoadSupport.schemas
import java.nio.file.Path
import java.util.UUID

/**
 * Fixtures of the replace tests. The target has the kept tables `p` (parent of `b`) and `k` (child of `a` and `b`) and
 * the replaced tables `a` and `b` (`b` is a child of `a` and of `p`); the source has `a` and `b` with other rows and no
 * key towards `p`.
 */
internal object MysqlRestoreReplaceSupport {

    class Env(val image: String, val target: String, val source: String, val file: Path, val inventory: MysqlDumpInventory, val dir: Path) {
        fun backup(): Path = dir.resolve("backup-" + UUID.randomUUID() + ".sql.gz")
        fun drop() {
            MysqlDumpSupport.drop(image, target, source)
        }
    }

    private const val A =
        "CREATE TABLE a (id INT NOT NULL AUTO_INCREMENT PRIMARY KEY, label VARCHAR(20) NOT NULL DEFAULT 'x', KEY ix_a_label (label))"

    fun targetScripts(): List<String> = listOf(
        "CREATE TABLE p (id INT NOT NULL PRIMARY KEY)",
        A,
        "CREATE TABLE b (id INT NOT NULL PRIMARY KEY, a_id INT NULL, p_id INT NULL, v VARCHAR(20) NULL, " +
            "CONSTRAINT fk_b_a FOREIGN KEY (a_id) REFERENCES a (id) ON DELETE CASCADE, " +
            "CONSTRAINT fk_b_p FOREIGN KEY (p_id) REFERENCES p (id))",
        "CREATE TABLE k (id INT NOT NULL PRIMARY KEY, a_id INT NULL, b_id INT NULL, " +
            "CONSTRAINT fk_k_a FOREIGN KEY (a_id) REFERENCES a (id) ON UPDATE CASCADE, " +
            "CONSTRAINT fk_k_b FOREIGN KEY (b_id) REFERENCES b (id))",
        "INSERT INTO p VALUES (1), (2)",
        "INSERT INTO a (id, label) VALUES (1, 'old1'), (2, 'old2'), (3, 'old3')",
        "INSERT INTO b VALUES (1, 1, 1, 'oldb1'), (2, 2, 2, 'oldb2')",
        "INSERT INTO k VALUES (1, 1, 1), (2, 2, 2)",
    )

    const val DEFAULT_A = "(1, 'new1'), (2, 'new2'), (3, 'new3'), (4, 'new4')"
    const val DEFAULT_B = "(1, 1, NULL, 'nb1'), (2, 2, NULL, 'nb2'), (3, 4, NULL, 'nb3')"

    fun sourceScripts(a: String, b: String, extra: List<String> = emptyList()): List<String> = listOf(
        A,
        "CREATE TABLE b (id INT NOT NULL PRIMARY KEY, a_id INT NULL, p_id INT NULL, v VARCHAR(20) NULL, " +
            "CONSTRAINT fk_b_a FOREIGN KEY (a_id) REFERENCES a (id) ON DELETE CASCADE)",
        "SET FOREIGN_KEY_CHECKS=0",
        "INSERT INTO a (id, label) VALUES $a",
        "INSERT INTO b VALUES $b",
    ) + extra

    /** The target and a source database on [image], and the dump of the source (of [content]) in [dir]. */
    fun env(
        image: String,
        dir: Path,
        a: String = DEFAULT_A,
        b: String = DEFAULT_B,
        content: DumpContent = DumpContent.STRUCTURE_AND_DATA,
        sourceExtra: List<String> = emptyList(),
    ): Env {
        val target = database(image) { targetScripts() }
        val source = database(image) { sourceScripts(a, b, sourceExtra) }
        val file = dir.resolve("source-" + UUID.randomUUID() + ".sql.gz")
        dump(image, source, if (content == DumpContent.STRUCTURE_AND_DATA) ALL else DumpOptions(content, null, emptySet()), file)
        return Env(image, target, source, file, MysqlDumpReader.inventory(file), dir)
    }

    /** Tables, columns, indexes, keys with their actions, rows, checksums and counters of [db]: what a restore may not change by accident. */
    fun snapshot(image: String, db: String): List<Any?> {
        val tables = rows(image, db, "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME")
        val columns = rows(
            image, db,
            "SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, IFNULL(COLUMN_DEFAULT, 'NULL'), EXTRA FROM information_schema.COLUMNS " +
                "WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME, ORDINAL_POSITION",
        )
        val indexes = rows(
            image, db,
            "SELECT TABLE_NAME, INDEX_NAME, COLUMN_NAME, SEQ_IN_INDEX FROM information_schema.STATISTICS " +
                "WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX",
        )
        return listOf(tables, columns, indexes, keys(image, db), tables.map { rows(image, db, "SELECT * FROM `$it` ORDER BY 1") }, checksums(image, db, tables), counters(image, db))
    }

    /** The foreign keys of [db]: table, name, column, referenced database (this one or not), table, column, update and delete action. */
    fun keys(image: String, db: String): List<String> =
        rows(
            image, db,
            "SELECT c.TABLE_NAME, c.CONSTRAINT_NAME, c.COLUMN_NAME, c.REFERENCED_TABLE_SCHEMA = DATABASE(), c.REFERENCED_TABLE_NAME, " +
                "c.REFERENCED_COLUMN_NAME, r.UPDATE_RULE, r.DELETE_RULE FROM information_schema.KEY_COLUMN_USAGE c " +
                "JOIN information_schema.REFERENTIAL_CONSTRAINTS r ON r.CONSTRAINT_SCHEMA = c.CONSTRAINT_SCHEMA AND r.CONSTRAINT_NAME = c.CONSTRAINT_NAME " +
                "AND r.TABLE_NAME = c.TABLE_NAME WHERE c.TABLE_SCHEMA = DATABASE() AND c.REFERENCED_TABLE_NAME IS NOT NULL " +
                "ORDER BY c.TABLE_NAME, c.CONSTRAINT_NAME, c.ORDINAL_POSITION",
        )

    /** The scratch databases of a restore that are on the server. */
    fun scratch(image: String): Set<String> =
        schemas(image).filter { it.startsWith("rowcrane_stage_") || it.startsWith("rowcrane_old_") }.toSet()

    /** Progress that tells the test when a phase or a table starts. */
    class Hooks(val onPhase: (String) -> Unit = {}, val onTable: (String) -> Unit = {}) : RestoreProgress {
        val phases = ArrayList<String>()
        override fun phase(name: String) {
            phases.add(name)
            onPhase(name)
        }
        override fun statement(kind: String, objectName: String?) {}
        override fun table(name: String, index: Int, total: Int) = onTable(name)
        override fun rows(count: Long) {}
        override fun read(compressedBytes: Long, totalCompressedBytes: Long) {}
    }

    fun admin(image: String) = MysqlServers.rawConnection(image)
}
