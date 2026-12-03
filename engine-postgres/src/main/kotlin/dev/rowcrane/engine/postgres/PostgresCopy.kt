package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.TableRef
import org.postgresql.copy.CopyManager
import org.postgresql.core.BaseConnection
import java.io.OutputStream
import java.sql.Connection

/**
 * PostgreSQL `COPY` through the driver. Needs a driver connection in the same process.
 */
public object PostgresCopy {

    /**
     * Streams the content of [table] to [out] with `COPY ... TO STDOUT`. With [columns] the statement lists them in
     * that order; a generated column must not be listed (PostgreSQL refuses it with SQLState 42P10).
     *
     * @return the number of rows reported by the driver.
     */
    public fun copyOut(
        connection: Connection,
        table: TableRef,
        out: OutputStream,
        columns: List<String>? = null,
    ): Long {
        val copyManager = CopyManager(connection.unwrap(BaseConnection::class.java))
        return copyManager.copyOut("COPY ${target(table, columns)} TO STDOUT", out)
    }

    /** The `table (columns)` part of a `COPY` statement, shared by `TO STDOUT` and `FROM stdin`. */
    internal fun target(table: TableRef, columns: List<String>?): String {
        val name = PostgresIdentifiers.qualified(table)
        return if (columns == null) name else name + " (" + columns.joinToString(", ") { PostgresIdentifiers.quote(it) } + ")"
    }
}
