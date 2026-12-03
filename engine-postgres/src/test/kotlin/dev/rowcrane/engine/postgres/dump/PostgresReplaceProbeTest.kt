package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.postgres.PostgresServers
import java.sql.Connection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.postgresql.copy.CopyManager
import org.postgresql.core.BaseConnection
import org.postgresql.util.PSQLException

/**
 * Probes that pin PostgreSQL facts a replace-mode restore relies on: `COPY` into a `GENERATED ALWAYS` identity
 * column, the text of `pg_get_constraintdef` and its round trip, `TRUNCATE` and table removal with `RESTRICT`
 * against dependents, the dependency rows of `pg_depend`, a lock timeout on `LOCK TABLE`, and a sequence owned by
 * one table and used by another. Each probe uses a fresh database and drops it.
 */
class PostgresReplaceProbeTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images.filter { it == "postgres:14-alpine" || it == "postgres:18-alpine" }
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.scalar(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    private fun Connection.column(sql: String): List<String> =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                val out = ArrayList<String>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }

    private fun <T> withDatabase(image: String, block: (database: String) -> T): T {
        val database = PostgresServers.emptyDatabase(image)
        try {
            return block(database)
        } finally {
            PostgresServers.dropDatabase(image, database)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `COPY into a GENERATED ALWAYS identity column loads the given ids`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                c.exec("CREATE TABLE p (id int GENERATED ALWAYS AS IDENTITY PRIMARY KEY, n text)")
                val rows = CopyManager(c.unwrap(BaseConnection::class.java))
                    .copyIn("COPY p (id, n) FROM stdin", "7\tseven\n9\tnine\n".byteInputStream())
                assertEquals(2L, rows)
                assertEquals(listOf("7:seven", "9:nine"), c.column("SELECT id || ':' || n FROM p ORDER BY id"))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `pg_get_constraintdef of a foreign key with actions and deferral gives the full text and re-creates it`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                c.exec("CREATE TABLE p (id int PRIMARY KEY)")
                c.exec("CREATE TABLE c (pid int)")
                c.exec(
                    "ALTER TABLE c ADD CONSTRAINT c_p FOREIGN KEY (pid) REFERENCES p(id) " +
                        "ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED",
                )
                val definition = "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'c_p'"
                val text = c.scalar(definition)
                assertEquals(
                    "FOREIGN KEY (pid) REFERENCES p(id) ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED",
                    text,
                )
                c.exec("ALTER TABLE c DROP CONSTRAINT c_p")
                assertEquals(0, c.column("SELECT conname FROM pg_constraint WHERE conname = 'c_p'").size)
                c.exec("ALTER TABLE c ADD CONSTRAINT c_p $text")
                assertEquals(text, c.scalar(definition))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `pg_get_constraintdef of a NOT VALID foreign key ends in NOT VALID and re-creates it`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                c.exec("CREATE TABLE p (id int PRIMARY KEY)")
                c.exec("CREATE TABLE c (pid int)")
                c.exec("ALTER TABLE c ADD CONSTRAINT c_p FOREIGN KEY (pid) REFERENCES p(id) NOT VALID")
                val definition = "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'c_p'"
                val text = checkNotNull(c.scalar(definition))
                assertTrue(text.endsWith("NOT VALID"), text)
                c.exec("ALTER TABLE c DROP CONSTRAINT c_p")
                c.exec("ALTER TABLE c ADD CONSTRAINT c_p $text")
                assertEquals(text, c.scalar(definition))
                assertEquals("f", c.scalar("SELECT convalidated FROM pg_constraint WHERE conname = 'c_p'"))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `TRUNCATE RESTRICT with a foreign key from another table fails and is accepted when both tables are listed`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                c.exec("CREATE TABLE c (id int PRIMARY KEY)")
                c.exec("CREATE TABLE k (cid int REFERENCES c(id))")
                val e = assertThrows(PSQLException::class.java) { c.exec("TRUNCATE TABLE c RESTRICT") }
                assertEquals("0A000", e.sqlState)
                assertEquals("Table \"k\" references \"c\".", e.serverErrorMessage?.detail)
                c.exec("TRUNCATE TABLE c, k RESTRICT")
            }
        }
    }

    private fun createDependents(c: Connection) {
        c.exec("CREATE TABLE c (id int PRIMARY KEY, n text)")
        c.exec("CREATE TABLE k (cid int)")
        c.exec("ALTER TABLE k ADD CONSTRAINT k_c FOREIGN KEY (cid) REFERENCES c(id)")
        c.exec("CREATE VIEW v AS SELECT id, n FROM c")
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `removing a table with RESTRICT lists the key and the view, and after dropping the key only the view`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                createDependents(c)
                val first = assertThrows(PSQLException::class.java) { c.exec("DROP TABLE c RESTRICT") }
                assertEquals("2BP01", first.sqlState)
                val firstDetail = checkNotNull(first.serverErrorMessage?.detail)
                assertTrue(firstDetail.contains("constraint k_c on table k depends on table c"), firstDetail)
                assertTrue(firstDetail.contains("view v depends on table c"), firstDetail)

                c.exec("ALTER TABLE k DROP CONSTRAINT k_c")
                val second = assertThrows(PSQLException::class.java) { c.exec("DROP TABLE c RESTRICT") }
                assertEquals("2BP01", second.sqlState)
                val secondDetail = checkNotNull(second.serverErrorMessage?.detail)
                assertTrue(!secondDetail.contains("constraint k_c"), secondDetail)
                assertTrue(secondDetail.contains("view v depends on table c"), secondDetail)
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `pg_describe_object over the pg_depend rows of a table names its constraint, the key, the view rule and the type`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                createDependents(c)
                val rows = c.column(
                    "SELECT pg_describe_object(classid, objid, objsubid) || '|' || deptype::text FROM pg_depend " +
                        "WHERE refobjid = 'c'::regclass",
                )
                assertTrue(rows.contains("constraint c_pkey on table c|a"), rows.toString())
                assertTrue(rows.contains("constraint k_c on table k|n"), rows.toString())
                assertEquals(2, rows.count { it == "rule _RETURN on view v|n" }, rows.toString())
                assertTrue(rows.contains("type c|i"), rows.toString())
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `LOCK TABLE with a local lock_timeout fails with 55P03 while another session holds a row lock`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { holder ->
                PostgresServers.connect(image, database).use { locker ->
                    holder.exec("CREATE TABLE a (id int)")
                    holder.exec("CREATE TABLE b (id int)")
                    holder.exec("INSERT INTO b VALUES (1)")
                    holder.autoCommit = false
                    holder.exec("SELECT * FROM b FOR UPDATE")
                    locker.autoCommit = false
                    locker.exec("SET LOCAL lock_timeout = '1s'")
                    val e = assertThrows(PSQLException::class.java) {
                        locker.exec("LOCK TABLE a, b IN ACCESS EXCLUSIVE MODE")
                    }
                    assertEquals("55P03", e.sqlState)
                    locker.rollback()
                    holder.rollback()
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `a table owning a sequence that another table uses cannot be removed with RESTRICT`(image: String) {
        withDatabase(image) { database ->
            PostgresServers.connect(image, database).use { c ->
                c.exec("CREATE TABLE a (id serial PRIMARY KEY)")
                c.exec("CREATE TABLE b (id int DEFAULT nextval('a_id_seq'))")
                val e = assertThrows(PSQLException::class.java) { c.exec("DROP TABLE a RESTRICT") }
                assertEquals("2BP01", e.sqlState)
            }
        }
    }
}
