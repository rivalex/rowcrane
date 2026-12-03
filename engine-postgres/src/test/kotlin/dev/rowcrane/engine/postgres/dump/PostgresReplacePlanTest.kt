package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.ReplaceForeignKey
import dev.rowcrane.engine.core.dump.ReplacePlan
import dev.rowcrane.engine.core.dump.ReplacedTable
import dev.rowcrane.engine.core.dump.RestoreBlocker
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.postgres.PostgresServers
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Instant
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The replace plan of the PostgreSQL restore against real servers, on every image: the replaced set, the created
 * tables, the foreign keys, and one fixture per blocker with the names it lists. The dumps are hand-written so that
 * each fixture holds exactly the object it is about; the target is built with plain SQL.
 */
class PostgresReplacePlanTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        private val SETS = "SET client_encoding = 'UTF8';\nSET standard_conforming_strings = on;\n" +
            "SET check_function_bodies = false;\nSET search_path = '';\n"

        private fun ref(name: String) = TableRef("public", name)

        /** The tables of the clean fixtures: `p` with an owned sequence and an index, `c` and `k` pointing at `p`. */
        private const val BASE_TARGET = """
            CREATE TABLE p (id serial PRIMARY KEY, n text);
            CREATE INDEX p_n_idx ON p (n);
            CREATE TABLE c (id int PRIMARY KEY, pid int CONSTRAINT c_pid_fkey REFERENCES p (id));
            CREATE TABLE k (id int PRIMARY KEY, pid int CONSTRAINT k_pid_fkey REFERENCES p (id));
            CREATE TABLE r (id int);
            INSERT INTO p (n) SELECT 'x' FROM generate_series(1, 3);
            ANALYZE p;
        """

        private const val BASE_STRUCTURE = """
CREATE SEQUENCE public.p_id_seq;
CREATE TABLE public.p (
    id integer NOT NULL,
    n text
);
CREATE TABLE public.c (
    id integer NOT NULL,
    pid integer
);
CREATE TABLE public.q (
    id integer
);
ALTER SEQUENCE public.p_id_seq OWNED BY public.p.id;
CREATE INDEX p_n_idx ON public.p USING btree (n);
ALTER TABLE public.c
    ADD CONSTRAINT c_pid_fkey FOREIGN KEY (pid) REFERENCES public.p (id);
"""
    }

    @TempDir
    lateinit var dir: Path

    private var counter = 0

    /** A hand-written dump: header with the counts of [body], the four SET lines, then [body]. */
    private fun hand(body: String, content: DumpContent = DumpContent.STRUCTURE_AND_DATA, ownersAndGrants: Boolean = false): PostgresDumpInventory {
        fun count(pattern: String) = Regex(pattern, RegexOption.MULTILINE).findAll(body).count()
        val header = DumpHeader(
            rowcraneVersion = "test",
            engine = Engine.POSTGRESQL,
            serverVersion = "18.0",
            database = "d",
            createdUtc = Instant.parse("2026-11-06T10:00:00Z"),
            content = content,
            ownersAndGrants = ownersAndGrants,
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

    /** A data-only dump whose `COPY` blocks and sequence statements are [body]. */
    private fun data(body: String) = hand(body, DumpContent.DATA)

    private fun <T> onTarget(image: String, sql: String, readOnly: Boolean = false, action: (Connection) -> T): T {
        val database = PostgresServers.emptyDatabase(image)
        try {
            return PostgresServers.connect(image, database).use { c ->
                c.createStatement().use { it.execute(sql) }
                if (readOnly) c.isReadOnly = true
                action(c)
            }
        } finally {
            DumpTestSupport.drop(image, database)
        }
    }

    private fun plan(image: String, targetSql: String, inventory: PostgresDumpInventory, readOnly: Boolean = false): ReplacePlan =
        onTarget(image, targetSql, readOnly) { PostgresRestore.replacePlan(it, inventory, exactCounts = true) }

    private fun blocker(kind: BlockerKind, vararg names: String) = RestoreBlocker(kind, names.toList())

    // ---- clean plans ----

    @ParameterizedTest
    @MethodSource("images")
    fun `a clean plan of a dump with structure lists the replaced and created tables and the foreign keys`(image: String) {
        val inventory = hand(BASE_STRUCTURE)
        val plan = plan(image, BASE_TARGET, inventory)
        assertEquals(emptyList<RestoreBlocker>(), plan.blockers)
        assertEquals(listOf(ReplacedTable(ref("p"), 3, true), ReplacedTable(ref("c"), 0, true)), plan.replaced)
        assertEquals(listOf(ref("q")), plan.created)
        // c -> p is between two replaced tables, so the dump brings it back; k -> p crosses to a kept table.
        assertEquals(
            listOf(
                ReplaceForeignKey("c_pid_fkey", ref("c"), ref("p"), false),
                ReplaceForeignKey("k_pid_fkey", ref("k"), ref("p"), true),
            ),
            plan.foreignKeys,
        )
        // A kept table that references a replaced one is a foreign key to save, not a dependent object.
        assertTrue(plan.blockers.none { it.kind == BlockerKind.DEPENDENT_OBJECTS })
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a clean plan of a data-only dump adds every foreign key again and creates nothing`(image: String) {
        val inventory = data(
            "COPY public.p (id, n) FROM stdin;\n1\ta\n\\.\n\nCOPY public.c (id, pid) FROM stdin;\n1\t1\n\\.\n\n" +
                "SELECT pg_catalog.setval('\"public\".\"p_id_seq\"', 1, true);\n" +
                "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('\"public\".\"p\"', 'id'), 1, true);\n",
        )
        val plan = plan(image, BASE_TARGET, inventory)
        assertEquals(emptyList<RestoreBlocker>(), plan.blockers)
        assertEquals(listOf(ReplacedTable(ref("p"), 3, true), ReplacedTable(ref("c"), 0, true)), plan.replaced)
        assertEquals(emptyList<TableRef>(), plan.created)
        assertEquals(
            listOf(
                ReplaceForeignKey("c_pid_fkey", ref("c"), ref("p"), true),
                ReplaceForeignKey("k_pid_fkey", ref("k"), ref("p"), true),
            ),
            plan.foreignKeys,
        )
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `precheck in replace mode returns the blockers of the plan`(image: String) {
        val inventory = hand("CREATE TABLE public.p (id integer);\nCREATE VIEW public.v AS\nSELECT 1 AS x;\n")
        val target = "CREATE TABLE p (id int); CREATE VIEW v AS SELECT 1 AS x;"
        onTarget(image, target) { c ->
            val expected = listOf(blocker(BlockerKind.NAME_TAKEN, "public.v"), blocker(BlockerKind.VIEW_EXISTS, "public.v"))
            assertEquals(expected, PostgresRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory))
            assertEquals(expected, PostgresRestore.replacePlan(c, inventory).blockers)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a connection with auto-commit off is refused before any query`(image: String) {
        val inventory = hand("CREATE TABLE public.p (id integer);\n")
        onTarget(image, "SELECT 1") { c ->
            c.autoCommit = false
            assertThrows(IllegalArgumentException::class.java) { PostgresRestore.replacePlan(c, inventory) }
            assertThrows(IllegalArgumentException::class.java) { PostgresRestore.precheck(c, RestoreMode.REPLACE_TABLES, inventory) }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table the server never analysed reports its exact rows`(image: String) {
        val inventory = hand(BASE_STRUCTURE)
        val plan = plan(image, "CREATE TABLE p (id int, n text); INSERT INTO p SELECT g, 'x' FROM generate_series(1, 7) g;", inventory)
        assertEquals(listOf(ReplacedTable(ref("p"), 7, true)), plan.replaced)
    }

    // ---- one fixture per blocker ----

    @ParameterizedTest
    @MethodSource("images")
    fun `a data-only dump names a table that the target lacks`(image: String) {
        val inventory = data("COPY public.p (id) FROM stdin;\n1\n\\.\n\nCOPY public.gone (id) FROM stdin;\n1\n\\.\n")
        val plan = plan(image, "CREATE TABLE p (id int);", inventory)
        assertEquals(listOf(blocker(BlockerKind.REPLACE_TABLE_MISSING, "public.gone")), plan.blockers)
        assertEquals(listOf(ReplacedTable(ref("p"), 0, true)), plan.replaced)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a view, a sequence and an index whose name a kept relation uses are NAME_TAKEN`(image: String) {
        val inventory = hand(
            """
CREATE SEQUENCE public.s_t;
CREATE SEQUENCE public.p_ok_seq;
CREATE TABLE public.p (
    id integer NOT NULL
);
CREATE VIEW public.v_t AS
SELECT 1 AS x;
ALTER SEQUENCE public.p_ok_seq OWNED BY public.p.id;
CREATE INDEX i_t ON public.p USING btree (id);
CREATE INDEX k_idx ON public.p USING btree (id);
CREATE INDEX p_ok_idx ON public.p USING btree (id);
""",
        )
        val target = """
            CREATE TABLE p (id serial);
            ALTER SEQUENCE p_id_seq RENAME TO p_ok_seq;
            CREATE INDEX p_ok_idx ON p (id);
            CREATE TABLE k (id int);
            CREATE INDEX s_t ON k (id);
            CREATE INDEX k_idx ON k (id);
            CREATE TABLE v_t (x int);
            CREATE SEQUENCE i_t;
        """
        // v_t is a table, s_t an index, i_t a sequence and k_idx an index of a kept table; the sequence and the index
        // that a replaced table owns go with it.
        assertEquals(
            listOf(blocker(BlockerKind.NAME_TAKEN, "public.v_t", "public.s_t", "public.i_t", "public.k_idx")),
            plan(image, target, inventory).blockers,
        )
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump view that exists in the target is VIEW_EXISTS`(image: String) {
        val inventory = hand("CREATE TABLE public.p (id integer);\nCREATE VIEW public.v AS\nSELECT 1 AS x;\nCREATE VIEW public.w AS\nSELECT 1 AS x;\n")
        val plan = plan(image, "CREATE TABLE p (id int); CREATE VIEW v AS SELECT 1 AS x;", inventory)
        assertEquals(listOf(blocker(BlockerKind.NAME_TAKEN, "public.v"), blocker(BlockerKind.VIEW_EXISTS, "public.v")), plan.blockers)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a dump sequence that exists and no replaced table owns is SEQUENCE_EXISTS`(image: String) {
        val inventory = hand(
            "CREATE SEQUENCE public.s;\nCREATE SEQUENCE public.s2;\nCREATE SEQUENCE public.p_own_seq;\nCREATE TABLE public.p (\n    id integer\n);\n" +
                "ALTER SEQUENCE public.p_own_seq OWNED BY public.p.id;\n",
        )
        val target = """
            CREATE TABLE p (id serial);
            ALTER SEQUENCE p_id_seq RENAME TO p_own_seq;
            CREATE SEQUENCE s;
            CREATE TABLE k (id serial);
            ALTER SEQUENCE k_id_seq RENAME TO s2;
        """
        assertEquals(
            listOf(
                blocker(BlockerKind.NAME_TAKEN, "public.s", "public.s2"),
                blocker(BlockerKind.SEQUENCE_EXISTS, "public.s", "public.s2"),
            ),
            plan(image, target, inventory).blockers,
        )
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `what depends on a replaced table apart from its own parts and its foreign keys is DEPENDENT_OBJECTS`(image: String) {
        val inventory = hand("CREATE TABLE public.p (\n    id integer\n);\n")
        val target = """
            CREATE TABLE p (id serial PRIMARY KEY, n text, CONSTRAINT p_n_check CHECK (n <> ''));
            CREATE INDEX p_n_idx ON p (n);
            CREATE TABLE k (id int PRIMARY KEY, pid int CONSTRAINT k_pid_fkey REFERENCES p (id));
            CREATE VIEW vp AS SELECT id FROM p;
            CREATE TABLE holder (x p);
            CREATE TABLE kd (id int DEFAULT nextval('p_id_seq'));
        """
        val blockers = plan(image, target, inventory).blockers
        assertEquals(1, blockers.size, blockers.toString())
        assertEquals(BlockerKind.DEPENDENT_OBJECTS, blockers[0].kind)
        // The view appears once (its rule has one row per column), sorted, and the saved foreign key is not here.
        assertEquals(
            listOf("column x of table holder", "default value for column id of table kd", "rule _RETURN on view vp"),
            blockers[0].names,
        )
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an object the dump census refuses is BACKUP_NOT_POSSIBLE only when something is replaced`(image: String) {
        val target = "CREATE TABLE p (id int); CREATE FUNCTION f() RETURNS int LANGUAGE sql AS 'SELECT 1';"
        val replacing = plan(image, target, hand("CREATE TABLE public.p (\n    id integer\n);\n"))
        assertEquals(listOf(blocker(BlockerKind.BACKUP_NOT_POSSIBLE, "function public.f")), replacing.blockers)
        // The dump only creates a table: nothing is backed up, so the census does not matter.
        val creating = plan(image, target, hand("CREATE TABLE public.fresh (\n    id integer\n);\n"))
        assertEquals(emptyList<RestoreBlocker>(), creating.blockers)
        assertEquals(emptyList<ReplacedTable>(), creating.replaced)
        assertEquals(listOf(ref("fresh")), creating.created)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an outside foreign key is restorable only towards a table that exists in the target and the dump does not create`(image: String) {
        val key = "ALTER TABLE public.c\n    ADD CONSTRAINT c_pid_fkey FOREIGN KEY (pid) REFERENCES public.p (id);\n"
        val table = "CREATE TABLE public.c (\n    id integer,\n    pid integer\n);\n"
        val target = "CREATE TABLE p (id int PRIMARY KEY); CREATE TABLE c (id int, pid int);"

        // The referenced table exists in the target and is kept: no blocker.
        val kept = hand(table + key)
        assertEquals(1, kept.outsideForeignKeys.size)
        assertEquals(emptyList<RestoreBlocker>(), plan(image, target, kept).blockers)

        // The referenced table is missing from the target.
        assertEquals(
            listOf(blocker(BlockerKind.OUTSIDE_FOREIGN_KEY, "public.c.c_pid_fkey -> public.p")),
            plan(image, "CREATE TABLE c (id int, pid int);", kept).blockers,
        )

        // The referenced table is created later in the file: the reader calls the key outside, the plan refuses it
        // although the table exists in the target.
        val later = hand(table + key + "CREATE TABLE public.p (\n    id integer\n);\n")
        assertEquals(listOf(ForeignKeyInfo("c_pid_fkey", ref("c"), ref("p"))), later.outsideForeignKeys)
        assertEquals(
            listOf(blocker(BlockerKind.OUTSIDE_FOREIGN_KEY, "public.c.c_pid_fkey -> public.p")),
            plan(image, target, later).blockers,
        )
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a setval in a data-only dump must name a sequence of a replaced table`(image: String) {
        val inventory = data(
            "COPY public.p (id) FROM stdin;\n1\n\\.\n\n" +
                "SELECT pg_catalog.setval('\"public\".\"p_id_seq\"', 1, true);\n" +
                "SELECT pg_catalog.setval('\"public\".\"shared_seq\"', 1, true);\n" +
                "SELECT pg_catalog.setval('\"public\".\"k_id_seq\"', 1, true);\n" +
                "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('\"public\".\"k\"', 'id'), 1, true);\n" +
                "SELECT pg_catalog.setval('\"public\".\"missing_seq\"', 1, true);\n" +
                "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('\"public\".\"p\"', 'id'), 1, true);\n",
        )
        val target = """
            CREATE SEQUENCE shared_seq;
            CREATE TABLE p (id serial PRIMARY KEY, extra int DEFAULT nextval('shared_seq'));
            CREATE TABLE k (id serial PRIMARY KEY);
        """
        // p_id_seq is owned by p and shared_seq is used by a default of p; the others belong to no replaced table.
        assertEquals(
            listOf(blocker(BlockerKind.SEQUENCE_OUTSIDE_RESTORE, "public.k_id_seq", "public.k", "public.missing_seq")),
            plan(image, target, inventory).blockers,
        )
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `an extension the dump installs that the target keeps in another schema is EXTENSION_IN_OTHER_SCHEMA`(image: String) {
        val inventory = hand("CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA public;\nCREATE TABLE public.p (\n    id integer\n);\n")
        val target = "CREATE SCHEMA ext; CREATE EXTENSION citext WITH SCHEMA ext; CREATE TABLE p (id int);"
        assertEquals(listOf(blocker(BlockerKind.EXTENSION_IN_OTHER_SCHEMA, "citext")), plan(image, target, inventory).blockers)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a read-only target is a blocker of the plan`(image: String) {
        val inventory = hand("CREATE TABLE public.p (\n    id integer\n);\n")
        val plan = plan(image, "CREATE TABLE p (id int);", inventory, readOnly = true)
        assertEquals(listOf(blocker(BlockerKind.TARGET_READ_ONLY)), plan.blockers)
    }

    // ---- several at once ----

    @ParameterizedTest
    @MethodSource("images")
    fun `all blockers are collected in one plan, in a fixed order`(image: String) {
        val inventory = hand(
            """
CREATE EXTENSION IF NOT EXISTS no_such_extension WITH SCHEMA public;
CREATE TABLE public.p (
    id integer
);
CREATE TABLE public.c (
    id integer,
    pid integer
);
CREATE VIEW public.v AS
SELECT 1 AS x;
CREATE VIEW public.v_t AS
SELECT 1 AS x;
CREATE SEQUENCE public.s;
ALTER TABLE public.c
    ADD CONSTRAINT c_out_fkey FOREIGN KEY (pid) REFERENCES public.gone (id);
""",
            ownersAndGrants = true,
        )
        val target = """
            CREATE TABLE p (id int PRIMARY KEY);
            CREATE TABLE c (id int, pid int);
            CREATE VIEW v AS SELECT 1 AS x;
            CREATE VIEW vp AS SELECT id FROM p;
            CREATE TABLE v_t (x int);
            CREATE SEQUENCE s;
            CREATE FUNCTION f() RETURNS int LANGUAGE sql AS 'SELECT 1';
        """
        val blockers = plan(image, target, inventory, readOnly = true).blockers
        assertEquals(
            listOf(
                blocker(BlockerKind.OWNERS_AND_GRANTS_NOT_SUPPORTED),
                blocker(BlockerKind.EXTENSION_UNAVAILABLE, "no_such_extension"),
                blocker(BlockerKind.TARGET_READ_ONLY),
                blocker(BlockerKind.NAME_TAKEN, "public.v", "public.v_t", "public.s"),
                blocker(BlockerKind.VIEW_EXISTS, "public.v"),
                blocker(BlockerKind.SEQUENCE_EXISTS, "public.s"),
                blocker(BlockerKind.DEPENDENT_OBJECTS, "rule _RETURN on view vp"),
                blocker(BlockerKind.BACKUP_NOT_POSSIBLE, "function public.f"),
                blocker(BlockerKind.OUTSIDE_FOREIGN_KEY, "public.c.c_out_fkey -> public.gone"),
            ),
            blockers,
        )
    }
}
