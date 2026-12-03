package dev.rowcrane.engine.core.sync

/** How the sync rules compare and order the values of a column. */
public enum class ColumnKind { TEXT, NUMBER, BYTES, TEMPORAL, BOOLEAN, JSON, OTHER }

/**
 * @property writable false for generated columns, which are never written to the target.
 * @property identityAlways true for `GENERATED ALWAYS AS IDENTITY` columns.
 * @property optional true when an insert may leave the column out: it is nullable, has a default, or is an identity
 * or auto-increment column.
 */
public data class SyncColumn(
    public val name: String,
    public val kind: ColumnKind,
    public val writable: Boolean,
    public val identityAlways: Boolean,
    public val optional: Boolean,
)

public data class SyncForeignKey(
    public val columns: List<String>,
    public val refSchema: String,
    public val refTable: String,
    public val refColumns: List<String>,
)

/**
 * A table prepared for sync.
 *
 * @property key match key columns, in key order.
 * @property primaryKey primary key columns, in key order; empty when the table has none.
 * @property compare columns compared to decide whether a matched row changed.
 * @property naturalKey unique column set used as a natural key when the match key is not it; null otherwise.
 * @property foreignKeys every foreign key of the table.
 * @property uniqueKeys every unique key of the table on plain columns (constraint or unique index) other than the match
 * key and the primary key, in the order the catalog lists them.
 * @property keepTarget columns never written by the sync: an insert leaves them out and an update does not carry
 * them, so the target keeps its own value. A subset of the columns left out of the comparison.
 */
public data class SyncTable(
    public val schema: String,
    public val name: String,
    public val columns: List<SyncColumn>,
    public val key: List<String>,
    public val primaryKey: List<String>,
    public val compare: List<String>,
    public val naturalKey: List<String>?,
    public val foreignKeys: List<SyncForeignKey>,
    public val keepTarget: List<String>,
    public val uniqueKeys: List<List<String>>,
)

public enum class Operation { INSERT, UPDATE, DELETE }

/**
 * @property excluded key values the user excluded from the run, per table name.
 */
public data class SyncRequest(
    public val sourceId: String,
    public val sourceDatabase: String,
    public val sourceSchema: String,
    public val targetId: String,
    public val targetDatabase: String,
    public val targetSchema: String,
    public val operations: Set<Operation>,
    public val tables: List<SyncTable>,
    public val excluded: Map<String, Set<List<Any?>>>,
)

/** Thrown when a sync must stop. The detail holds names only, never row values. */
public class SyncStopException(
    public val reason: Reason,
    public val detail: String?,
) : RuntimeException(if (detail == null) reason.name else "${reason.name}: $detail") {

    public enum class Reason {
        ORDER,
        DUPLICATE_KEY,
        TOO_MANY_CHANGES,
        FK_CYCLE,
        ID_DRIFT,
        READ_ONLY_TARGET,
        STRUCTURE,
        NO_KEY,
        COLLISION,
        MISSING_PARENT,
    }
}
