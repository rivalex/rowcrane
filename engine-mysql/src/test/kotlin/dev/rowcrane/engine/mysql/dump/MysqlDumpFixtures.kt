package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.model.ColumnDef
import dev.rowcrane.engine.core.model.ForeignKey
import dev.rowcrane.engine.core.model.IndexDef
import dev.rowcrane.engine.core.model.IndexPart
import dev.rowcrane.engine.core.model.KeyConstraint
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.mysql.MysqlDdlRenderer
import dev.rowcrane.engine.mysql.MysqlIdentifiers
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.zip.GZIPOutputStream

/**
 * Dump files for the reader tests, built without a server: the text is assembled in the order and with the exact
 * lines of `MysqlDump.write`, from the real renderers (`MysqlDdlRenderer.dumpTable`, `dumpForeignKey`,
 * `MysqlDumpCatalog.createView`, `MysqlDumpValues`). A test compares the fixed lines below with the private constants
 * of the writer, so the two cannot drift apart unnoticed.
 */
internal object MysqlDumpFixtures {

    const val RESTORE_LINE = "-- Restore with the mysql client: mysql --default-character-set=utf8mb4 <database>"

    val SET_LINES = listOf(
        "SET NAMES utf8mb4;",
        "SET TIME_ZONE='+00:00';",
        "SET SQL_MODE='NO_AUTO_VALUE_ON_ZERO';",
        "SET FOREIGN_KEY_CHECKS=0;",
        "SET UNIQUE_CHECKS=0;",
    )

    val END_LINES = listOf(
        "SET FOREIGN_KEY_CHECKS=1;",
        "SET UNIQUE_CHECKS=1;",
    )

    /** A table with the rows to dump: [rows] hold the text of every value, null for `NULL`. */
    class Data(val table: TableDef, val rows: List<List<String?>>, val counter: Long? = null)

    fun column(name: String, type: String = "int", autoIncrement: Boolean = false, charset: String? = null, collation: String? = null) =
        ColumnDef(
            name, type, notNull = true, default = null, identity = null, generated = null, collation = collation, comment = null,
            charset = charset, autoIncrement = autoIncrement,
        )

    fun index(name: String, vararg columns: String, kind: String? = null) = IndexDef(
        name = name, definition = "", unique = false, kind = kind, method = if (kind == null) "BTREE" else null,
        parts = columns.map { IndexPart(it, null, null, false) },
    )

    fun foreignKey(name: String, column: String, referenced: String, onDelete: String = "CASCADE") = ForeignKey(
        name = name, columns = listOf(column), refSchema = "shop", refTable = referenced, refColumns = listOf("id"),
        onUpdate = "RESTRICT", onDelete = onDelete, deferrable = false, initiallyDeferred = false,
    )

    fun table(
        name: String,
        columns: List<ColumnDef>,
        uniques: List<KeyConstraint> = emptyList(),
        indexes: List<IndexDef> = emptyList(),
        foreignKeys: List<ForeignKey> = emptyList(),
        charset: String? = "utf8mb4",
        collation: String? = "utf8mb4_unicode_ci",
    ) = TableDef(
        schema = "shop", name = name, owner = null, comment = null, unlogged = false, columns = columns,
        primaryKey = KeyConstraint("PRIMARY", listOf("id"), false, false), uniques = uniques, checks = emptyList(),
        foreignKeys = foreignKeys, indexes = indexes, unsupported = emptyList(), engine = "InnoDB", charset = charset, collation = collation,
    )

    /** What the file of a whole dump holds: two tables, one of them named like a reserved word, and a view. */
    val CUSTOMERS = table(
        "customers",
        listOf(column("id", autoIncrement = true), column("name", "varchar(50)"), column("email", "varchar(100)")),
        uniques = listOf(KeyConstraint("u_email", listOf("email"), false, false)),
        indexes = listOf(index("by_name", "name")),
    )

    val ORDERS = table(
        "order",
        listOf(column("id", autoIncrement = true), column("customer_id"), column("title", "varchar(80)"), column("note", "text")),
        indexes = listOf(
            index("by_customer", "customer_id"),
            index("ft_title", "title", kind = "FULLTEXT"),
            index("ft_note", "note", kind = "FULLTEXT"),
        ),
        foreignKeys = listOf(foreignKey("fk_order_customer", "customer_id", "customers")),
    )

    /** The value that closes a string early in the `gbk` character set; the writer escapes it as `\'` and `\\`. */
    const val GBK_VALUE = "中' 中\\! touch /tmp/rowcrane-pwned #"

    /** A value with a statement end, a comment end, line comments and an executable comment inside a string. */
    const val NASTY_VALUE = "a; b */ -- c # d /*! e */ \\ f"

    val CUSTOMER_ROWS = listOf(
        listOf("1", "Ada", "ada@example.org"),
        listOf("2", "Bob", "bob@example.org"),
        listOf("3", "Cy", null),
    )

    val ORDER_ROWS = listOf(
        listOf("1", "1", "First", GBK_VALUE),
        listOf("2", "2", "Second", NASTY_VALUE),
        listOf("3", "3", "Third", null),
    )

    val VIEW = MysqlDumpCatalog.createView(
        "v_orders", "UNDEFINED", "DEFINER", null,
        "select `order`.`id` AS `id`,`customers`.`name` AS `name` from (`order` join `customers` on((`order`.`customer_id` = `customers`.`id`)))",
    )

    fun whole(): List<Data> = listOf(Data(CUSTOMERS, CUSTOMER_ROWS, 4), Data(ORDERS, ORDER_ROWS, 4))

    /**
     * The text of a dump as `MysqlDump.write` assembles it. [rowsPerStatement] is the number of rows of an `INSERT`
     * (the writer starts a new statement at its size bound). A table without [Data.rows] has no `INSERT`.
     */
    fun text(
        content: DumpContent,
        data: List<Data>,
        views: List<String> = emptyList(),
        rowsPerStatement: Int = 2,
        withClosingLines: Boolean = true,
        serverVersion: String = "8.0.36",
    ): String {
        val withStructure = content != DumpContent.DATA
        val withData = content != DumpContent.STRUCTURE
        val tables = data.map { it.table }
        val counters = data.filter { it.counter != null }.associate { it.table.name to it.counter!! }
        val inCreate = content == DumpContent.STRUCTURE_AND_DATA
        val rendered = if (withStructure) {
            data.map { MysqlDdlRenderer.dumpTable(it.table, if (inCreate && withData) it.counter else null) }
        } else {
            emptyList()
        }
        val header = DumpHeader(
            rowcraneVersion = "test",
            engine = Engine.MYSQL,
            serverVersion = serverVersion,
            database = "shop",
            createdUtc = Instant.parse("2026-11-17T10:00:00Z"),
            content = content,
            ownersAndGrants = false,
            masked = false,
            objectCounts = linkedMapOf("tables" to tables.size, "views" to views.size),
        )
        val out = StringBuilder()
        out.append(header.render()).append("-- snapshot-excluded: 0\n").append(RESTORE_LINE).append("\n")
        out.append("\n").append(SET_LINES.joinToString("\n")).append("\n")
        if (withStructure && rendered.isNotEmpty()) out.append("\n").append(rendered.joinToString("\n") { it.create })
        if (withData) for (d in data) out.append(inserts(d, rowsPerStatement))
        if (!withStructure) {
            val lines = data.mapNotNull { d -> counters[d.table.name]?.let { "ALTER TABLE ${MysqlIdentifiers.quote(d.table.name)} AUTO_INCREMENT=$it;\n" } }
            if (lines.isNotEmpty()) out.append("\n").append(lines.joinToString(""))
        }
        if (withStructure) {
            val indexes = rendered.mapNotNull { it.addIndexes }
            val keys = tables.flatMap { t -> t.foreignKeys.map { MysqlDdlRenderer.dumpForeignKey(t, it) } }
            if (indexes.isNotEmpty() || keys.isNotEmpty()) out.append("\n").append((indexes + keys).joinToString("\n"))
            if (views.isNotEmpty()) out.append("\n").append(views.joinToString("\n"))
        }
        if (withClosingLines) out.append("\n").append(END_LINES.joinToString("\n")).append("\n")
        return out.toString()
    }

    /** The `INSERT` statements of one table, in the writer's shape: `INSERT INTO ... VALUES\n(row),\n(row);\n`. */
    fun inserts(d: Data, rowsPerStatement: Int): String {
        if (d.rows.isEmpty()) return ""
        val columns = d.table.columns
        val kinds = columns.map { MysqlDumpValues.kind(it.type.substringBefore('(')) }
        val head = "INSERT INTO ${MysqlIdentifiers.quote(d.table.name)} (${columns.joinToString(", ") { MysqlIdentifiers.quote(it.name) }}) VALUES\n"
        return d.rows.chunked(rowsPerStatement).joinToString("") { chunk ->
            head + chunk.joinToString(",\n") { row ->
                "(" + row.indices.joinToString(",") { i -> value(row[i], kinds[i]) } + ")"
            } + ";\n"
        }
    }

    private fun value(text: String?, kind: ValueKind): String {
        val out = ByteArrayOutputStream()
        MysqlDumpValues.write(out, text?.toByteArray(Charsets.UTF_8), kind)
        return out.toString(Charsets.UTF_8)
    }

    /** Writes [text] as a gzip file named [name] in [dir]. */
    fun write(dir: Path, name: String, text: String): Path = writeBytes(dir, name, text.toByteArray(Charsets.UTF_8))

    fun writeBytes(dir: Path, name: String, bytes: ByteArray): Path {
        val file = dir.resolve(name)
        GZIPOutputStream(Files.newOutputStream(file)).use { it.write(bytes) }
        return file
    }
}
