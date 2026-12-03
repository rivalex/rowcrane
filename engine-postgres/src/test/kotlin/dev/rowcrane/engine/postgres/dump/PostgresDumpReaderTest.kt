package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.FileStamp
import dev.rowcrane.engine.core.dump.FormatReason
import dev.rowcrane.engine.core.dump.RestoreFormatException
import dev.rowcrane.engine.core.model.ExtensionDef
import dev.rowcrane.engine.postgres.PostgresIdentifiers
import dev.rowcrane.engine.postgres.PostgresLiterals
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.Random
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** The lexer and the dump reader on generated gzip files (no server). */
class PostgresDumpReaderTest {

    @TempDir
    lateinit var dir: Path

    private var counter = 0

    // ---- helpers ----

    private fun sql(text: String): String = text.replace('¤', '$')

    private fun header(
        content: String = "STRUCTURE_AND_DATA",
        engine: String = "POSTGRESQL",
        extra: String = "",
        counts: String = "-- objects.tables: 2\n",
    ): String =
        "-- Rowcrane dump v1\n-- rowcrane-version: test\n-- engine: $engine\n-- server-version: 18.0\n-- database: d\n" +
            "-- created-utc: 2026-11-04T10:00:00Z\n-- content: $content\n-- owners-and-grants: false\n-- masked: false\n" +
            "$counts$extra"

    /** The object counts the writer puts in the header, counted from the statements of [body]. */
    private fun countsOf(body: String, tables: Int? = null, views: Int? = null, sequences: Int? = null, extensions: Int? = null): String {
        fun count(pattern: String) = Regex(pattern, RegexOption.MULTILINE).findAll(body).count()
        return "-- objects.tables: ${tables ?: count("^CREATE (UNLOGGED )?TABLE ")}\n" +
            "-- objects.views: ${views ?: count("^CREATE VIEW ")}\n" +
            "-- objects.sequences: ${sequences ?: count("^CREATE SEQUENCE ")}\n" +
            "-- objects.extensions: ${extensions ?: count("^CREATE EXTENSION ")}\n"
    }

    /**
     * The schemas `app` and `a` that most bodies below build in, created first unless the body creates schemas itself:
     * a dump with structure may name only objects it creates.
     */
    private fun schemasFor(body: String, content: String): String =
        if (content == "DATA" || Regex("^CREATE SCHEMA [a-z0-9]+;", RegexOption.MULTILINE).containsMatchIn(body)) "" else "CREATE SCHEMA app;\nCREATE SCHEMA a;\n"

    private val sets = "SET client_encoding = 'UTF8';\nSET standard_conforming_strings = on;\n" +
        "SET check_function_bodies = false;\nSET search_path = '';\n"

    private fun dump(body: String, content: String = "STRUCTURE_AND_DATA", extra: String = "", counts: String? = null): String =
        header(content, extra = extra, counts = counts ?: countsOf(schemasFor(body, content) + body)) + "\n" + sets + "\n" +
            schemasFor(body, content) + body

    private fun gz(text: String): Path = gzBytes(text.toByteArray(Charsets.UTF_8))

    private fun gzBytes(bytes: ByteArray): Path {
        val path = dir.resolve("d${counter++}.sql.gz")
        GZIPOutputStream(Files.newOutputStream(path)).use { it.write(bytes) }
        return path
    }

    private fun lineOf(text: String, needle: String): Long {
        val at = text.indexOf(needle)
        assertTrue(at >= 0, "$needle is not in the text")
        return text.substring(0, at).count { it == '\n' } + 1L
    }

    /** An inventory made by hand, to run `read` on a file the way a caller with a good inventory would. */
    private fun handInventory(path: Path, content: DumpContent): PostgresDumpInventory {
        val header = DumpHeader.parse(header(content.name).lines())!!
        return PostgresDumpInventory(
            header, FileStamp.of(path), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            emptyList(), emptyList(), emptyList(), 0, emptyList(), emptyList(), emptyList(),
        )
    }

    /** Both passes must refuse [text] with [reason] at [line]. */
    private fun assertRefused(text: String, reason: FormatReason, line: Long, detail: String? = null, content: DumpContent = DumpContent.STRUCTURE_AND_DATA) {
        val path = gz(text)
        val fromInventory = assertThrows(RestoreFormatException::class.java) { PostgresDumpReader.inventory(path) }
        assertEquals(reason, fromInventory.reason, fromInventory.message)
        assertEquals(line, fromInventory.line, fromInventory.message)
        if (detail != null) assertEquals(detail, fromInventory.detail)
        if (reason != FormatReason.NOT_A_ROWCRANE_DUMP && reason != FormatReason.WRONG_ENGINE) {
            val fromRead = assertThrows(RestoreFormatException::class.java) {
                PostgresDumpReader.read(path, handInventory(path, content), {}, { _, s -> s.readBytes() }, { _, _ -> })
            }
            assertEquals(reason, fromRead.reason, fromRead.message)
            assertEquals(line, fromRead.line, fromRead.message)
        }
    }

    private class Seen(val statements: List<DumpStatement>, val copies: List<Pair<DumpStatement, String>>)

    private fun readAll(path: Path, inventory: PostgresDumpInventory): Seen {
        val statements = ArrayList<DumpStatement>()
        val copies = ArrayList<Pair<DumpStatement, String>>()
        PostgresDumpReader.read(
            path,
            inventory,
            { statements.add(it) },
            { s, stream -> copies.add(s to String(stream.readBytes(), Charsets.UTF_8)) },
            { _, _ -> },
        )
        return Seen(statements, copies)
    }

    private fun split(text: String): List<Pair<String, Long>> {
        val lexer = PostgresSqlLexer()
        val out = ArrayList<Pair<String, Long>>()
        for (b in text.toByteArray(Charsets.UTF_8)) {
            when (lexer.accept(b.toInt() and 0xff)) {
                PostgresSqlLexer.Event.STATEMENT -> {
                    out.add(lexer.statementText() to lexer.statementLine)
                    lexer.next()
                }
                PostgresSqlLexer.Event.META_COMMAND -> throw AssertionError("meta-command in $text")
                PostgresSqlLexer.Event.NONE -> Unit
            }
        }
        return out
    }

    private fun texts(text: String): List<String> = split(text).map { it.first }

    // ---- lexer ----

    @Test
    fun `a line comment hides a semicolon and a quote`() {
        assertEquals(listOf("SELECT 1"), texts("-- a; it's\nSELECT 1;"))
        assertEquals(listOf("SELECT 1 --;"), texts("SELECT 1 --;\n;"))
    }

    @Test
    fun `block comments nest and hide a semicolon, a quote and a newline`() {
        assertEquals(listOf("SELECT 1"), texts("/* a; ' /* b; '\n*/ still; ' */ SELECT 1;"))
        assertEquals(listOf("SELECT 1 /* x; */ + 1"), texts("SELECT 1 /* x; */ + 1;"))
    }

    @Test
    fun `a single quoted string keeps a semicolon, doubled quotes and a newline`() {
        assertEquals(listOf("SELECT 'a;b''c\nd'"), texts("SELECT 'a;b''c\nd';"))
        assertEquals(listOf("SELECT ''"), texts("SELECT '';"))
        assertEquals(listOf("SELECT '''', 2", "SELECT 3"), texts("SELECT '''', 2; SELECT 3;"))
    }

    @Test
    fun `an escape string honours a backslash before a quote and doubled quotes`() {
        assertEquals(listOf("""SELECT E'a\'b;'"""), texts("""SELECT E'a\'b;';"""))
        assertEquals(listOf("""SELECT e'x\\' , 1"""), texts("""SELECT e'x\\' , 1;"""))
        assertEquals(listOf("SELECT E'it''s;\n'"), texts("SELECT E'it''s;\n';"))
    }

    @Test
    fun `a plain string does not treat a backslash as an escape`() {
        assertEquals(listOf("""SELECT 'a\' , 1"""), texts("""SELECT 'a\' , 1;"""))
    }

    @Test
    fun `unicode, bit and hex strings are strings`() {
        assertEquals(listOf("SELECT U&'d\\0061t;\n'''"), texts("SELECT U&'d\\0061t;\n''';"))
        assertEquals(listOf("SELECT B'10;1\n''0'"), texts("SELECT B'10;1\n''0';"))
        assertEquals(listOf("SELECT X'a;b\n''c'"), texts("SELECT X'a;b\n''c';"))
    }

    @Test
    fun `quoted identifiers keep a semicolon, doubled quotes and a newline`() {
        assertEquals(listOf("SELECT \"we;ird\" FROM t"), texts("SELECT \"we;ird\" FROM t;"))
        assertEquals(listOf("SELECT \"q\"\"x;\n'\""), texts("SELECT \"q\"\"x;\n'\";"))
        assertEquals(listOf("SELECT U&\"d\\0061;\n'\""), texts("SELECT U&\"d\\0061;\n'\";"))
    }

    @Test
    fun `dollar quotes keep a semicolon, a quote and a newline`() {
        assertEquals(listOf(sql("SELECT ¤¤ ; ' \n ¤¤")), texts(sql("SELECT ¤¤ ; ' \n ¤¤;")))
        assertEquals(listOf(sql("SELECT ¤fn¤ ; ' \n ¤fn¤")), texts(sql("SELECT ¤fn¤ ; ' \n ¤fn¤;")))
        assertEquals(listOf(sql("SELECT ¤a¤ ¤b¤ ; ¤b¤ ¤a¤")), texts(sql("SELECT ¤a¤ ¤b¤ ; ¤b¤ ¤a¤;")))
        assertEquals(listOf(sql("SELECT ¤a¤ ¤¤ ; ¤a¤")), texts(sql("SELECT ¤a¤ ¤¤ ; ¤a¤;")))
        assertEquals(listOf(sql("SELECT ¤a¤ ¤ab¤ ; ¤a¤")), texts(sql("SELECT ¤a¤ ¤ab¤ ; ¤a¤;")))
    }

    @Test
    fun `a dollar followed by a digit is a parameter, not a quote`() {
        assertEquals(listOf(sql("SELECT ¤1, ¤2"), "SELECT 3"), texts(sql("SELECT ¤1, ¤2; SELECT 3;")))
        assertEquals(listOf(sql("SELECT a¤b ¤ 1"), "SELECT 2"), texts(sql("SELECT a¤b ¤ 1; SELECT 2;")))
    }

    @Test
    fun `parentheses keep a semicolon inside`() {
        assertEquals(listOf("SELECT (1; 2)", "SELECT 3"), texts("SELECT (1; 2); SELECT 3;"))
        assertEquals(listOf("SELECT ((1;) ; 2)"), texts("SELECT ((1;) ; 2);"))
        assertEquals(listOf("SELECT ')' , (1)"), texts("SELECT ')' , (1);"))
    }

    @Test
    fun `an e, b, x or u that is not a string prefix is an identifier`() {
        assertEquals(listOf("SELECT e, b, x FROM t", "SELECT u & 1", "SELECT u&&x"), texts("SELECT e, b, x FROM t; SELECT u & 1; SELECT u&&x;"))
    }

    @Test
    fun `statements carry the line of their first token`() {
        val split = split("-- c\n\nSELECT 1;\nSELECT\n  2;\n\n/* x\n*/ SELECT 'a\nb';")
        assertEquals(listOf("SELECT 1" to 3L, "SELECT\n  2" to 4L, "SELECT 'a\nb'" to 8L), split)
    }

    @Test
    fun `an empty statement is skipped`() {
        assertEquals(listOf("SELECT 1"), texts(";; SELECT 1; ;"))
    }

    @Test
    fun `tokens fold ASCII letters of an unquoted word and keep a quoted identifier`() {
        val lexer = PostgresSqlLexer()
        for (b in "Select ABC\u00c9 \"Ab\"\"c\" 'S' 12 (".toByteArray(Charsets.UTF_8)) lexer.accept(b.toInt() and 0xff)
        for (b in ");".toByteArray()) lexer.accept(b.toInt())
        val tokens = lexer.tokens.map { it.kind to it.text }
        assertEquals(
            listOf(
                TokenKind.WORD to "select",
                TokenKind.WORD to "abc\u00c9",
                TokenKind.QUOTED_IDENT to "Ab\"c",
                TokenKind.STRING to "S",
                TokenKind.NUMBER to "12",
                TokenKind.PUNCT to "(",
                TokenKind.PUNCT to ")",
            ),
            tokens,
        )
    }

    @Test
    fun `a backslash outside quotes and comments is a meta-command, with its line`() {
        val lexer = PostgresSqlLexer()
        val events = "SELECT 1;\n\\! touch /tmp/x".toByteArray().map { lexer.accept(it.toInt()) }
        assertEquals(1, events.count { it == PostgresSqlLexer.Event.META_COMMAND })
        assertEquals(2L, lexer.line)
    }

    @Test
    fun `a backslash inside a string, a comment or a dollar quote is not a meta-command`() {
        assertEquals(listOf("SELECT 'a\n\\b'"), texts("SELECT 'a\n\\b';"))
        assertEquals(listOf("SELECT 1"), texts("-- \\! x\nSELECT 1;"))
        assertEquals(listOf("SELECT 1"), texts("/* \n\\! x */ SELECT 1;"))
        assertEquals(listOf(sql("SELECT ¤¤\n\\! x¤¤")), texts(sql("SELECT ¤¤\n\\! x¤¤;")))
        assertEquals(listOf("SELECT \"a\n\\b\""), texts("SELECT \"a\n\\b\";"))
    }

    @Test
    fun `input that ends inside a construct reports the line where the statement starts`() {
        fun unterminated(text: String): Long? {
            val lexer = PostgresSqlLexer()
            for (b in text.toByteArray()) {
                if (lexer.accept(b.toInt() and 0xff) == PostgresSqlLexer.Event.STATEMENT) lexer.next()
            }
            return lexer.unterminatedLine()
        }
        assertEquals(1L, unterminated("SELECT 'abc"))
        assertEquals(2L, unterminated("SELECT 1;\nSELECT 'a\nb"))
        assertEquals(2L, unterminated(sql("SELECT 1;\nSELECT ¤x¤ ; ")))
        assertEquals(1L, unterminated("/* x\n y"))
        assertEquals(3L, unterminated("\n\n  SELECT 1"))
        assertEquals(1L, unterminated("SELECT (1;\n2"))
        assertEquals(1L, unterminated("SELECT \"abc"))
        assertNull(unterminated("SELECT 1;\n-- done"))
        assertNull(unterminated("SELECT 1;\n"))
    }

    // ---- reader: accepted shapes ----

    private val allShapes = """
CREATE SCHEMA app;
CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA public;
CREATE SEQUENCE app.s
    START WITH 5;
-- not rendered: something; with 'quotes'
CREATE TABLE app.t (
    id bigint,
    n text DEFAULT E'a\'b;',
    CONSTRAINT c CHECK ((id > 0))
);

CREATE UNLOGGED TABLE "app"."u" ();

CREATE TABLE "app"."w" (
    id integer
);
ALTER SEQUENCE app.s OWNED BY app.t.id;

""" + "COPY \"app\".\"t\" (\"id\", \"n\") FROM stdin;\n1\tx\n2\tDROP TABLE x;\n\\\\.\n\\\\! touch /tmp/x\n\\N\t\\N\n\\.\n" +
        "\nCOPY \"app\".\"u\" FROM stdin;\n\\.\n" +
        "\nCOPY app.w FROM stdin;\n10\n11\n12\n\\.\n" + """

SELECT pg_catalog.setval('"app"."s"', 5, false);
SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('"app"."t"', 'id'), -3, true);

CREATE INDEX ix ON app.t USING btree (n);
CREATE UNIQUE INDEX ux ON ONLY app.t (id);
ALTER TABLE app.t
    ADD CONSTRAINT fk FOREIGN KEY (id) REFERENCES app.w (id) ON DELETE CASCADE;
CREATE VIEW app.v AS
SELECT E'a\'b;' AS x, ¤fn¤ ; ¤fn¤ AS y, 1 AS "we;ird" FROM app.t;
CREATE VIEW app.v2 AS
SELECT 1;
COMMENT ON SCHEMA app IS 'x';
COMMENT ON TABLE app.t IS E'it\'s';
COMMENT ON COLUMN app.t.n IS 'c';
COMMENT ON SEQUENCE app.s IS 'c';
COMMENT ON VIEW app.v IS 'c';
""".replace('¤', '$')

    private val t = TableRef("app", "t")
    private val u = TableRef("app", "u")
    private val w = TableRef("app", "w")

    @Test
    fun `every shape the writer produces is accepted and classified`() {
        val text = dump(allShapes, extra = "-- data-order-cycle: app.t\n-- data-order-cycle: app.w\n-- dropped-foreign-key: gone\n")
        val path = gz(text)
        val inventory = PostgresDumpReader.inventory(path)
        val seen = readAll(path, inventory)
        val all = (seen.statements + seen.copies.map { it.first }).sortedBy { it.line }

        assertEquals(
            listOf(
                StatementKind.SET, StatementKind.SET, StatementKind.SET, StatementKind.SET,
                StatementKind.CREATE_SCHEMA, StatementKind.CREATE_EXTENSION, StatementKind.CREATE_SEQUENCE,
                StatementKind.CREATE_TABLE, StatementKind.CREATE_TABLE, StatementKind.CREATE_TABLE,
                StatementKind.ALTER_SEQUENCE_OWNED_BY,
                StatementKind.COPY, StatementKind.COPY, StatementKind.COPY,
                StatementKind.SET_SEQUENCE_VALUE, StatementKind.SET_SEQUENCE_VALUE,
                StatementKind.CREATE_INDEX, StatementKind.CREATE_INDEX, StatementKind.ADD_FOREIGN_KEY,
                StatementKind.CREATE_VIEW, StatementKind.CREATE_VIEW,
                StatementKind.COMMENT, StatementKind.COMMENT, StatementKind.COMMENT, StatementKind.COMMENT, StatementKind.COMMENT,
            ),
            all.map { it.kind },
        )
        assertEquals(all.size, inventory.statements)

        fun of(kind: StatementKind) = all.filter { it.kind == kind }
        assertEquals("app", of(StatementKind.CREATE_SCHEMA).single().schema)
        assertEquals(ExtensionDef("citext", "public"), of(StatementKind.CREATE_EXTENSION).single().extension)
        assertEquals(TableRef("app", "s"), of(StatementKind.CREATE_SEQUENCE).single().table)
        assertEquals(listOf(t, u, w), of(StatementKind.CREATE_TABLE).map { it.table })
        assertEquals(TableRef("app", "s"), of(StatementKind.ALTER_SEQUENCE_OWNED_BY).single().table)
        assertEquals(listOf(t, t), of(StatementKind.CREATE_INDEX).map { it.table })
        val fk = of(StatementKind.ADD_FOREIGN_KEY).single()
        assertEquals(Triple(t, "fk", w), Triple(fk.table, fk.constraint, fk.referenced))
        assertEquals(listOf(TableRef("app", "v"), TableRef("app", "v2")), of(StatementKind.CREATE_VIEW).map { it.table })
        assertEquals(listOf(t, u, w), of(StatementKind.COPY).map { it.table })
        assertEquals(listOf(listOf("id", "n"), null, null), of(StatementKind.COPY).map { it.columns })
        assertTrue(of(StatementKind.CREATE_TABLE)[0].text.startsWith("CREATE TABLE app.t ("), of(StatementKind.CREATE_TABLE)[0].text)
        assertTrue(!of(StatementKind.CREATE_TABLE)[0].text.endsWith(";"))
        assertEquals(lineOf(text, "CREATE SCHEMA app;"), of(StatementKind.CREATE_SCHEMA).single().line)
        assertEquals(lineOf(text, "CREATE TABLE app.t ("), of(StatementKind.CREATE_TABLE)[0].line)
        assertEquals(lineOf(text, "COPY app.w FROM"), of(StatementKind.COPY)[2].line)

        assertEquals(listOf("app.t", "app.w"), inventory.dataOrderCycle)
        assertEquals(listOf("gone"), inventory.droppedForeignKeys)
        assertEquals(DumpContent.STRUCTURE_AND_DATA, inventory.header.content)
    }

    @Test
    fun `the inventory of a file with three blocks counts schemas, objects and rows`() {
        val text = dump(allShapes)
        val inventory = PostgresDumpReader.inventory(gz(text))
        assertEquals(listOf("app"), inventory.schemas)
        assertEquals(listOf(ExtensionDef("citext", "public")), inventory.extensions)
        assertEquals(listOf(TableRef("app", "s")), inventory.sequences)
        assertEquals(listOf(t, u, w), inventory.tables)
        assertEquals(listOf(TableRef("app", "v"), TableRef("app", "v2")), inventory.views)
        assertEquals(listOf(ForeignKeyInfo("fk", t, w)), inventory.foreignKeys)
        assertEquals(
            listOf(
                CopyInfo(t, listOf("id", "n"), 5, lineOf(text, "COPY \"app\".\"t\"")),
                CopyInfo(u, null, 0, lineOf(text, "COPY \"app\".\"u\"")),
                CopyInfo(w, null, 3, lineOf(text, "COPY app.w")),
            ),
            inventory.copies,
        )
        assertEquals(setOf("app", "public"), inventory.usedSchemas)
        assertEquals(emptyList<String>(), inventory.dataOrderCycle)
        assertEquals(emptyList<String>(), inventory.droppedForeignKeys)
        assertEquals(26, inventory.statements)
    }

    @Test
    fun `usedSchemas lists the created schemas and the schema of every table, sequence, view and extension`() {
        val body = "CREATE SCHEMA a;\nCREATE SCHEMA x;\nCREATE SCHEMA s1;\nCREATE SCHEMA t1;\nCREATE SCHEMA v1;\n" +
            "CREATE EXTENSION IF NOT EXISTS e WITH SCHEMA x;\nCREATE SEQUENCE s1.q;\n" +
            "CREATE TABLE t1.t ();\nCREATE VIEW v1.v AS\nSELECT 1;\n"
        val inventory = PostgresDumpReader.inventory(gz(dump(body)))
        assertEquals(setOf("a", "x", "s1", "t1", "v1"), inventory.usedSchemas)
    }

    @Test
    fun `read gives each COPY block as the bytes of its rows`() {
        val path = gz(dump(allShapes))
        val seen = readAll(path, PostgresDumpReader.inventory(path))
        assertEquals(
            listOf("1\tx\n2\tDROP TABLE x;\n\\\\.\n\\\\! touch /tmp/x\n\\N\t\\N\n", "", "10\n11\n12\n"),
            seen.copies.map { it.second },
        )
    }

    @Test
    fun `a callback that reads byte by byte or not at all leaves the reader at the next statement`() {
        val path = gz(dump(allShapes))
        val inventory = PostgresDumpReader.inventory(path)
        val kinds = ArrayList<StatementKind>()
        val bytes = ArrayList<Int>()
        var block = 0
        PostgresDumpReader.read(
            path, inventory,
            { kinds.add(it.kind) },
            { s, stream ->
                kinds.add(s.kind)
                block++
                when (block) {
                    1 -> {
                        var c = stream.read()
                        while (c >= 0) {
                            bytes.add(c)
                            c = stream.read()
                        }
                    }
                    2 -> stream.read(ByteArray(2))
                    else -> Unit
                }
            },
            { _, _ -> },
        )
        assertEquals("1\tx\n2\tDROP TABLE x;\n\\\\.\n\\\\! touch /tmp/x\n\\N\t\\N\n", String(ByteArray(bytes.size) { bytes[it].toByte() }, Charsets.UTF_8))
        val expected = PostgresDumpReader.inventory(path).statements
        assertEquals(expected, kinds.size)
        assertEquals(StatementKind.COMMENT, kinds.last())
    }

    @Test
    fun `data lines are never read as statements or meta-commands`() {
        val body = "CREATE TABLE app.t ();\n\nCOPY app.t FROM stdin;\nDROP TABLE x;\n\\\\! y\n\\.x\n\\\\.\n\\.\n"
        val inventory = PostgresDumpReader.inventory(gz(dump(body)))
        assertEquals(4L, inventory.copies.single().rows)
    }

    @Test
    fun `a data block of generated lines is read in full and progress comes at least once per MiB and at the end`() {
        val random = Random(42)
        val data = ByteArrayOutputStream()
        val line = ByteArray(41)
        val hex = "0123456789abcdef".toByteArray()
        val rows = 200_000
        for (i in 0 until rows) {
            for (j in 0 until 40) line[j] = hex[random.nextInt(16)]
            line[40] = '\n'.code.toByte()
            data.write(line)
        }
        val prefix = dump("CREATE TABLE app.t ();\n\nCOPY app.t FROM stdin;\n").toByteArray()
        val path = gzBytes(prefix + data.toByteArray() + "\\.\n".toByteArray())
        val inventory = PostgresDumpReader.inventory(path)
        assertEquals(rows.toLong(), inventory.copies.single().rows)

        val calls = ArrayList<Pair<Long, Long>>()
        var total = 0L
        PostgresDumpReader.read(path, inventory, {}, { _, s ->
            val chunk = ByteArray(10_000)
            while (true) {
                val n = s.read(chunk)
                if (n < 0) break
                total += n
            }
        }, { read, size -> calls.add(read to size) })
        assertEquals(rows * 41L, total)
        val size = Files.size(path)
        assertTrue(size > 3L * 1024 * 1024, "the file must hold several MiB of compressed input: $size")
        assertTrue(calls.size >= 4, "calls: ${calls.size}")
        assertTrue(calls.all { it.second == size })
        assertEquals(size, calls.last().first)
        var previous = 0L
        for ((read, _) in calls) {
            assertTrue(read >= previous && read - previous <= 1024 * 1024 + 256 * 1024, "gap ${read - previous}")
            previous = read
        }
    }

    // ---- reader: refusals ----

    @Test
    fun `a psql meta-command on its own line is refused with its line`() {
        val text = dump("CREATE TABLE app.t ();\n\\! touch /tmp/x\nCREATE TABLE app.u ();\n")
        assertRefused(text, FormatReason.PSQL_META_COMMAND, lineOf(text, "\\! touch"))
    }

    @Test
    fun `a statement of another shape is refused with its line and its text`() {
        val text = dump("CREATE TABLE app.t ();\nDROP TABLE t;\n")
        assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text, "DROP TABLE"), "DROP TABLE t")
    }

    @Test
    fun `a setval with a subquery is refused`() {
        val text = dump("SELECT pg_catalog.setval('s', (SELECT 1), true);\n")
        assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text, "SELECT pg_catalog"), "SELECT pg_catalog.setval('s', (SELECT 1), true)")
    }

    @Test
    fun `a setval with another shape is refused`() {
        for (statement in listOf(
            "SELECT pg_catalog.setval('s', 1, true) FROM t;",
            "SELECT pg_catalog.setval('s', 1);",
            "SELECT pg_catalog.setval('s', 1.5, true);",
            "SELECT pg_catalog.setval(s, 1, true);",
            "SELECT pg_catalog.setval('s', 1, maybe);",
            "SELECT 1;",
            "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('a', 'b', 'c'), 1, true);",
        )) {
            val text = dump("$statement\n")
            assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text, statement.take(20)))
        }
    }

    @Test
    fun `a COPY from a program or with options is refused`() {
        val text1 = dump("CREATE TABLE app.t ();\n\nCOPY app.t FROM PROGRAM 'id';\n")
        assertRefused(text1, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text1, "COPY app.t"), "COPY app.t FROM PROGRAM 'id'")
        val text2 = dump("CREATE TABLE app.t ();\n\nCOPY app.t FROM stdin WITH (FORMAT csv);\n")
        assertRefused(text2, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text2, "COPY app.t"), "COPY app.t FROM stdin WITH (FORMAT csv)")
        val text3 = dump("CREATE TABLE app.t ();\n\nCOPY app.t FROM stdin; -- x\n1\n\\.\n")
        assertRefused(text3, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text3, "COPY app.t"))
    }

    @Test
    fun `a COPY into a table the dump does not create is refused`() {
        val text = dump("CREATE TABLE app.t ();\n\nCOPY app.other FROM stdin;\n1\n\\.\n")
        assertRefused(text, FormatReason.COPY_TARGET_NOT_IN_DUMP, lineOf(text, "COPY app.other"))
        val before = dump("COPY app.t FROM stdin;\n1\n\\.\nCREATE TABLE app.t ();\n")
        assertRefused(before, FormatReason.COPY_TARGET_NOT_IN_DUMP, lineOf(before, "COPY app.t"))
    }

    @Test
    fun `a COPY into a table that is not in the dump is accepted in a data dump`() {
        val inventory = PostgresDumpReader.inventory(gz(dump("COPY app.other FROM stdin;\n1\n2\n\\.\n", "DATA")))
        assertEquals(2L, inventory.copies.single().rows)
        assertEquals(emptyList<TableRef>(), inventory.tables)
    }

    @Test
    fun `a COPY or a sequence value in a structure dump is refused`() {
        val copy = dump("CREATE TABLE app.t ();\n\nCOPY app.t FROM stdin;\n1\n\\.\n", "STRUCTURE")
        assertRefused(copy, FormatReason.NOT_ALLOWED_FOR_CONTENT, lineOf(copy, "COPY app.t"), "COPY app.t FROM stdin", DumpContent.STRUCTURE)
        val setval = dump("SELECT pg_catalog.setval('\"app\".\"s\"', 1, true);\n", "STRUCTURE")
        assertRefused(setval, FormatReason.NOT_ALLOWED_FOR_CONTENT, lineOf(setval, "SELECT pg_catalog"), null, DumpContent.STRUCTURE)
    }

    @Test
    fun `anything but SET, COPY and sequence values in a data dump is refused`() {
        for (statement in listOf(
            "CREATE TABLE app.t ();",
            "CREATE SCHEMA app;",
            "CREATE INDEX ix ON app.t (id);",
            "COMMENT ON TABLE app.t IS 'c';",
            "CREATE VIEW app.v AS\nSELECT 1;",
        )) {
            val text = dump("$statement\n", "DATA")
            assertRefused(text, FormatReason.NOT_ALLOWED_FOR_CONTENT, lineOf(text, statement.take(10)), null, DumpContent.DATA)
        }
    }

    @Test
    fun `a SET other than the four of the writer is refused`() {
        for (statement in listOf(
            "SET search_path = public;",
            "SET client_encoding = 'LATIN1';",
            "SET standard_conforming_strings = off;",
            "SET check_function_bodies = true;",
            "SET statement_timeout = 0;",
            "SET search_path = '' , 'x';",
        )) {
            val text = dump("$statement\n")
            assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text, statement), statement.removeSuffix(";"))
        }
    }

    @Test
    fun `a name without a schema is refused`() {
        val text = dump("CREATE TABLE t (id int);\n")
        assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text, "CREATE TABLE t"))
    }

    @Test
    fun `statements that look like a shape but are not are refused`() {
        for (statement in listOf(
            "CREATE TEMPORARY TABLE app.t ();",
            "CREATE TABLE IF NOT EXISTS app.t ();",
            "CREATE EXTENSION citext;",
            "CREATE SCHEMA app AUTHORIZATION x;",
            "CREATE OR REPLACE VIEW app.v AS\nSELECT 1;",
            "CREATE FUNCTION app.f() RETURNS int AS \$\$ SELECT 1 \$\$ LANGUAGE sql;",
            "ALTER TABLE app.t DROP COLUMN x;",
            "ALTER TABLE app.t ADD CONSTRAINT c CHECK (true);",
            "ALTER TABLE app.t OWNER TO x;",
            "ALTER SEQUENCE app.s RESTART;",
            "COMMENT ON FUNCTION app.f() IS 'x';",
            "COPY app.t (id, ) FROM stdin;",
            "INSERT INTO app.t VALUES (1);",
            "GRANT ALL ON app.t TO x;",
            "DO \$\$ BEGIN END \$\$;",
        )) {
            val text = dump("CREATE TABLE app.t ();\n$statement\n")
            assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text, statement))
        }
    }

    @Test
    fun `a file without the header is refused`() {
        assertRefused("CREATE TABLE app.t ();\n", FormatReason.NOT_A_ROWCRANE_DUMP, 1)
        assertRefused("", FormatReason.NOT_A_ROWCRANE_DUMP, 1)
        assertRefused("-- some other comment\n-- engine: POSTGRESQL\n\nSELECT 1;\n", FormatReason.NOT_A_ROWCRANE_DUMP, 1)
        assertRefused("-- Rowcrane dump v1\n-- engine: POSTGRESQL\n\n", FormatReason.NOT_A_ROWCRANE_DUMP, 1)
    }

    @Test
    fun `a MySQL header is refused`() {
        assertRefused(header(engine = "MYSQL") + "\nSET NAMES utf8mb4;\n", FormatReason.WRONG_ENGINE, 1)
    }

    @Test
    fun `a COPY block without a terminator is refused with the line of the COPY`() {
        val text = dump("CREATE TABLE app.t ();\n\nCOPY app.t FROM stdin;\n1\n2\n")
        assertRefused(text, FormatReason.UNTERMINATED_COPY, lineOf(text, "COPY app.t"))
        val cut = dump("CREATE TABLE app.t ();\n\nCOPY app.t FROM stdin;\n1\n\\.")
        assertRefused(cut, FormatReason.UNTERMINATED_COPY, lineOf(cut, "COPY app.t"))
        val bare = dump("CREATE TABLE app.t ();\n\nCOPY app.t FROM stdin;")
        assertRefused(bare, FormatReason.UNTERMINATED_COPY, lineOf(bare, "COPY app.t"))
    }

    @Test
    fun `a file that ends inside a dollar quote, a quote, a comment or a statement is refused`() {
        val dollar = dump(sql("CREATE TABLE app.t ();\nCREATE VIEW app.v AS\nSELECT ¤x¤ ; \n"))
        assertRefused(dollar, FormatReason.UNTERMINATED_STATEMENT, lineOf(dollar, "CREATE VIEW"))
        val quote = dump("CREATE TABLE app.t ();\nCOMMENT ON TABLE app.t IS 'abc;\n")
        assertRefused(quote, FormatReason.UNTERMINATED_STATEMENT, lineOf(quote, "COMMENT ON"))
        val comment = dump("CREATE TABLE app.t ();\n/* open\n")
        assertRefused(comment, FormatReason.UNTERMINATED_STATEMENT, lineOf(comment, "/* open"))
        val noSemicolon = dump("CREATE TABLE app.t ()")
        assertRefused(noSemicolon, FormatReason.UNTERMINATED_STATEMENT, lineOf(noSemicolon, "CREATE TABLE"))
    }

    @Test
    fun `a file that is not gzip is refused`() {
        val path = dir.resolve("plain.sql")
        Files.writeString(path, dump("CREATE TABLE app.t ();\n"))
        val e = assertThrows(RestoreFormatException::class.java) { PostgresDumpReader.inventory(path) }
        assertEquals(FormatReason.NOT_GZIP, e.reason)
    }

    @Test
    fun `a gzip file that ends early is truncated, in the data and in the structure`() {
        val random = Random(7)
        val rows = StringBuilder()
        repeat(20_000) { rows.append(random.nextLong()).append('\t').append(random.nextLong()).append('\n') }
        for (text in listOf(dump("CREATE TABLE app.t ();\n\nCOPY app.t FROM stdin;\n$rows\\.\nCREATE INDEX ix ON app.t (id);\n"), dump(allShapes))) {
            val whole = gz(text)
            val bytes = Files.readAllBytes(whole)
            for (cut in listOf(bytes.size - 4, bytes.size - 20, bytes.size / 2)) {
                val path = dir.resolve("cut${counter++}.gz")
                Files.write(path, bytes.copyOf(cut))
                val e = assertThrows(RestoreFormatException::class.java) { PostgresDumpReader.inventory(path) }
                assertEquals(FormatReason.TRUNCATED, e.reason, "cut at $cut of ${bytes.size}")
            }
        }
    }

    // ---- reader: the boundary of what a statement may hold ----

    private fun assertUnsupported(statement: String, setup: String = "CREATE TABLE a.b ();\n") {
        val text = dump("$setup$statement\n")
        assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOf(text, statement))
    }

    @Test
    fun `a string after an escape string is refused, because the server reads it as more of the same string`() {
        assertUnsupported("COMMENT ON TABLE a.b IS E'x'\n'\\'' ; SELECT 1; --';")
        assertUnsupported("COMMENT ON TABLE a.b IS E'x'\n'\\'; SELECT 1; --';")
    }

    @Test
    fun `a semicolon token inside parentheses is refused`() {
        assertUnsupported("CREATE INDEX i ON a.b (x)) ( ; SELECT evil() ; );")
        assertUnsupported("CREATE VIEW a.v AS\nSELECT (1; 2);")
    }

    @Test
    fun `a SET must be one of the four writer lines word for word`() {
        for (statement in listOf(
            "SET search_path = ${'$'}${'$'}evil, public${'$'}${'$'};",
            "SET client_encoding = E'UTF8';",
            "SET client_encoding = B'1';",
            "SET client_encoding = X'55';",
            "SET client_encoding = U&'UTF8';",
            "SET search_path = U&'';",
            "SET  search_path = '';",
        )) assertUnsupported(statement)
    }

    @Test
    fun `a CREATE TABLE must be a column list and nothing after it`() {
        assertUnsupported("CREATE TABLE a.c AS SELECT * FROM prod.secrets;")
        assertUnsupported("CREATE TABLE a.c PARTITION OF prod.t DEFAULT;")
        assertUnsupported("CREATE TABLE a.c () INHERITS (prod.t);")
        assertUnsupported("CREATE TABLE a.c (id int) WITH (fillfactor = 70);")
        assertUnsupported("CREATE UNLOGGED TABLE a.c (id int) INHERITS (prod.t);")
    }

    @Test
    fun `an ALTER SEQUENCE OWNED BY names exactly one column`() {
        assertUnsupported("ALTER SEQUENCE prod.s OWNED BY NONE RESTART WITH 1;")
        assertUnsupported("ALTER SEQUENCE prod.s OWNED BY a.b.c RESTART WITH 1;")
        assertUnsupported("ALTER SEQUENCE prod.s OWNED BY a.b;")
    }

    @Test
    fun `a foreign key takes a column list and the writer's actions only`() {
        val head = "ALTER TABLE a.b\n    ADD CONSTRAINT f FOREIGN KEY (x) REFERENCES a.c"
        assertUnsupported("$head (x), ALTER COLUMN x TYPE text USING evil(x);")
        assertUnsupported("$head (x) NOT VALID;")
        assertUnsupported("$head (x) MATCH FULL;")
        assertUnsupported("$head;")
        assertUnsupported("$head ON DELETE CASCADE, DROP COLUMN y;")
        assertUnsupported("$head (x) ON DELETE evil;")
    }

    @Test
    fun `every action and deferral the writer emits is accepted on a foreign key`() {
        val head = "ALTER TABLE a.b\n    ADD CONSTRAINT f FOREIGN KEY (x, y) REFERENCES a.c (x, y)"
        val body = StringBuilder("CREATE TABLE a.b ();\nCREATE TABLE a.c ();\n")
        val tails = listOf(
            "", " ON UPDATE CASCADE ON DELETE SET NULL", " ON UPDATE RESTRICT ON DELETE SET DEFAULT",
            " ON UPDATE NO ACTION ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED",
            " NOT DEFERRABLE", " DEFERRABLE INITIALLY IMMEDIATE", " DEFERRABLE",
        )
        tails.forEach { body.append(head).append(it).append(";\n") }
        assertEquals(tails.size, PostgresDumpReader.inventory(gz(dump(body.toString()))).foreignKeys.size)
    }

    @Test
    fun `a CREATE SEQUENCE takes the writer's options only`() {
        assertUnsupported("CREATE SEQUENCE a.s OWNED BY prod.t.id;")
        assertUnsupported("CREATE SEQUENCE a.s START WITH 1 OWNED BY prod.t.id;")
        assertUnsupported("CREATE SEQUENCE a.s AS text;")
        assertUnsupported("CREATE SEQUENCE a.s START 1.5;")
        assertUnsupported("CREATE SEQUENCE a.s NO MINVALUE;")
    }

    @Test
    fun `every option the writer emits is accepted on a sequence and a table`() {
        val body = "CREATE SEQUENCE a.s1;\nCREATE SEQUENCE a.s2\n    AS smallint\n    INCREMENT BY -5\n    MINVALUE -100\n" +
            "    MAXVALUE 100\n    START WITH -3\n    CACHE 10\n    CYCLE;\nCREATE SEQUENCE a.s3 NO CYCLE;\n" +
            "CREATE UNLOGGED TABLE a.u (id bigint GENERATED ALWAYS AS IDENTITY, g int GENERATED ALWAYS AS ((id + 1)) STORED);\n" +
            "CREATE TABLE a.z ();\nALTER SEQUENCE a.s1 OWNED BY a.u.id;\n"
        val inventory = PostgresDumpReader.inventory(gz(dump(body)))
        assertEquals(3, inventory.sequences.size)
        assertEquals(2, inventory.tables.size)
    }

    // ---- reader: what a statement may name, the SET lines, the limits ----

    /** The line of the last occurrence of [needle]: the body of a [dump] comes after the SET lines it repeats. */
    private fun lineOfLast(text: String, needle: String): Long {
        val at = text.lastIndexOf(needle)
        assertTrue(at >= 0, "$needle is not in the text")
        return text.substring(0, at).count { it == '\n' } + 1L
    }

    private fun assertOutside(
        statement: String,
        setup: String = "CREATE TABLE a.b ();\n",
        content: String = "STRUCTURE_AND_DATA",
    ) {
        val text = dump("$setup$statement\n", content)
        assertRefused(text, FormatReason.REFERENCE_OUTSIDE_DUMP, lineOfLast(text, statement), null, DumpContent.valueOf(content))
    }

    @Test
    fun `a foreign key names a referencing table the dump created earlier`() {
        assertOutside("ALTER TABLE prod.secrets\n    ADD CONSTRAINT f FOREIGN KEY (x) REFERENCES a.b (x);")
        assertOutside("ALTER TABLE prod.secrets\n    ADD CONSTRAINT f FOREIGN KEY (x) REFERENCES a.b (x);", content = "STRUCTURE")
        // Created later is not created earlier.
        val later = dump("ALTER TABLE a.b\n    ADD CONSTRAINT f FOREIGN KEY (x) REFERENCES a.c (x);\nCREATE TABLE a.b ();\n")
        assertRefused(later, FormatReason.REFERENCE_OUTSIDE_DUMP, lineOfLast(later, "ALTER TABLE a.b"))
    }

    @Test
    fun `a foreign key towards a table the dump does not create is accepted and listed as outside`() {
        val text = dump(
            "CREATE TABLE a.b ();\nCREATE TABLE a.c ();\n" +
                "ALTER TABLE a.b\n    ADD CONSTRAINT inside FOREIGN KEY (x) REFERENCES a.c (x);\n" +
                "ALTER TABLE a.b\n    ADD CONSTRAINT outside FOREIGN KEY (x) REFERENCES prod.secrets (x);\n",
        )
        val path = gz(text)
        val inventory = PostgresDumpReader.inventory(path)
        val outside = ForeignKeyInfo("outside", TableRef("a", "b"), TableRef("prod", "secrets"))
        assertEquals(listOf(ForeignKeyInfo("inside", TableRef("a", "b"), TableRef("a", "c")), outside), inventory.foreignKeys)
        assertEquals(listOf(outside), inventory.outsideForeignKeys)
        assertEquals(2, readAll(path, inventory).statements.count { it.kind == StatementKind.ADD_FOREIGN_KEY })
    }

    @Test
    fun `a foreign key towards a table that is not schema-qualified is refused`() {
        val text = dump("CREATE TABLE a.b ();\nALTER TABLE a.b\n    ADD CONSTRAINT f FOREIGN KEY (x) REFERENCES secrets (x);\n")
        assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOfLast(text, "ALTER TABLE a.b"))
    }

    @Test
    fun `the inventory lists the indexes and the sequence values`() {
        val text = dump(allShapes)
        val inventory = PostgresDumpReader.inventory(gz(text))
        assertEquals(listOf(TableRef("app", "ix"), TableRef("app", "ux")), inventory.indexes)
        assertEquals(
            listOf(
                SequenceValueInfo(TableRef("app", "s"), null, lineOf(text, "SELECT pg_catalog.setval('\"app\".\"s\"'")),
                SequenceValueInfo(null, t, lineOf(text, "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence")),
            ),
            inventory.sequenceValues,
        )
        assertEquals(emptyList<ForeignKeyInfo>(), inventory.outsideForeignKeys)
    }

    @Test
    fun `an index names a table the dump created earlier`() {
        assertOutside("CREATE INDEX i ON prod.t (x);")
        assertOutside("CREATE UNIQUE INDEX i ON ONLY prod.t USING btree (x);")
        assertOutside("CREATE INDEX i ON a.v (x);", "CREATE TABLE a.b ();\nCREATE VIEW a.v AS\nSELECT 1;\n")
    }

    @Test
    fun `a sequence owner names a sequence and a table the dump created earlier`() {
        val setup = "CREATE TABLE a.b ();\nCREATE SEQUENCE a.s;\n"
        assertOutside("ALTER SEQUENCE prod.s OWNED BY a.b.id;", setup)
        assertOutside("ALTER SEQUENCE a.s OWNED BY prod.t.id;", setup)
        assertOutside("ALTER SEQUENCE a.b OWNED BY a.b.id;", setup)
        assertOutside("ALTER SEQUENCE a.s OWNED BY a.s.id;", setup)
    }

    @Test
    fun `a comment names an object of its kind that the dump created earlier`() {
        val setup = "CREATE TABLE a.b ();\nCREATE SEQUENCE a.s;\nCREATE VIEW a.v AS\nSELECT 1;\n"
        for (statement in listOf(
            "COMMENT ON SCHEMA prod IS 'x';",
            "COMMENT ON TABLE prod.t IS 'x';",
            "COMMENT ON COLUMN prod.t.c IS 'x';",
            "COMMENT ON SEQUENCE prod.s IS 'x';",
            "COMMENT ON VIEW prod.v IS 'x';",
            "COMMENT ON TABLE a.v IS 'x';",
            "COMMENT ON COLUMN a.s.c IS 'x';",
            "COMMENT ON SEQUENCE a.b IS 'x';",
            "COMMENT ON VIEW a.b IS 'x';",
        )) assertOutside(statement, setup)
        assertOutside("COMMENT ON SCHEMA prod IS 'x';", setup, "STRUCTURE")
    }

    @Test
    fun `a sequence value names a sequence or a table the dump created earlier`() {
        assertOutside("SELECT pg_catalog.setval('\"prod\".\"s\"', 1, false);")
        assertOutside("SELECT pg_catalog.setval('prod.s', 1, false);")
        assertOutside("SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('\"prod\".\"t\"', 'id'), 1, true);")
        assertOutside("SELECT pg_catalog.setval('\"a\".\"b\"', 1, false);")
        // A name that does not read as schema.name is not a writer shape.
        for (name in listOf("s", "a.b.c", "a . b", "\"a\".b ", "a\\\\.b")) {
            val text = dump("CREATE SEQUENCE a.s;\nSELECT pg_catalog.setval('$name', 1, false);\n")
            assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOfLast(text, "SELECT pg_catalog"))
        }
    }

    @Test
    fun `a sequence value is accepted for a sequence, an unquoted name and a table of the dump`() {
        val body = "CREATE SEQUENCE a.s;\nCREATE TABLE a.Mixed ();\nCREATE TABLE a.\"Quote\"\"d\" ();\n" +
            "SELECT pg_catalog.setval('a.S', 1, false);\nSELECT pg_catalog.setval('\"a\".\"s\"', 1, true);\n" +
            "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('a.MIXED', 'id'), 1, true);\n" +
            "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('\"a\".\"Quote\"\"d\"', 'id'), 1, true);\n"
        // `Mixed` folds to `mixed` in the statement and in the string, so both read as the same table.
        val path = gz(dump(body))
        val seen = readAll(path, PostgresDumpReader.inventory(path))
        assertEquals(4, seen.statements.count { it.kind == StatementKind.SET_SEQUENCE_VALUE })
        assertEquals(TableRef("a", "s"), seen.statements.first { it.kind == StatementKind.SET_SEQUENCE_VALUE }.sequence)
        assertEquals(TableRef("a", "Quote\"d"), seen.statements.last { it.kind == StatementKind.SET_SEQUENCE_VALUE }.ownerTable)
    }

    @Test
    fun `a sequence value accepts the escape string the writer emits for a name with a backslash`() {
        val sequence = TableRef("public", "a\\b")
        val table = TableRef("public", "t\\x")
        val literal = PostgresLiterals.quote(PostgresIdentifiers.qualified(sequence))
        val tableLiteral = PostgresLiterals.quote(PostgresIdentifiers.qualified(table))
        assertTrue(literal.startsWith("E'"), literal)
        val direct = "SELECT pg_catalog.setval($literal, 1, false);\n"
        val serial = "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence($tableLiteral, 'id'), 1, true);\n"
        val structure = "CREATE SEQUENCE public.\"a\\b\";\nCREATE TABLE public.\"t\\x\" ();\n"
        for (content in listOf("STRUCTURE_AND_DATA", "DATA")) {
            val prefix = if (content == "DATA") "" else structure
            val path = gz(dump(prefix + direct + serial, content))
            val seen = readAll(path, PostgresDumpReader.inventory(path))
            val values = seen.statements.filter { it.kind == StatementKind.SET_SEQUENCE_VALUE }
            assertEquals(sequence, values[0].sequence, content)
            assertEquals(table, values[1].ownerTable, content)
        }
        // An escape string with another backslash sequence is not a writer shape.
        assertUnsupported("SELECT pg_catalog.setval(E'\"a\".\"b\\'c\"', 1, false);", "CREATE SEQUENCE a.s;\n")
        assertUnsupported("SELECT pg_catalog.setval(E'\"a\".\"b\\nc\"', 1, false);", "CREATE SEQUENCE a.s;\n")
        // A plain string keeps its backslash as text, which is not an identifier the writer produces.
        assertUnsupported("SELECT pg_catalog.setval('\"a\".\"b\\c\"', 1, false);", "CREATE SEQUENCE a.s;\n")
    }

    @Test
    fun `the header block is capped at 16 MiB`() {
        val line = "-- data-order-cycle: " + "x".repeat(60 * 1024) + "\n"
        val extra = line.repeat(17 * 1024 / 60 + 1)
        assertTrue(extra.length > 17 * 1024 * 1024)
        val text = dump("CREATE TABLE a.b ();\n", extra = extra)
        assertRefused(text, FormatReason.STATEMENT_TOO_LARGE, 1)
        // Just under the cap is still a header.
        val under = dump("CREATE TABLE a.b ();\n", extra = line.repeat(10 * 1024 / 60))
        assertEquals(1, PostgresDumpReader.inventory(gz(under)).tables.size)
    }

    @Test
    fun `an object is created in a schema the dump created earlier or in public`() {
        val setup = "CREATE SCHEMA a;\n"
        for (statement in listOf(
            "CREATE SEQUENCE prod.s;",
            "CREATE TABLE prod.t ();",
            "CREATE UNLOGGED TABLE prod.t ();",
            "CREATE VIEW prod.v AS\nSELECT 1;",
            "CREATE EXTENSION IF NOT EXISTS e WITH SCHEMA prod;",
        )) assertOutside(statement, setup)
        // A schema created later does not count yet.
        val later = dump("CREATE SCHEMA a;\nCREATE TABLE b.t ();\nCREATE SCHEMA b;\n")
        assertRefused(later, FormatReason.REFERENCE_OUTSIDE_DUMP, lineOfLast(later, "CREATE TABLE b.t"))

        val body = "CREATE SCHEMA a;\nCREATE SEQUENCE public.s;\nCREATE TABLE public.t ();\nCREATE VIEW public.v AS\nSELECT 1;\n" +
            "CREATE EXTENSION IF NOT EXISTS e WITH SCHEMA public;\nCOMMENT ON SCHEMA public IS 'x';\n"
        val inventory = PostgresDumpReader.inventory(gz(dump(body)))
        assertEquals(listOf("a"), inventory.schemas)
        assertEquals(setOf("a", "public"), inventory.usedSchemas)
    }

    @Test
    fun `a CREATE TABLE body may not reference or copy a table outside the dump`() {
        assertOutside("CREATE TABLE public.t (x integer REFERENCES prod.secrets (id));")
        assertOutside("CREATE TABLE public.t (LIKE prod.secrets INCLUDING ALL);")
        assertOutside("CREATE UNLOGGED TABLE public.t (x integer, LIKE prod.secrets);")
        assertOutside("CREATE TABLE public.t (x integer, y integer CHECK (y > 0) REFERENCES prod.secrets (id));")
        assertOutside("CREATE TABLE public.t (x integer, CONSTRAINT f FOREIGN KEY (x) REFERENCES prod.secrets (id));")
    }

    @Test
    fun `a quoted references or like in a CREATE TABLE body is a plain name`() {
        val body = "CREATE TABLE public.t (\n    \"references\" integer,\n    \"like\" text,\n" +
            "    name text,\n    CONSTRAINT c CHECK (name ~~ 'a%' AND 'like' <> 'references')\n);\n"
        assertEquals(listOf(TableRef("public", "t")), PostgresDumpReader.inventory(gz(dump(body))).tables)
    }

    @Test
    fun `a qualified name in a CREATE TABLE body or an index tail names a schema of the dump, public or pg_catalog`() {
        assertOutside("CREATE TABLE a.t (x integer CHECK (prod.f(x)));")
        assertOutside("CREATE TABLE a.t (x integer, y integer GENERATED ALWAYS AS (prod.f(x)) STORED);")
        assertOutside("CREATE TABLE a.t (x prod.secrets);")
        assertOutside("CREATE TABLE a.t (x text COLLATE prod.c);")
        assertOutside("CREATE TABLE a.t (x text COLLATE \"prod\".\"c\");")
        assertOutside("CREATE INDEX i ON a.b USING gin (x prod.trgm_ops);")
        assertOutside("CREATE UNIQUE INDEX i ON ONLY a.b USING btree (x) WHERE (prod.f(x));")
        // A schema the dump creates later does not count yet.
        val later = dump("CREATE SCHEMA a;\nCREATE TABLE a.t (x b.ty);\nCREATE SCHEMA b;\n")
        assertRefused(later, FormatReason.REFERENCE_OUTSIDE_DUMP, lineOfLast(later, "CREATE TABLE a.t"))
        // Accepted: public, pg_catalog, a schema the dump created, a name inside a string or a comment, a quoted dot.
        val body = "CREATE SCHEMA a;\nCREATE SCHEMA ty;\nCREATE TABLE a.t (\n    v public.vector(3),\n    l text CHECK (pg_catalog.lower(l) <> 'prod.f'),\n" +
            "    k ty.kind, -- prod.c\n    /* prod.c */ \"prod.x\" integer,\n    n numeric(10, 2) DEFAULT 1.5\n);\n" +
            "CREATE INDEX i ON a.t USING btree (pg_catalog.lower(l), (n + 1.5)) WHERE (l <> 'prod.f'::text);\n"
        val inventory = PostgresDumpReader.inventory(gz(dump(body)))
        assertEquals(listOf(TableRef("a", "t")), inventory.tables)
    }

    @Test
    fun `a schema in front of an operator is a qualified name, and U-ampersand names are refused`() {
        assertOutside("CREATE TABLE a.u (x int, CONSTRAINT c CHECK (x OPERATOR(prod.+) 1 > 0));")
        assertOutside("CREATE TABLE a.u (x int, CONSTRAINT c CHECK (x OPERATOR( prod . + ) 1 > 0));")
        assertOutside("CREATE INDEX i ON a.b USING btree ((x OPERATOR(prod.+) 1));")
        assertOutside("CREATE INDEX i ON a.b USING btree (x) WHERE (x OPERATOR(prod.<) 5);")
        assertUnsupported("CREATE TABLE a.u (x int, CONSTRAINT c CHECK (U&\"prod\".f(x)));")
        assertUnsupported("CREATE TABLE a.u (x int, CONSTRAINT c CHECK (x OPERATOR(a.b.+) 1 > 0));")
        val body = "CREATE TABLE a.u (x int, CONSTRAINT c CHECK ((x OPERATOR(pg_catalog.+) 1) > 0), CONSTRAINT d CHECK (x OPERATOR(public.=) 1));\n"
        assertEquals(listOf(TableRef("a", "u")), PostgresDumpReader.inventory(gz(dump(body))).tables)
    }

    @Test
    fun `a name with three parts in a CREATE TABLE body or an index tail is refused`() {
        assertUnsupported("CREATE TABLE a.t (x a.b.c);")
        assertUnsupported("CREATE TABLE a.t (x integer CHECK (a.b.f(x)));")
        assertUnsupported("CREATE INDEX i ON a.b USING btree (x d.a.ops);")
    }

    @Test
    fun `the qualified names of a view query are not checked`() {
        val body = "CREATE VIEW a.v AS\nSELECT prod.f(1) AS x FROM prod.secrets;\n"
        assertEquals(listOf(TableRef("a", "v")), PostgresDumpReader.inventory(gz(dump(body))).views)
    }

    @Test
    fun `usedSchemas never holds pg_catalog`() {
        val body = "CREATE EXTENSION IF NOT EXISTS plpgsql WITH SCHEMA pg_catalog;\nCREATE TABLE a.t (x integer);\n"
        assertEquals(setOf("a", "app"), PostgresDumpReader.inventory(gz(dump(body))).usedSchemas)
    }

    @Test
    fun `a CREATE TABLE has nothing between its name and its body and nothing after it`() {
        for (statement in listOf(
            "CREATE TABLE a.t (x int)\nINHERITS (a.p);",
            "CREATE TABLE a.t (x int) PARTITION BY RANGE (x);",
            "CREATE TABLE a.t (x int) WITH (fillfactor = 70);",
            "CREATE TABLE a.t (x int) TABLESPACE pg_default;",
            "CREATE TABLE a.t OF a.ty;",
            "CREATE TABLE a.t PARTITION OF a.p FOR VALUES IN (1);",
            "CREATE UNLOGGED TABLE a.t (x int) INHERITS (a.p);",
        )) {
            val text = dump("CREATE SCHEMA a;\n$statement\n")
            assertRefused(text, FormatReason.UNSUPPORTED_STATEMENT, lineOfLast(text, statement.substringBefore('\n')))
        }
    }

    @Test
    fun `an extension may be installed in pg_catalog`() {
        val body = "CREATE EXTENSION IF NOT EXISTS adminpack WITH SCHEMA pg_catalog;\n"
        assertEquals(
            listOf(ExtensionDef("adminpack", "pg_catalog")),
            PostgresDumpReader.inventory(gz(dump(body))).extensions,
        )
    }

    @Test
    fun `a data dump may name sequences and tables it does not create`() {
        val body = "SELECT pg_catalog.setval('\"prod\".\"s\"', 1, false);\nCOPY prod.t FROM stdin;\n1\n\\.\n"
        assertEquals(1, PostgresDumpReader.inventory(gz(dump(body, "DATA"))).copies.size)
    }

    @Test
    fun `the four SET lines come right after the header, in order, each once`() {
        // A SET after a CREATE.
        val after = dump("CREATE TABLE a.b ();\nSET search_path = '';\n")
        assertRefused(after, FormatReason.UNSUPPORTED_STATEMENT, lineOfLast(after, "SET search_path"), "SET search_path = ''")
        // A SET after a COPY, in a data dump.
        val data = dump("COPY a.b FROM stdin;\n1\n\\.\nSET client_encoding = 'UTF8';\n", "DATA")
        assertRefused(data, FormatReason.UNSUPPORTED_STATEMENT, lineOfLast(data, "SET client_encoding"), null, DumpContent.DATA)
        // A first statement that is not the first SET line.
        val first = header(counts = countsOf("")) + "\nCREATE SCHEMA a;\n" + sets
        assertRefused(first, FormatReason.UNSUPPORTED_STATEMENT, lineOf(first, "CREATE SCHEMA a;"), "CREATE SCHEMA a")
        // Out of order, repeated, or missing.
        val lines = sets.trim().lines()
        val swapped = header(counts = countsOf("")) + "\n" + (listOf(lines[1], lines[0]) + lines.drop(2)).joinToString("\n") + "\n"
        assertRefused(swapped, FormatReason.UNSUPPORTED_STATEMENT, lineOf(swapped, lines[1]))
        val twice = header(counts = countsOf("")) + "\n" + (listOf(lines[0], lines[0]) + lines.drop(1)).joinToString("\n") + "\n"
        assertRefused(twice, FormatReason.UNSUPPORTED_STATEMENT, lineOf(twice, lines[0]) + 1)
        val skipped = header(counts = countsOf("")) + "\n" + (lines.take(1) + lines.drop(2)).joinToString("\n") + "\n"
        assertRefused(skipped, FormatReason.UNSUPPORTED_STATEMENT, lineOf(skipped, lines[2]))
        // The four in order, and nothing else, is a dump.
        assertEquals(4, PostgresDumpReader.inventory(gz(header(counts = countsOf("")) + "\n" + sets)).statements)
    }

    @Test
    fun `a string that starts where a number ends is refused`() {
        assertUnsupported("""COMMENT ON TABLE a.b IS 1E'\'' ; SELECT 1; --';""")
        assertUnsupported("""COMMENT ON TABLE a.b IS 1e'x';""")
        assertUnsupported("COMMENT ON TABLE a.b IS 12'x';")
        assertUnsupported("COMMENT ON TABLE a.b IS 1${'$'}${'$'}x${'$'}${'$'};")
        // With a blank between them they are two tokens in every version.
        val inventory = PostgresDumpReader.inventory(gz(dump("CREATE TABLE a.b ();\nCOMMENT ON TABLE a.b IS 1 'x';\n")))
        assertEquals(1, inventory.tables.size)
    }

    @Test
    fun `CONCURRENTLY is not an index name`() {
        assertUnsupported("CREATE INDEX CONCURRENTLY ON a.b (x);")
        assertUnsupported("CREATE UNIQUE INDEX concurrently ON a.b (x);")
        assertUnsupported("create index ConCurrently on only a.b (x);")
        // Quoted, it is a name like any other.
        val inventory = PostgresDumpReader.inventory(gz(dump("CREATE TABLE a.b ();\nCREATE INDEX \"concurrently\" ON a.b (x);\n")))
        assertEquals(1, inventory.tables.size)
    }

    @Test
    fun `an index table is the two-part name and nothing longer`() {
        assertUnsupported("CREATE INDEX i ON d.a.b (x);")
    }

    @Test
    fun `a comment names its object and then IS`() {
        assertUnsupported("COMMENT ON TABLE a.b.c IS 'x';")
        assertUnsupported("COMMENT ON TABLE b IS 'x';")
        assertUnsupported("COMMENT ON COLUMN a.b IS 'x';")
        assertUnsupported("COMMENT ON SCHEMA a.b IS 'x';")
        assertUnsupported("COMMENT ON COLUMN a.b.c.d IS 'x';")
    }

    @Test
    fun `a comment, a blank run or a statement over 16 MiB is refused with its line`() {
        val mebibytes17 = "x".repeat(17 * 1024 * 1024)
        val comment = dump("CREATE TABLE a.b ();\n-- $mebibytes17\nCOMMENT ON TABLE a.b IS 'x';\n")
        assertRefused(comment, FormatReason.STATEMENT_TOO_LARGE, lineOfLast(comment, "-- xxx"))
        val block = dump("CREATE TABLE a.b ();\n\n/* $mebibytes17 */\nCOMMENT ON TABLE a.b IS 'x';\n")
        assertRefused(block, FormatReason.STATEMENT_TOO_LARGE, lineOfLast(block, "/* xxx"))
        val literal = dump("CREATE TABLE a.b ();\nCOMMENT ON TABLE a.b IS '$mebibytes17';\n")
        assertRefused(literal, FormatReason.STATEMENT_TOO_LARGE, lineOfLast(literal, "COMMENT ON TABLE a.b IS 'xxx"))
        val blanks = dump("CREATE TABLE a.b ();\n" + " ".repeat(17 * 1024 * 1024) + "\nCOMMENT ON TABLE a.b IS 'x';\n")
        assertRefused(blanks, FormatReason.STATEMENT_TOO_LARGE, lineOfLast(blanks, "CREATE TABLE a.b ();") + 1)
    }

    @Test
    fun `a statement just under 16 MiB is accepted, and the data of a COPY block does not count`() {
        val under = "x".repeat(15 * 1024 * 1024)
        val ok = dump("CREATE TABLE a.b ();\nCOMMENT ON TABLE a.b IS '$under';\n")
        assertEquals(1, PostgresDumpReader.inventory(gz(ok)).tables.size)
        val lines = "y".repeat(1024) + "\n"
        val data = dump("CREATE TABLE a.b ();\n\nCOPY a.b FROM stdin;\n" + lines.repeat(20 * 1024) + "\\.\n")
        assertEquals(20L * 1024, PostgresDumpReader.inventory(gz(data)).copies.single().rows)
    }

    @Test
    fun `the header counts of a dump with structure equal the objects the file creates`() {
        val body = "CREATE SEQUENCE a.s;\nCREATE TABLE a.b ();\nCREATE VIEW a.v AS\nSELECT 1;\nCREATE EXTENSION IF NOT EXISTS e WITH SCHEMA a;\n"
        val wrong = listOf(
            countsOf(body, tables = 2),
            countsOf(body, tables = 0),
            countsOf(body, views = 2),
            countsOf(body, sequences = 0),
            countsOf(body, extensions = 2),
            "-- objects.tables: 1\n-- objects.views: 1\n-- objects.sequences: 1\n",
            "",
        )
        for (counts in wrong) {
            val text = dump("CREATE SCHEMA a;\n$body", counts = counts)
            assertRefused(text, FormatReason.TRUNCATED, text.count { it == '\n' }.toLong())
        }
        val whole = dump("CREATE SCHEMA a;\n$body")
        assertEquals(1, PostgresDumpReader.inventory(gz(whole)).tables.size)
        // The same holds for a structure-only dump, and a data dump has no structure to compare.
        val structure = dump("CREATE SCHEMA a;\n$body", "STRUCTURE", counts = countsOf(body, tables = 3))
        assertRefused(structure, FormatReason.TRUNCATED, structure.count { it == '\n' }.toLong(), null, DumpContent.STRUCTURE)
        val data = dump("COPY a.b FROM stdin;\n1\n\\.\n", "DATA", counts = "-- objects.tables: 9\n")
        assertEquals(1, PostgresDumpReader.inventory(gz(data)).copies.size)
    }

    // ---- reader: the file changes ----

    @Test
    fun `read refuses a file that changed size since the inventory`() {
        val path = gz(dump(allShapes))
        val inventory = PostgresDumpReader.inventory(path)
        GZIPOutputStream(Files.newOutputStream(path)).use { it.write((dump(allShapes) + "CREATE TABLE app.extra ();\n").toByteArray()) }
        val e = assertThrows(RestoreFormatException::class.java) {
            PostgresDumpReader.read(path, inventory, {}, { _, s -> s.readBytes() }, { _, _ -> })
        }
        assertEquals(FormatReason.FILE_CHANGED, e.reason)
    }

    @Test
    fun `read refuses a file that was touched since the inventory`() {
        val path = gz(dump(allShapes))
        val inventory = PostgresDumpReader.inventory(path)
        Files.setLastModifiedTime(path, FileTime.fromMillis(inventory.stamp.lastModifiedMillis + 5_000))
        val e = assertThrows(RestoreFormatException::class.java) {
            PostgresDumpReader.read(path, inventory, {}, { _, s -> s.readBytes() }, { _, _ -> })
        }
        assertEquals(FormatReason.FILE_CHANGED, e.reason)
    }

    @Test
    fun `read of an unchanged file visits every statement of the inventory`() {
        val path = gz(dump(allShapes))
        val inventory = PostgresDumpReader.inventory(path)
        assertEquals(FileStamp.of(path), inventory.stamp)
        val seen = readAll(path, inventory)
        assertEquals(inventory.statements, seen.statements.size + seen.copies.size)
    }
}
