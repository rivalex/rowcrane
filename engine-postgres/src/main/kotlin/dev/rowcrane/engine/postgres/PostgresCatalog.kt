package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.RowSink

/**
 * Name lists of a PostgreSQL server, for the choices of a dialog.
 */
public object PostgresCatalog {

    /** The databases a client can connect to, templates left out, by name. */
    public fun databases(session: DbSession): List<String> = names(
        session,
        """SELECT datname FROM pg_database WHERE datallowconn AND NOT datistemplate ORDER BY datname COLLATE "C"""",
    )

    /** The schemas of the database of [session], without `pg_*` and `information_schema`, by name. */
    public fun schemas(session: DbSession): List<String> = names(
        session,
        """
        SELECT nspname FROM pg_namespace
        WHERE nspname <> 'information_schema' AND nspname NOT LIKE 'pg\_%'
        ORDER BY nspname COLLATE "C"
        """.trimIndent(),
    )

    private fun names(session: DbSession, sql: String): List<String> {
        val result = ArrayList<String>()
        session.query(sql, sink = RowSink { row -> result.add(row[0].toString()) })
        return result
    }
}
