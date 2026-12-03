package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.SyncStopException.Reason
import java.sql.SQLException

/**
 * What the user chose for one table in the sync dialog.
 *
 * @property key the match key columns, in key order.
 * @property excluded columns left out of the comparison.
 * @property keepTarget the excluded columns the sync never writes; a subset of [excluded]. The other excluded columns
 * are still copied from the source on insert.
 */
public data class TableChoice(
    public val key: List<String>,
    public val excluded: Set<String>,
    public val keepTarget: Set<String>,
) {
    init {
        require(key.isNotEmpty()) { "The match key must not be empty" }
        require(excluded.containsAll(keepTarget)) { "keepTarget must be a subset of excluded" }
    }
}

/** What is wrong with a choice typed in the sync dialog. */
public enum class ChoiceProblem { UNKNOWN_COLUMN, KEPT_NOT_EXCLUDED, KEPT_IS_KEY }

/** @property column the column the [problem] is about. */
public data class ChoiceError(public val problem: ChoiceProblem, public val column: String)

/** The choices the sync dialog offers and how they become [SyncTable]s. */
public object SyncChoices {

    /** Columns excluded from the comparison by default, when the table has them. */
    public val DEFAULT_EXCLUDED: List<String> = listOf("created_at", "updated_at")

    /**
     * The match keys that can be offered for [def]: the primary key first, then every unique key whose columns are
     * all NOT NULL, without repeating a column list.
     */
    public fun matchKeys(def: TableDef): List<List<String>> {
        val notNull = def.columns.filter { it.notNull }.map { it.name }.toSet()
        val candidates = listOfNotNull(def.primaryKey?.columns) +
            def.uniques.map { it.columns }.filter { it.isNotEmpty() && it.all { column -> column in notNull } }
        return candidates.filter { it.isNotEmpty() }.distinct()
    }

    /** The columns of [def] that are excluded by default: [DEFAULT_EXCLUDED] that the table has, in that order. */
    public fun defaultExcluded(def: TableDef): List<String> {
        val names = def.columns.map { it.name }.toSet()
        return DEFAULT_EXCLUDED.filter { it in names }
    }

    /**
     * The default choice for [def]: the first of [matchKeys] (the primary key), the default exclusions copied from
     * the source.
     *
     * @throws IllegalArgumentException when [def] has no usable match key.
     */
    public fun defaultChoice(def: TableDef): TableChoice {
        val key = requireNotNull(matchKeys(def).firstOrNull()) { "The table ${def.name} has no usable match key" }
        return TableChoice(key, defaultExcluded(def).toSet(), emptySet())
    }

    /** Splits a comma separated list of column names typed by the user; blank parts are dropped. */
    public fun parseColumns(text: String): Set<String> =
        text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())

    /**
     * Checks the [key], [excluded] and [keepTarget] columns typed for [def]: every column must exist, a kept column
     * must be excluded and must not be in the key. Returns the first problem, or null.
     */
    public fun check(def: TableDef, key: List<String>, excluded: Set<String>, keepTarget: Set<String>): ChoiceError? {
        val names = def.columns.map { it.name }.toSet()
        (excluded + keepTarget).firstOrNull { it !in names }?.let { return ChoiceError(ChoiceProblem.UNKNOWN_COLUMN, it) }
        keepTarget.firstOrNull { it !in excluded }?.let { return ChoiceError(ChoiceProblem.KEPT_NOT_EXCLUDED, it) }
        keepTarget.firstOrNull { it in key }?.let { return ChoiceError(ChoiceProblem.KEPT_IS_KEY, it) }
        return null
    }

    /**
     * True when the target is the source itself. On the same data source a null target database stands for the
     * default database, so it counts as the source database. MySQL sessions keep their default database:
     * only the data source and the schema count.
     */
    public fun sameTarget(
        engine: Engine,
        sourceId: String,
        sourceDatabase: String?,
        sourceSchema: String,
        targetId: String,
        targetDatabase: String?,
        targetSchema: String,
    ): Boolean {
        if (sourceId != targetId || sourceSchema != targetSchema) return false
        if (engine == Engine.MYSQL) return true
        return (targetDatabase ?: sourceDatabase) == sourceDatabase
    }

    /** Builds the [SyncTable] of every def of [defs] with the choice recorded under its table name. */
    public fun syncTables(
        dialect: SyncDialect,
        defs: List<TableDef>,
        choices: Map<String, TableChoice>,
    ): List<SyncTable> = defs.map { def ->
        val choice = requireNotNull(choices[def.name]) { "No choice for the table ${def.name}" }
        dialect.syncTable(def, choice.key, choice.excluded, choice.keepTarget)
    }
}

/** The message key of each reason a sync stops, so that every reason has its own text. */
public object SyncStopMessages {
    public fun key(reason: Reason): String = when (reason) {
        Reason.ORDER -> "error.sync.order"
        Reason.DUPLICATE_KEY -> "error.sync.duplicate.key"
        Reason.TOO_MANY_CHANGES -> "error.sync.too.many.changes"
        Reason.FK_CYCLE -> "error.sync.fk.cycle"
        Reason.ID_DRIFT -> "error.sync.id.drift"
        Reason.READ_ONLY_TARGET -> "error.sync.read.only.target"
        Reason.STRUCTURE -> "error.sync.structure"
        Reason.NO_KEY -> "error.sync.no.key"
        Reason.COLLISION -> "error.sync.collision"
        Reason.MISSING_PARENT -> "error.sync.missing.parent"
    }
}

/** A message key with its arguments. */
public data class FailureText(public val key: String, public val args: List<String>)

/** The text of a failure of the engine types. A driver message is never used: it can carry row values. */
public object SyncFailures {
    private const val POSTGRES_UNIQUE_VIOLATION = "23505"
    private const val MYSQL_DUPLICATE_ENTRY = 1062

    private fun isDuplicateKey(e: SQLException): Boolean =
        e.sqlState == POSTGRES_UNIQUE_VIOLATION || e.errorCode == MYSQL_DUPLICATE_ENTRY

    public fun failure(e: Throwable, dataSourceName: String, targetName: String): FailureText = when (e) {
        is SyncStopException -> FailureText(
            SyncStopMessages.key(e.reason),
            listOf(if (e.reason == Reason.READ_ONLY_TARGET) targetName else e.detail.orEmpty()),
        )
        is SQLException -> if (isDuplicateKey(e)) {
            FailureText("error.sync.unique.duplicate", listOf(targetName))
        } else {
            FailureText("error.sync.sql", listOf(dataSourceName, e.sqlState ?: "-"))
        }
        else -> FailureText("error.sync.failed", listOf(dataSourceName, e.javaClass.simpleName))
    }
}

/** The text of a key as shown to the user. */
public object KeyText {
    public fun of(key: List<Any?>): String = key.joinToString(", ") {
        when (it) {
            null -> "NULL"
            is ByteArray -> "0x" + it.joinToString("") { b -> "%02x".format(b) }
            else -> it.toString()
        }
    }
}
