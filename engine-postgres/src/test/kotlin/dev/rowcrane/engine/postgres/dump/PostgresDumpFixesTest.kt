package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpUnsupportedException
import dev.rowcrane.engine.postgres.PostgresIntrospector
import dev.rowcrane.engine.postgres.PostgresServers
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.ALL
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.NEVER
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.checksums
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.counts
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.database
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.drop
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.exec
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.model
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.restore
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.restoreInto
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.scalar
import dev.rowcrane.engine.postgres.dump.DumpTestSupport.sequenceValues
import dev.rowcrane.engine.postgres.dump.PostgresDumpFidelityTest.Companion.dumpTo
import dev.rowcrane.engine.postgres.dump.PostgresDumpFidelityTest.Companion.gunzip
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.stream.Stream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** Data order, partial dumps, extension members, the census, the session pins and the comment lines of the dump. */
class PostgresDumpFixesTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        /** Text a hostile server could put in a name: a newline, then a psql meta-command, then a newline. */
        private const val EVIL = "\n\\! touch /tmp/pwned\n"

        private const val EXTENSION = "rowcrane_ext"

        private fun installExtension(image: String) = PostgresServers.installExtension(
            image,
            EXTENSION,
            "comment = 'rowcrane test extension'\ndefault_version = '1.0'\nrelocatable = true\n",
            """
            CREATE TABLE ext_items (id serial PRIMARY KEY, label text);
            INSERT INTO ext_items (label) VALUES ('from the extension');
            CREATE VIEW ext_view AS SELECT * FROM ext_items;
            CREATE FUNCTION ext_fn() RETURNS int LANGUAGE sql AS 'SELECT 1';
            CREATE TYPE ext_mood AS ENUM ('x');
            """.trimIndent(),
        )

        private const val CENSUS_BASE = "CREATE SCHEMA app; CREATE TABLE app.t (id int PRIMARY KEY, a int, b int);"

        /** One fixture per census entry added to refuse what a dump would lose: image, sql, expected census line. */
        @JvmStatic
        fun censusCases(): Stream<Arguments> {
            val cases = listOf(
                "CREATE STATISTICS app.s1 ON a, b FROM app.t" to "extended statistics app.s1",
                "CREATE PUBLICATION pub1 FOR TABLE app.t" to "publication pub1",
                "CREATE COLLATION app.c1 (LC_COLLATE = 'C', LC_CTYPE = 'C')" to "collation app.c1",
                "CREATE TEXT SEARCH CONFIGURATION app.cfg (COPY = pg_catalog.simple)" to "text search configuration app.cfg",
                "CREATE TEXT SEARCH DICTIONARY app.dict (TEMPLATE = pg_catalog.simple)" to "text search dictionary app.dict",
                "CREATE CAST (text AS integer) WITH INOUT" to "cast text AS integer",
                "ALTER TABLE app.t SET (fillfactor = 70)" to "storage parameters app.t",
                "COMMENT ON INDEX app.t_pkey IS 'about the index'" to "index comment app.t_pkey",
                "COMMENT ON CONSTRAINT t_pkey ON app.t IS 'about the key'" to "constraint comment app.t.t_pkey",
                "ALTER TABLE app.t ALTER COLUMN a SET STATISTICS 500" to "statistics target app.t.a",
            )
            return PostgresServers.images.flatMap { image -> cases.map { (sql, line) -> Arguments.of(image, sql, line) } }.stream()
        }
    }

    private fun tableNames(model: dev.rowcrane.engine.core.model.SchemaModel): List<String> =
        model.schemas.flatMap { s -> s.tables.map { "\"${s.name}\".\"${it.name}\"" } }

    private fun headerOf(text: String): DumpHeader? = DumpHeader.parse(text.lines())

    @ParameterizedTest
    @MethodSource("images")
    fun `data dump restores into a database with the full structure, a child sorting before its parent`(
        image: String,
        @TempDir dir: Path,
    ) {
        val source = database(
            image,
            """
            CREATE SCHEMA app;
            CREATE TABLE app.z_parent (id serial PRIMARY KEY, v text);
            CREATE TABLE app.a_child (id serial PRIMARY KEY, parent_id int NOT NULL REFERENCES app.z_parent (id), v text);
            CREATE TABLE app.m_grand (id serial PRIMARY KEY, child_id int REFERENCES app.a_child (id));
            INSERT INTO app.z_parent (v) SELECT 'p' || g FROM generate_series(1, 50) g;
            INSERT INTO app.a_child (parent_id, v) SELECT 1 + (g % 50), 'c' || g FROM generate_series(1, 100) g;
            INSERT INTO app.m_grand (child_id) SELECT 1 + (g % 100) FROM generate_series(1, 150) g;
            """,
        )
        var target: String? = null
        try {
            dumpTo(image, source, DumpOptions(DumpContent.STRUCTURE, null, emptySet()), dir.resolve("s.gz"))
            dumpTo(image, source, DumpOptions(DumpContent.DATA, null, emptySet()), dir.resolve("d.gz"))
            val data = gunzip(dir.resolve("d.gz"))
            val parent = data.indexOf("COPY \"app\".\"z_parent\"")
            val child = data.indexOf("COPY \"app\".\"a_child\"")
            val grand = data.indexOf("COPY \"app\".\"m_grand\"")
            assertTrue(parent in 0 until child && child < grand, "parents before children: $parent, $child, $grand")

            // The full structure, post-data included, then only the rows.
            target = restore(image, gunzip(dir.resolve("s.gz")))
            restoreInto(image, target, data)
            val tables = tableNames(model(image, source))
            assertEquals(3, tables.size)
            assertEquals(checksums(image, source, tables), checksums(image, target, tables))
            assertEquals(counts(image, source, tables), counts(image, target, tables))
            assertEquals(listOf("100", "150", "50"), tables.map { counts(image, target, tables).getValue(it) })
            assertEquals(sequenceValues(image, source), sequenceValues(image, target))
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a foreign key cycle and a self reference are listed in the header and keep the model order`(
        image: String,
        @TempDir dir: Path,
    ) {
        val source = database(
            image,
            """
            CREATE SCHEMA app;
            CREATE TABLE app.z_parent (id int PRIMARY KEY);
            CREATE TABLE app.a_child (id int PRIMARY KEY, parent_id int REFERENCES app.z_parent (id));
            CREATE TABLE app.cyc_a (id int PRIMARY KEY, b_id int);
            CREATE TABLE app.cyc_b (id int PRIMARY KEY, a_id int REFERENCES app.cyc_a (id));
            ALTER TABLE app.cyc_a ADD FOREIGN KEY (b_id) REFERENCES app.cyc_b (id);
            CREATE TABLE app.tree (id int PRIMARY KEY, parent int REFERENCES app.tree (id));
            INSERT INTO app.z_parent VALUES (1);
            INSERT INTO app.a_child VALUES (1, 1);
            INSERT INTO app.cyc_a VALUES (1, NULL);
            INSERT INTO app.cyc_b VALUES (1, 1);
            UPDATE app.cyc_a SET b_id = 1;
            INSERT INTO app.tree VALUES (1, NULL), (2, 1);
            """,
        )
        var target: String? = null
        try {
            val out = dir.resolve("d.gz")
            dumpTo(image, source, ALL, out)
            val text = gunzip(out)
            val cycle = text.lines().filter { it.startsWith("-- data-order-cycle: ") }.map { it.removePrefix("-- data-order-cycle: ") }
            assertEquals(listOf("app.cyc_a", "app.cyc_b", "app.tree"), cycle)
            assertNotNull(headerOf(text))
            assertTrue(text.indexOf("COPY \"app\".\"z_parent\"") < text.indexOf("COPY \"app\".\"a_child\""))
            assertTrue(text.indexOf("COPY \"app\".\"cyc_a\"") < text.indexOf("COPY \"app\".\"cyc_b\""))

            target = restore(image, text)
            val tables = tableNames(model(image, source))
            assertEquals(checksums(image, source, tables), checksums(image, target, tables))
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a partial dump keeps the sequences the defaults of its tables use, in any schema`(image: String, @TempDir dir: Path) {
        val source = database(
            image,
            """
            CREATE SCHEMA a;
            CREATE SCHEMA "B s";
            CREATE SEQUENCE "B s"."Seq 1" START 100;
            CREATE TABLE a.owner_tbl (id serial PRIMARY KEY);
            CREATE TABLE a.t (id int DEFAULT nextval('"B s"."Seq 1"'), v text);
            CREATE TABLE a.t2 (id int DEFAULT nextval('a.owner_tbl_id_seq'), v text);
            CREATE TABLE a.other (id serial);
            INSERT INTO a.t (v) VALUES ('x'), ('y');
            INSERT INTO a.t2 (v) VALUES ('q');
            INSERT INTO a.owner_tbl DEFAULT VALUES;
            """,
        )
        var target: String? = null
        try {
            val selection = setOf(TableRef("a", "t"), TableRef("a", "t2"))
            val out = dir.resolve("d.gz")
            dumpTo(image, source, DumpOptions(DumpContent.STRUCTURE_AND_DATA, selection, emptySet()), out)
            target = restore(image, gunzip(out))

            val restored = model(image, target)
            assertEquals(setOf("a.t", "a.t2"), restored.schemas.flatMap { s -> s.tables.map { "${s.name}.${it.name}" } }.toSet())
            assertEquals(
                setOf("B s.Seq 1", "a.owner_tbl_id_seq"),
                restored.schemas.flatMap { s -> s.sequences.map { "${s.name}.${it.name}" } }.toSet(),
            )
            val tables = listOf("a.t", "a.t2")
            assertEquals(checksums(image, source, tables), checksums(image, target, tables))
            val sourceValues = sequenceValues(image, source)
            val targetValues = sequenceValues(image, target)
            assertEquals(sourceValues["B s.Seq 1"], targetValues["B s.Seq 1"])
            assertEquals(sourceValues["a.owner_tbl_id_seq"], targetValues["a.owner_tbl_id_seq"])
            PostgresServers.connect(image, target).use {
                assertEquals("102", scalar(it, "INSERT INTO a.t (v) VALUES ('z') RETURNING id"))
            }
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a citext fixture dumps without its extension functions and restores`(image: String, @TempDir dir: Path) {
        val source = database(
            image,
            """
            CREATE EXTENSION citext;
            CREATE TABLE people (id serial PRIMARY KEY, email citext NOT NULL);
            INSERT INTO people (email) VALUES ('A@Example.com'), ('b@example.com');
            """,
        )
        var target: String? = null
        try {
            val out = dir.resolve("d.gz")
            dumpTo(image, source, ALL, out)
            val text = gunzip(out)
            assertTrue("CREATE EXTENSION IF NOT EXISTS citext" in text)
            assertFalse("CREATE FUNCTION" in text)
            target = restore(image, text)
            assertEquals(model(image, source), model(image, target))
            assertEquals(checksums(image, source, listOf("public.people")), checksums(image, target, listOf("public.people")))
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `relations, sequences, types and functions of an extension are not dumped and the dump restores`(
        image: String,
        @TempDir dir: Path,
    ) {
        installExtension(image)
        val source = database(
            image,
            """
            CREATE EXTENSION $EXTENSION;
            CREATE TABLE public.mine (id int PRIMARY KEY, item_id int REFERENCES public.ext_items (id));
            INSERT INTO public.mine VALUES (1, 1), (2, 1);
            """,
        )
        var target: String? = null
        try {
            PostgresServers.session(image, source).use { session ->
                val raw = PostgresIntrospector(session).introspect()
                // The introspector sees the extension's objects; the dumped model does not.
                assertTrue(raw.schemas.flatMap { it.tables }.any { it.name == "ext_items" })
                assertTrue(raw.schemas.flatMap { it.views }.any { it.name == "ext_view" })
                assertTrue(raw.schemas.flatMap { it.sequences }.any { it.name == "ext_items_id_seq" })
                val dumped = PostgresDumpCatalog.withoutExtensionMembers(session, raw)
                assertEquals(listOf("mine"), dumped.schemas.flatMap { it.tables }.map { it.name })
                assertEquals(emptyList<String>(), dumped.schemas.flatMap { it.views }.map { it.name })
                assertEquals(emptyList<String>(), dumped.schemas.flatMap { it.sequences }.map { it.name })
                assertEquals(emptyList<String>(), PostgresDumpCatalog.census(session, dumped))
            }
            val out = dir.resolve("d.gz")
            dumpTo(image, source, ALL, out)
            val text = gunzip(out)
            assertTrue("CREATE EXTENSION IF NOT EXISTS $EXTENSION" in text)
            assertFalse("CREATE TABLE public.ext_items" in text, text)
            assertFalse("COPY \"public\".\"ext_items\"" in text, text)
            assertFalse("CREATE VIEW public.ext_view" in text, text)
            assertFalse("SEQUENCE public.ext_items_id_seq" in text, text)

            target = restore(image, text)
            assertEquals(checksums(image, source, listOf("public.mine")), checksums(image, target, listOf("public.mine")))
            assertEquals(mapOf("public.ext_items" to "1"), counts(image, target, listOf("public.ext_items")))
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("censusCases")
    fun `the census stops the dump for an object the dump would lose, and no file is written`(
        image: String,
        sql: String,
        line: String,
        @TempDir dir: Path,
    ) {
        val source = database(image, "$CENSUS_BASE $sql;")
        try {
            val out = dir.resolve("d.gz")
            val e = assertThrows(DumpUnsupportedException::class.java) { dumpTo(image, source, ALL, out) }
            assertEquals(listOf(line), e.found)
            assertFalse(Files.exists(out))
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a statistics target reset to the default is not refused`(image: String, @TempDir dir: Path) {
        val source = database(
            image,
            "$CENSUS_BASE ALTER TABLE app.t ALTER COLUMN a SET STATISTICS 500; ALTER TABLE app.t ALTER COLUMN a SET STATISTICS -1;",
        )
        try {
            val out = dir.resolve("d.gz")
            dumpTo(image, source, ALL, out)
            assertTrue(Files.exists(out))
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a database with IntervalStyle sql_standard dumps intervals that restore equal`(image: String, @TempDir dir: Path) {
        val source = PostgresServers.emptyDatabase(image)
        var target: String? = null
        try {
            exec(image, source, "CREATE TABLE iv (id int PRIMARY KEY, i interval)")
            exec(
                image,
                source,
                """
                INSERT INTO iv VALUES
                  (1, '1 year 2 mons -3 days 04:05:06.789'), (2, '-1 day +02:03:04'), (3, '00:00:00'),
                  (4, '-5 mons'), (5, '1 day -02:00:00'), (6, '-1 year -2 mons +3 days -04:05:06'), (7, NULL),
                  (8, '-4 days -00:00:07.5'), (9, '-4 days -01:06:40')
                """,
            )
            PostgresServers.rawConnection(image).use {
                it.createStatement().use { st -> st.execute("ALTER DATABASE $source SET IntervalStyle = 'sql_standard'") }
            }
            PostgresServers.connect(image, source).use { assertEquals("sql_standard", scalar(it, "SHOW IntervalStyle")) }

            val out = dir.resolve("d.gz")
            dumpTo(image, source, ALL, out)
            target = restore(image, gunzip(out))

            fun intervals(database: String): String? = PostgresServers.connect(image, database).use {
                it.createStatement().use { st -> st.execute("SET IntervalStyle = 'iso_8601'") }
                scalar(it, "SELECT string_agg(coalesce(i::text, 'null'), '|' ORDER BY id) FROM iv")
            }
            assertEquals(intervals(source), intervals(target))
        } finally {
            drop(image, source, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `names with a newline and a psql meta-command cannot leave a comment line`(image: String, @TempDir dir: Path) {
        val evilTable = "\"t${EVIL}t\""
        val evilKey = "\"fk${EVIL}fk\""
        val source = database(
            image,
            """
            CREATE TABLE $evilTable (id int PRIMARY KEY, parent int);
            ALTER TABLE $evilTable ADD CONSTRAINT $evilKey FOREIGN KEY (parent) REFERENCES $evilTable (id);
            CREATE TABLE child (id int PRIMARY KEY, parent int);
            ALTER TABLE child ADD CONSTRAINT $evilKey FOREIGN KEY (parent) REFERENCES $evilTable (id);
            INSERT INTO $evilTable VALUES (1, NULL), (2, 1);
            INSERT INTO child VALUES (1, 1);
            """,
        )
        var full: String? = null
        var partial: String? = null
        try {
            // Positive control: a meta-command in a plain file does run in this container, so the checks below can fail.
            val (probeExit, probeOutput) = PostgresServers.runPsqlFileOn(image, source, "-- x\n\\! touch /tmp/pwned_probe\n".toByteArray())
            assertEquals(0, probeExit, probeOutput)
            assertTrue(PostgresServers.pathExists(image, "/tmp/pwned_probe"))
            assertFalse(PostgresServers.pathExists(image, "/tmp/pwned"))

            val fullOut = dir.resolve("full.gz")
            dumpTo(image, source, ALL, fullOut)
            val fullText = gunzip(fullOut)
            val cycleLine = fullText.lines().single { it.startsWith("-- data-order-cycle: ") }
            assertEquals("-- data-order-cycle: public.t?\\! touch /tmp/pwned?t", cycleLine)
            assertNotNull(headerOf(fullText))
            full = restore(image, fullText)
            assertFalse(PostgresServers.pathExists(image, "/tmp/pwned"))

            val partialOut = dir.resolve("partial.gz")
            dumpTo(image, source, DumpOptions(DumpContent.STRUCTURE_AND_DATA, setOf(TableRef("public", "child")), emptySet()), partialOut)
            val partialText = gunzip(partialOut)
            assertEquals(
                "-- dropped-foreign-key: fk?\\! touch /tmp/pwned?fk",
                partialText.lines().single { it.startsWith("-- dropped-foreign-key: ") },
            )
            assertNotNull(headerOf(partialText))
            partial = restore(image, partialText)
            assertFalse(PostgresServers.pathExists(image, "/tmp/pwned"))
        } finally {
            drop(image, source, full, partial)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the producer is written as rowcrane-version, one line even with a line break`(image: String, @TempDir dir: Path) {
        val source = database(image, "CREATE TABLE s (id int)")
        try {
            val out = dir.resolve("d.gz")
            dumpTo(image, source, ALL, out, producer = "9.8.7-rc1")
            assertEquals("9.8.7-rc1", headerOf(gunzip(out))!!.rowcraneVersion)

            val second = dir.resolve("e.gz")
            dumpTo(image, source, ALL, second, producer = "1.0\n\\! touch /tmp/pwned")
            assertEquals("1.0?\\! touch /tmp/pwned", headerOf(gunzip(second))!!.rowcraneVersion)
        } finally {
            drop(image, source)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `the dumping session pins the settings of the dump while it runs`(image: String, @TempDir dir: Path) {
        val source = database(image, "CREATE TABLE s (id int); INSERT INTO s VALUES (1)")
        try {
            val seen = LinkedHashMap<String, String?>()
            PostgresServers.connect(image, source).use { c ->
                c.createStatement().use {
                    it.execute(
                        "SET statement_timeout = '45s'; SET lock_timeout = '7s'; SET idle_in_transaction_session_timeout = '90s'; " +
                            "SET DateStyle = 'ISO, DMY'; SET IntervalStyle = 'sql_standard'; SET extra_float_digits = 0",
                    )
                }
                val progress = object : DumpTestSupport.NoProgress() {
                    override fun table(name: String, index: Int, total: Int) {
                        for (setting in listOf(
                            "DateStyle", "IntervalStyle", "statement_timeout", "lock_timeout",
                            "idle_in_transaction_session_timeout", "extra_float_digits", "search_path",
                        )) {
                            seen[setting] = scalar(c, "SELECT current_setting('$setting')")
                        }
                    }
                }
                PostgresDump.dump(c, source, ALL, dir.resolve("d.gz"), progress, NEVER, Clock.systemUTC(), "test")
            }
            assertEquals(
                mapOf(
                    "DateStyle" to "ISO, DMY", "IntervalStyle" to "postgres", "statement_timeout" to "0", "lock_timeout" to "0",
                    "idle_in_transaction_session_timeout" to "0", "extra_float_digits" to "3", "search_path" to "",
                ),
                seen,
            )
        } finally {
            drop(image, source)
        }
    }
}
