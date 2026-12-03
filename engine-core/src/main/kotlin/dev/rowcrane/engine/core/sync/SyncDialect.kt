package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.model.TableDef
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException

/**
 * The SQL of a data sync for one engine. Every statement is built from a [SyncTable]; the values are
 * always bound as parameters, in the order each method documents.
 */
public interface SyncDialect {

    /**
     * Builds the [SyncTable] of [def] matched by [key]. The compare columns are the writable columns that are
     * neither in [key] nor in [excludeFromCompare]; when [key] is not the primary key (the same columns in any order count as the primary key), the primary key columns are
     * left out of them too. The natural key is set only when [key] is the primary key.
     * [keepTarget] are the columns the sync never writes (see [SyncTable.keepTarget]).
     *
     * @throws IllegalArgumentException when [keepTarget] is not a subset of [excludeFromCompare].
     */
    public fun syncTable(
        def: TableDef,
        key: List<String>,
        excludeFromCompare: Set<String>,
        keepTarget: Set<String> = emptySet(),
    ): SyncTable

    /** Opens the read-only snapshot transaction of the source on [connection]. */
    public fun beginSnapshot(connection: Connection)

    /**
     * Puts back the session settings [beginSnapshot] changed, before the connection is handed back. Does nothing when
     * [beginSnapshot] did not run on [connection]. The default does nothing.
     */
    public fun endSnapshot(connection: Connection) {}

    /** Opens the write transaction of the target on [connection], with a lock wait limit of [lockTimeoutMillis]. */
    public fun beginApply(connection: Connection, lockTimeoutMillis: Long)

    /**
     * Puts back the session settings [beginApply] changed, before the connection is handed back. Does nothing when
     * [beginApply] did not run on [connection].
     */
    public fun endApply(connection: Connection)

    /**
     * The read of [table], ordered by the key in byte-exact order. Row layout: the values of `table.columns` in that
     * order (a JSON column in a normalized form, so two equal JSON documents compare equal), then the original text of
     * each JSON column of `table.columns`, in `table.columns` order. [MergeJoin][diff] compares only the first
     * `table.columns.size` values and carries the originals along. [forApply] is true for the read of the target
     * inside the apply transaction.
     */
    public fun orderedRead(table: SyncTable, forApply: Boolean): String

    /** Locks every table of [tables] against writes (readers continue), when the engine needs an explicit lock. */
    public fun lock(connection: Connection, tables: List<SyncTable>)

    /**
     * `INSERT` of the writable columns of [table] that are not in [omit], one parameter per such column in
     * `table.columns` order.
     */
    public fun insert(table: SyncTable, omit: Set<String>): String

    /** `UPDATE` of [columns], one parameter per column then one per key column. */
    public fun update(table: SyncTable, columns: List<String>): String

    /** `DELETE` by key, one parameter per key column. */
    public fun delete(table: SyncTable): String

    /**
     * Reads the key columns of the rows whose key is one of [count] keys, compared with the engine's own
     * comparison. One parameter per key column for each of the [count] keys.
     */
    public fun keyLookup(table: SyncTable, count: Int): String

    /**
     * Reads the [columns] of the rows of [schema].[table] whose [columns] equal one of [count] value tuples, compared
     * with the engine's own comparison. One parameter per column for each of the [count] tuples.
     */
    public fun refLookup(schema: String, table: String, columns: List<String>, count: Int): String

    /** `SELECT COUNT(*)` of [schema].[table], without parameters. */
    public fun countRows(schema: String, table: String): String

    /** Realigns the sequences of the columns written by an insert, when the engine needs it. */
    public fun afterInsert(connection: Connection, table: SyncTable)

    /**
     * Renders [value] as a SQL literal of the given [kind], for the undo script. Null renders as `NULL`.
     *
     * @throws IllegalArgumentException when [value] does not belong to [kind] (for example a string as NUMBER, or a
     * byte array outside BYTES).
     */
    public fun literal(value: Any?, kind: ColumnKind): String

    /**
     * Binds [value] of a column of [kind] as parameter [index] of [statement]. The default is `setObject`; an engine
     * that needs a type for some kinds (PostgreSQL does not take a string for a JSON column) overrides it.
     */
    public fun bind(statement: PreparedStatement, index: Int, value: Any?, kind: ColumnKind) {
        statement.setObject(index, value)
    }

    /**
     * The first statements of an undo script (without a trailing newline): the settings that make the literals of
     * [literal] mean the same wherever the script is run, then the start of a transaction, so that the script
     * restores the target entirely or not at all.
     */
    public fun undoScriptHeader(): String

    /** The last statement of an undo script (without a trailing newline): the end of the transaction the header starts. */
    public fun undoScriptFooter(): String

    /** True when [e] is a lock wait timeout. */
    public fun isLockTimeout(e: SQLException): Boolean
}
