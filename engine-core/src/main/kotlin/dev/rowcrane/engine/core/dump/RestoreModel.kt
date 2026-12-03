package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import java.nio.file.Path

/** Where a dump is restored. */
public enum class RestoreMode { NEW_DATABASE, EMPTY_DATABASE, REPLACE_TABLES }

/** Receives the progress of a restore. */
public interface RestoreProgress {
    /** A new phase starts, for example "reading" or "data". */
    public fun phase(name: String)

    /** A statement of [kind] on [objectName] (when it has one) starts. */
    public fun statement(kind: String, objectName: String?)

    /** Table number [index] of [total] (1-based) starts loading. */
    public fun table(name: String, index: Int, total: Int)

    /** [count] more rows were loaded. */
    public fun rows(count: Long)

    /** [compressedBytes] of [totalCompressedBytes] of the dump file were read so far. */
    public fun read(compressedBytes: Long, totalCompressedBytes: Long)
}

/** A foreign key that existing rows violate. */
public data class OrphanForeignKey(
    public val name: String,
    public val table: TableRef,
    public val referenced: TableRef,
    public val orphanRows: Long,
    public val allowedChoices: Set<OrphanChoice> = OrphanChoice.entries.toSet(),
)

/** What to do with a foreign key that existing rows violate. */
public enum class OrphanChoice { DELETE_ROWS, SKIP_FOREIGN_KEY, NOT_VALID, ABORT }

/** Asked once, after the whole file ran, what to do with every [OrphanForeignKey]. */
public fun interface OrphanDecider {
    public fun decide(orphans: List<OrphanForeignKey>): Map<OrphanForeignKey, OrphanChoice>
}

/** What happened to one [OrphanForeignKey]. */
public data class OrphanOutcome(
    public val key: OrphanForeignKey,
    public val choice: OrphanChoice,
    public val deletedRows: Long,
)

/** What a read of a dump file found that every engine shares: the header, the stamp of the file and the objects it creates. */
public interface RestoreInventory {
    public val header: DumpHeader
    public val stamp: FileStamp
    public val tables: List<TableRef>
    public val views: List<TableRef>

    /** The number of statements of the file. */
    public val statements: Int
}

/** Why a restore cannot start. */
public enum class BlockerKind {
    INVALID_DATABASE_NAME,
    DATABASE_EXISTS,
    SCHEMA_EXISTS,
    OBJECTS_PRESENT,
    EXTENSION_UNAVAILABLE,
    EXTENSION_IN_OTHER_SCHEMA,
    CONTENT_NOT_RESTORABLE_IN_MODE,
    OWNERS_AND_GRANTS_NOT_SUPPORTED,
    CLIENT_ENCODING_NOT_UTF8,

    /** The dump installs an extension in `pg_catalog` that the server does not put there itself. */
    EXTENSION_SCHEMA_NOT_ALLOWED,

    /** The connection to restore into is read-only. */
    TARGET_READ_ONLY,

    /** The dump has a foreign key towards a table it does not create; only replace mode may restore it. */
    OUTSIDE_FOREIGN_KEY,

    /** A table the dump replaces does not exist in the target. */
    REPLACE_TABLE_MISSING,

    /** A relation the dump creates has a name that a kept relation of the target already uses. */
    NAME_TAKEN,

    /** A view of the target would be replaced or created over by the dump. */
    VIEW_EXISTS,

    /** A sequence the dump creates already exists in the target. */
    SEQUENCE_EXISTS,

    /** Objects of the target depend on a replaced table. */
    DEPENDENT_OBJECTS,

    /** A backup of the replaced tables cannot be written. */
    BACKUP_NOT_POSSIBLE,

    /** A sequence statement of the dump names a sequence that no replaced table owns. */
    SEQUENCE_OUTSIDE_RESTORE,

    /** Another session holds a lock on a table of the target longer than the check may wait: check again later. */
    TABLES_IN_USE,

    /** The target server does not offer a collation the dump uses; the names are the collations. */
    COLLATION_UNAVAILABLE,

    /**
     * A statement of the dump is larger than the target accepts; the names are three entries: the table of the largest
     * statement, its size in bytes and the limit of the target.
     */
    STATEMENT_TOO_LARGE,

    /** The account cannot create or drop databases, or a scratch name is taken; the names are the database names. */
    STAGING_NOT_POSSIBLE,

    /** Replace mode needs a server of version 8.0.13 or newer; the name is the server version. */
    REPLACE_NOT_SUPPORTED,

    /** A replaced table has triggers; the names are those triggers. */
    TRIGGER_PRESENT,

    /** The target must be empty and has routines or events; the names are those routines and events. */
    ROUTINE_OR_EVENT_PRESENT,

    /** The target database does not exist (any more); the name is the database. */
    DATABASE_MISSING,
}

/** One reason a restore cannot start, with the [names] of the objects involved. */
public data class RestoreBlocker(public val kind: BlockerKind, public val names: List<String>)

/**
 * A table that replace mode drops and recreates, with its row count: the estimate of the server, or the exact count
 * when [exact] is true.
 */
public data class ReplacedTable(public val table: TableRef, public val estimatedRows: Long, public val exact: Boolean = false)

/** A foreign key involved in a replace; [addedAgain] tells whether it is added again after the load. */
public data class ReplaceForeignKey(
    public val name: String,
    public val table: TableRef,
    public val referenced: TableRef,
    public val addedAgain: Boolean,
)

/** What a replace would do, and the [blockers] that stop it. */
public data class ReplacePlan(
    public val replaced: List<ReplacedTable>,
    public val created: List<TableRef>,
    public val foreignKeys: List<ReplaceForeignKey>,
    public val blockers: List<RestoreBlocker>,
)

/** What a finished restore could not do completely. */
public enum class RestoreWarningKind {
    /** A view of the dump was not created; the name is the view. */
    VIEW_NOT_CREATED,

    /** A scratch database of the restore could not be dropped and is still there; the name is the database. */
    SCRATCH_DATABASE_LEFT,
}

/** One thing a finished restore did not complete, with the [name] of the object involved. */
public data class RestoreWarning(public val kind: RestoreWarningKind, public val name: String)

/**
 * The outcome of a finished restore. [tables] counts the tables the restore loaded or created, as each engine reports
 * it; [tablesWithData] counts the tables that received at least one row.
 */
public data class RestoreResult(
    public val database: String,
    public val statements: Int,
    public val tables: Int,
    public val rows: Long,
    public val orphans: List<OrphanOutcome>,
    public val backup: Path?,
    public val millis: Long,
    public val warnings: List<RestoreWarning> = emptyList(),
    public val tablesWithData: Int = tables,
)
