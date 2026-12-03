package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.postgres.PostgresServers
import java.io.ByteArrayOutputStream
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.postgresql.PGConnection
import org.postgresql.copy.CopyManager
import org.postgresql.core.BaseConnection

/**
 * Probes that pin PostgreSQL facts the dump relies on: explicit column list COPY round trip, query
 * cancellation, `psql` restore of `COPY ... FROM stdin` blocks, and the object census.
 */
class PostgresDumpProbeTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images.filter { it == "postgres:14-alpine" || it == "postgres:18-alpine" }

        /** Columns of the source table that are not generated. */
        const val COLUMNS = "id, a, j, jb, b, tags, n, ts"
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.scalar(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    private fun Connection.checksum(table: String): String? =
        scalar("SELECT md5(string_agg(t::text, '|' ORDER BY t::text)) FROM $table t")

    private fun Connection.copyManager() = CopyManager(unwrap(BaseConnection::class.java))

    private fun createSource(c: Connection, name: String) {
        c.exec("DROP TABLE IF EXISTS $name")
        c.exec(
            """
            CREATE TABLE $name (
              id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
              a int,
              g int GENERATED ALWAYS AS (a * 2) STORED,
              j json, jb jsonb, b bytea, tags text[], n numeric(12,4), ts timestamptz
            )
            """.trimIndent(),
        )
        c.exec(
            """
            INSERT INTO $name (a, j, jb, b, tags, n, ts) VALUES
              (1, '{"k": [1, 2]}', '{"k": {"z": 1}}', '\xdeadbeef', ARRAY['x', 'y,z', NULL, 'a"b'], 12345678.1234, '2026-11-04 10:00:00+01'),
              (NULL, NULL, NULL, NULL, NULL, NULL, NULL),
              (7, '[]', 'null', '\x', '{}', -0.0001, '1999-12-31 23:59:59.123456+00')
            """.trimIndent(),
        )
    }

    private fun roundTrip(c: Connection, sourceList: String, targetList: String) {
        createSource(c, "dp_src")
        c.exec("DROP TABLE IF EXISTS dp_twin")
        c.exec("CREATE TABLE dp_twin (LIKE dp_src INCLUDING GENERATED INCLUDING IDENTITY)")
        val out = ByteArrayOutputStream()
        c.copyManager().copyOut("COPY dp_src$sourceList TO STDOUT", out)
        c.copyManager().copyIn("COPY dp_twin$targetList FROM STDIN", out.toByteArray().inputStream())
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `explicit column list copy restores identity and generated columns exactly`(image: String) {
        PostgresServers.rawConnection(image).use { c ->
            roundTrip(c, " ($COLUMNS)", " ($COLUMNS)")
            assertEquals("3", c.scalar("SELECT count(*) FROM dp_twin"))
            assertEquals(c.checksum("dp_src"), c.checksum("dp_twin"))
            assertEquals("14", c.scalar("SELECT g FROM dp_twin WHERE a = 7"))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `copy with the generated column in the list is refused`(image: String) {
        PostgresServers.rawConnection(image).use { c ->
            // Sensitivity of the probe above: the list must hold the non-generated columns only.
            // The refusal is pinned on the COPY ... TO side (where the exception comes from);
            // roundTrip never reaches copyIn, so nothing is claimed about COPY ... FROM.
            val e = assertThrows(SQLException::class.java) {
                roundTrip(c, " ($COLUMNS, g)", " ($COLUMNS, g)")
            }
            assertTrue(e.message!!.contains("Generated columns cannot be used in COPY"), e.message)
            assertEquals("42P10", e.sqlState, e.message)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `cancel query ends a running copy out with 57014`(image: String) {
        val database = DumpTestSupport.database(image, "CREATE TABLE public.dp_small AS SELECT g AS id FROM generate_series(1, 10) g")
        try {
            PostgresServers.connect(image, database).use { c ->
                val pg = c.unwrap(PGConnection::class.java)
                // The blocker locks the table, waits until the COPY shows as a lock waiter, then cancels it.
                DumpTestSupport.CopyBlocker(image, database, "public.dp_small") { pg.cancelQuery() }.use { blocker ->
                    blocker.progress.table("public.dp_small", 0, 1)
                    val sink = object : java.io.OutputStream() {
                        override fun write(b: Int) {}
                        override fun write(b: ByteArray, off: Int, len: Int) {}
                    }
                    val e = try {
                        c.copyManager().copyOut("COPY public.dp_small TO STDOUT", sink)
                        null
                    } catch (e: SQLException) {
                        e
                    }
                    assertNotNull(e, "copy finished before the cancel: " + blocker.failure.get())
                    assertEquals("57014", e!!.sqlState)
                    assertEquals(null, blocker.failure.get())
                }
                // The connection stays usable after the cancel.
                assertEquals("10", c.scalar("SELECT count(*) FROM public.dp_small"))
            }
        } finally {
            DumpTestSupport.drop(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `psql with on error stop restores a file with copy from stdin blocks`(image: String) {
        val table = "dp_psql_" + UUID.randomUUID().toString().replace("-", "")
        val script = "CREATE TABLE $table (id int, v text);\n" +
            "COPY $table (id, v) FROM stdin;\n1\tone\n2\t\\N\n\\.\n"
        val (exit, output) = PostgresServers.runPsqlFile(image, script)
        assertEquals(0, exit, output)
        PostgresServers.rawConnection(image).use { c ->
            assertEquals("2", c.scalar("SELECT count(*) FROM $table"))
            assertEquals("1", c.scalar("SELECT count(*) FROM $table WHERE v IS NULL"))
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `psql with on error stop exits non zero on a broken copy block`(image: String) {
        val table = "dp_psql_" + UUID.randomUUID().toString().replace("-", "")
        val script = "CREATE TABLE $table (id int, v text);\n" +
            "COPY $table (id, v) FROM stdin;\nnot-an-int\tone\n\\.\n"
        val (exit, _) = PostgresServers.runPsqlFile(image, script)
        assertTrue(exit != 0, "psql exited 0 on a broken COPY block")
    }

    private val censusSql = """
        SELECT 'function' AS kind, p.proname AS name FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
          WHERE n.nspname = 'cs' AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.objid = p.oid AND d.deptype = 'e')
        UNION ALL SELECT 'trigger', t.tgname FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid
          JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'cs' AND NOT t.tgisinternal
        UNION ALL SELECT 'type', ty.typname FROM pg_type ty JOIN pg_namespace n ON n.oid = ty.typnamespace
          WHERE n.nspname = 'cs' AND ty.typtype = 'e'
        UNION ALL SELECT 'matview', c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'cs' AND c.relkind = 'm'
        UNION ALL SELECT 'policy', pol.polname FROM pg_policy pol JOIN pg_class c ON c.oid = pol.polrelid
          JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'cs'
    """.trimIndent()

    private fun census(c: Connection): Set<String> =
        c.createStatement().use { st ->
            st.executeQuery(censusSql).use { rs ->
                buildSet { while (rs.next()) add(rs.getString(1) + ":" + rs.getString(2)) }
            }
        }

    private fun fixture(c: Connection, withTrigger: Boolean = true) {
        c.exec("DROP SCHEMA IF EXISTS cs CASCADE")
        c.exec("CREATE SCHEMA cs")
        c.exec("CREATE TABLE cs.t (id int PRIMARY KEY, v text)")
        c.exec("CREATE FUNCTION cs.f() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NEW; END'")
        if (withTrigger) c.exec("CREATE TRIGGER trg BEFORE INSERT ON cs.t FOR EACH ROW EXECUTE FUNCTION cs.f()")
        c.exec("CREATE TYPE cs.mood AS ENUM ('a', 'b')")
        c.exec("CREATE MATERIALIZED VIEW cs.mv AS SELECT id FROM cs.t")
        c.exec("ALTER TABLE cs.t ENABLE ROW LEVEL SECURITY")
        c.exec("CREATE POLICY pol ON cs.t USING (true)")
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `census lists function trigger enum type materialized view and policy`(image: String) {
        PostgresServers.rawConnection(image).use { c ->
            fixture(c)
            assertEquals(
                setOf("function:f", "trigger:trg", "type:mood", "matview:mv", "policy:pol"),
                census(c),
            )
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `census of a fixture without the trigger lists four objects`(image: String) {
        PostgresServers.rawConnection(image).use { c ->
            fixture(c, withTrigger = false)
            assertEquals(setOf("function:f", "type:mood", "matview:mv", "policy:pol"), census(c))
        }
    }
}
