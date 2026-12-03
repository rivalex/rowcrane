package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.ExtensionDef
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.postgres.PostgresDdlRenderer
import dev.rowcrane.engine.postgres.PostgresIntrospector
import dev.rowcrane.engine.postgres.PostgresServers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** The dump sections of a fixture run on an empty database and give back the same structure. */
class PostgresDumpSectionsTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = PostgresServers.images

        /** Two schemas, an extension, identity, generated, owned sequences, a cross-schema FK, indexes, chained views, comments. */
        const val FIXTURE = """
            CREATE EXTENSION citext;
            CREATE SCHEMA core;
            CREATE SCHEMA app;
            COMMENT ON SCHEMA app IS 'the app';
            CREATE TABLE core.accounts (
              id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
              email citext NOT NULL UNIQUE,
              name text,
              name_len int GENERATED ALWAYS AS (length(name)) STORED
            );
            COMMENT ON TABLE core.accounts IS 'who';
            COMMENT ON COLUMN core.accounts.email IS 'it''s the login';
            CREATE SEQUENCE app.ticket_seq START 100 INCREMENT 5;
            CREATE TABLE app.tickets (
              id bigint PRIMARY KEY DEFAULT nextval('app.ticket_seq'),
              account_id bigint NOT NULL REFERENCES core.accounts (id) ON DELETE CASCADE,
              title text,
              qty int CONSTRAINT qty_positive CHECK (qty > 0)
            );
            ALTER SEQUENCE app.ticket_seq OWNED BY app.tickets.id;
            COMMENT ON SEQUENCE app.ticket_seq IS 'ticket numbers';
            CREATE SEQUENCE app.loose_seq;
            CREATE INDEX tickets_title_idx ON app.tickets (title);
            CREATE UNIQUE INDEX tickets_account_title_idx ON app.tickets (account_id, lower(title));
            CREATE VIEW app.v_c AS SELECT id, account_id, title FROM app.tickets;
            CREATE VIEW app.v_b AS SELECT id, title FROM app.v_c WHERE title IS NOT NULL;
            CREATE VIEW app.v_a AS SELECT title FROM app.v_b;
            COMMENT ON VIEW app.v_a IS 'last in the chain';
        """
    }

    private fun withoutOwners(model: SchemaModel) = model.copy(
        schemas = model.schemas.map { s ->
            s.copy(
                owner = null,
                tables = s.tables.map { it.copy(owner = null) },
                sequences = s.sequences.map { it.copy(owner = null) },
                views = s.views.map { it.copy(owner = null) },
            )
        },
    )

    private class Source(val model: SchemaModel, val extensions: List<ExtensionDef>, val viewOrder: List<TableRef>)

    private fun read(image: String): Source =
        PostgresServers.freshDatabaseFromScripts(image, FIXTURE).use {
            val model = PostgresIntrospector(it).introspect()
            Source(model, PostgresDumpCatalog.extensions(it), PostgresDumpCatalog.viewOrder(it, model))
        }

    @ParameterizedTest
    @MethodSource("images")
    fun `pre-data then post-data on an empty database gives the same structure`(image: String) {
        val source = read(image)
        for (style in DdlStyle.entries) {
            val sections = PostgresDdlRenderer.dumpSections(source.model, source.extensions, style, source.viewOrder)
            val restored = PostgresServers.freshDatabaseFromScripts(image, sections.preData, sections.postData)
                .use { PostgresIntrospector(it).introspect() }
            assertEquals(withoutOwners(source.model), withoutOwners(restored), "style $style\n${sections.preData}\n${sections.postData}")
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `pre-data holds the tables and no index, foreign key, view or comment`(image: String) {
        val source = read(image)
        val sections = PostgresDdlRenderer.dumpSections(source.model, source.extensions, DdlStyle.CLEAN, source.viewOrder)
        for (forbidden in listOf("CREATE INDEX", "CREATE UNIQUE INDEX", "FOREIGN KEY", "CREATE VIEW", "COMMENT ON", "OWNER TO")) {
            assertFalse(forbidden in sections.preData, "pre-data holds $forbidden")
        }
        assertFalse("OWNER TO" in sections.postData)
        assertFalse("CREATE TABLE" in sections.postData)
        assertTrue("CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA public;" in sections.preData)
        assertTrue("CREATE SCHEMA core;" in sections.preData && "CREATE SCHEMA app;" in sections.preData)
        assertFalse("CREATE SCHEMA public" in sections.preData)
        assertTrue("OWNED BY" in sections.preData)

        // Pre-data alone is a complete set of tables with their rows loadable: no FK, no view, no secondary index.
        val preOnly = PostgresServers.freshDatabaseFromScripts(image, sections.preData).use { PostgresIntrospector(it).introspect() }
        val tickets = preOnly.schemas.single { it.name == "app" }.tables.single()
        assertTrue(tickets.foreignKeys.isEmpty() && tickets.indexes.isEmpty())
        assertTrue(preOnly.schemas.all { it.views.isEmpty() })
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `views are written in dependency order`(image: String) {
        val source = read(image)
        assertEquals(
            listOf("v_c", "v_b", "v_a"),
            source.viewOrder.map { it.name },
        )
        val post = PostgresDdlRenderer.dumpSections(source.model, source.extensions, DdlStyle.CLEAN, source.viewOrder).postData
        val c = post.indexOf("CREATE VIEW app.v_c")
        val b = post.indexOf("CREATE VIEW app.v_b")
        val a = post.indexOf("CREATE VIEW app.v_a")
        assertTrue(c in 0 until b && b < a, post)
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `extensions are read without plpgsql`(image: String) {
        assertEquals(listOf(ExtensionDef("citext", "public")), read(image).extensions)
    }
}
