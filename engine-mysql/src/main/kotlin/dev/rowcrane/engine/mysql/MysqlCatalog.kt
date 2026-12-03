package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.RowSink

/**
 * Name lists of a MySQL server, for the choices of a dialog.
 */
public object MysqlCatalog {

    /** The databases (schemas) of the server, without the system ones, by name. */
    public fun databases(session: DbSession): List<String> {
        val result = ArrayList<String>()
        session.query(
            """
            SELECT SCHEMA_NAME FROM information_schema.SCHEMATA
            WHERE SCHEMA_NAME NOT IN ('mysql', 'sys', 'performance_schema', 'information_schema')
            ORDER BY CAST(SCHEMA_NAME AS BINARY)
            """.trimIndent(),
            sink = RowSink { row -> result.add(row[0].toString()) },
        )
        return result
    }
}
