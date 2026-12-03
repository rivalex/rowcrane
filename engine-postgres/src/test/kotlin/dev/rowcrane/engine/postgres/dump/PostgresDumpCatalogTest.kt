package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.dump.DumpUnsupportedException
import dev.rowcrane.engine.postgres.PostgresIntrospector
import dev.rowcrane.engine.postgres.PostgresServers
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.ALL
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.database
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.drop
import dev.rowcrane.engine.postgres.dump.PostgresDumpFidelityTest.Companion.dumpTo
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** The census and the sequence values of the dump. */
class PostgresDumpCatalogTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        /** The Step 1 probe fixture: a function, a trigger, an enum type, a materialized view and a policy. */
        private const val PROBE_FIXTURE = """
            CREATE SCHEMA cs;
            CREATE TABLE cs.t (id int PRIMARY KEY, v text);
            CREATE FUNCTION cs.f() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NEW; END';
            CREATE TRIGGER trg BEFORE INSERT ON cs.t FOR EACH ROW EXECUTE FUNCTION cs.f();
            CREATE TYPE cs.mood AS ENUM ('a', 'b');
            CREATE MATERIALIZED VIEW cs.mv AS SELECT id FROM cs.t;
            ALTER TABLE cs.t ENABLE ROW LEVEL SECURITY;
            CREATE POLICY pol ON cs.t USING (true);
        """

        private const val OTHER_KINDS = """
            CREATE SCHEMA ok;
            CREATE PROCEDURE ok.p() LANGUAGE sql AS 'SELECT 1';
            CREATE DOMAIN ok.posint AS int CHECK (VALUE > 0);
            CREATE TYPE ok.pair AS (a int, b int);
            CREATE TYPE ok.span AS RANGE (subtype = int);
            CREATE TABLE ok.parent (id int, d date) PARTITION BY RANGE (d);
            CREATE TABLE ok.part1 PARTITION OF ok.parent FOR VALUES FROM ('2026-01-01') TO ('2027-01-01');
            CREATE TABLE ok.base (id int);
            CREATE TABLE ok.child () INHERITS (ok.base);
            CREATE FOREIGN DATA WRAPPER w;
            CREATE SERVER srv FOREIGN DATA WRAPPER w;
            CREATE FOREIGN TABLE ok.ft (id int) SERVER srv;
            CREATE RULE r AS ON INSERT TO ok.base DO ALSO NOTHING;
            CREATE FUNCTION ok.on_ddl() RETURNS event_trigger LANGUAGE plpgsql AS 'BEGIN NULL; END';
            CREATE EVENT TRIGGER evt ON ddl_command_start EXECUTE FUNCTION ok.on_ddl();
        """
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `census lists the five objects of the probe fixture as kind schema name lines`(image: String) {
        val lines = PostgresServers.freshDatabaseFromScripts(image, PROBE_FIXTURE).use {
            PostgresDumpCatalog.census(it, PostgresIntrospector(it).introspect())
        }
        assertEquals(
            setOf(
                "function cs.f", "trigger cs.t.trg", "enum type cs.mood", "materialized view cs.mv", "policy cs.t.pol",
                // The table-level entries of TableDef.unsupported.
                "triggers cs.t", "row level security cs.t",
            ),
            lines.toSet(),
        )
        assertEquals(lines.size, lines.toSet().size)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `census is empty on the sections fixture, extension functions included`(image: String) {
        val lines = PostgresServers.freshDatabaseFromScripts(image, PostgresDumpSectionsTest.FIXTURE).use {
            PostgresDumpCatalog.census(it, PostgresIntrospector(it).introspect())
        }
        assertEquals(emptyList<String>(), lines)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `census lists the other unsupported kinds`(image: String) {
        val lines = PostgresServers.freshDatabaseFromScripts(image, OTHER_KINDS).use {
            PostgresDumpCatalog.census(it, PostgresIntrospector(it).introspect())
        }
        assertEquals(
            setOf(
                "procedure ok.p", "function ok.on_ddl", "domain ok.posint", "composite type ok.pair", "range type ok.span",
                "partitioned table ok.parent", "table partition ok.part1", "table inheritance ok.child",
                "foreign table ok.ft", "rule ok.base.r", "event trigger evt",
            ),
            lines.toSet(),
        )
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `census ignores objects outside the dumped schemas`(image: String) {
        val lines = PostgresServers.freshDatabaseFromScripts(image, PROBE_FIXTURE, "CREATE SCHEMA other; CREATE TABLE other.t (id int)").use {
            PostgresDumpCatalog.census(it, PostgresIntrospector(it).introspect(setOf("other")))
        }
        assertEquals(emptyList<String>(), lines)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `census lists a MATCH FULL foreign key and the dump of it stops with no file`(image: String, @TempDir dir: Path) {
        val fixture = """
            CREATE SCHEMA mf;
            CREATE TABLE mf.parent (a int, b int, PRIMARY KEY (a, b));
            CREATE TABLE mf.child (a int, b int, CONSTRAINT child_full FOREIGN KEY (a, b) REFERENCES mf.parent (a, b) MATCH FULL);
            CREATE TABLE mf.simple (a int, b int, CONSTRAINT simple_fk FOREIGN KEY (a, b) REFERENCES mf.parent (a, b));
        """
        val lines = PostgresServers.freshDatabaseFromScripts(image, fixture).use {
            PostgresDumpCatalog.census(it, PostgresIntrospector(it).introspect())
        }
        assertEquals(listOf("foreign key MATCH FULL mf.child.child_full"), lines)

        val source = database(image, fixture)
        try {
            val out = dir.resolve("d.gz")
            val e = assertThrows(DumpUnsupportedException::class.java) { dumpTo(image, source, ALL, out) }
            assertEquals(listOf("foreign key MATCH FULL mf.child.child_full"), e.found)
            assertFalse(Files.exists(out))
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `sequence values are read from the sequences and restore them`(image: String) {
        val source = """
            CREATE SCHEMA "Q";
            CREATE SEQUENCE "Q"."it's" START 10;
            CREATE SEQUENCE "Q".used START 1 INCREMENT 3;
            CREATE TABLE "Q".t (id bigint GENERATED ALWAYS AS IDENTITY, v text);
            SELECT nextval('"Q".used'), nextval('"Q".used'), nextval('"Q".used');
            INSERT INTO "Q".t (v) VALUES ('a'), ('b');
        """
        val (lines, identity) = PostgresServers.freshDatabaseFromScripts(image, source).use {
            val model = PostgresIntrospector(it).introspect()
            PostgresDumpCatalog.sequenceValues(it, model.schemas.single { it.name == "Q" }.sequences) to PostgresDumpCatalog.identityValues(it, model)
        }
        assertEquals(
            listOf(
                "SELECT pg_catalog.setval('\"Q\".\"it''s\"', 10, false);",
                "SELECT pg_catalog.setval('\"Q\".\"used\"', 7, true);",
            ),
            lines,
        )
        assertEquals(
            listOf("SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('\"Q\".\"t\"', 'id'), 2, true);"),
            identity,
        )
        // Applied on a twin with fresh sequences, the next values continue where the source stopped.
        val twin = """
            CREATE SCHEMA "Q";
            CREATE SEQUENCE "Q"."it's" START 10;
            CREATE SEQUENCE "Q".used START 1 INCREMENT 3;
            CREATE TABLE "Q".t (id bigint GENERATED ALWAYS AS IDENTITY, v text);
        """
        PostgresServers.freshDatabaseFromScripts(image, twin, *(lines + identity).toTypedArray()).use { session ->
            val next = ArrayList<String>()
            session.query(
                """SELECT nextval('"Q"."it''s"')::text, nextval('"Q".used')::text, (SELECT last_value::text FROM pg_sequences WHERE schemaname = 'Q' AND sequencename LIKE 't\_id\_seq')""",
                sink = dev.rowcrane.engine.core.RowSink { next.addAll(it.map { v -> v.toString() }) },
            )
            assertEquals(listOf("10", "10", "2"), next)
        }
    }
}
