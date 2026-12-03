package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Environment

/** How many changes of one table the preview lists; the apply still writes the ones beyond it. */
public const val PREVIEW_ROW_LIMIT: Int = 10_000

/** A value as text. Never used for a log or a notification: it is row data. */
public object ValueText {

    /** The value as the user reads it in a cell: bytes in hex, null as an empty text. */
    public fun plain(value: Any?): String = when (value) {
        null -> ""
        is ByteArray -> "0x" + value.joinToString("") { b -> "%02x".format(b) }
        else -> value.toString()
    }

    /** Like [plain], with a null shown as `NULL` so it is not mistaken for an empty text. */
    public fun display(value: Any?): String = if (value == null) "NULL" else plain(value)
}

/**
 * One column of a selected change. [hasTarget] and [hasSource] tell which side holds a value: an insert has the
 * source one only, a delete the target one only, an update both.
 */
public data class DetailLine(
    public val column: String,
    public val target: Any?,
    public val source: Any?,
    public val hasTarget: Boolean,
    public val hasSource: Boolean,
)

/** What the preview shows about one [Change] and when it can be applied. */
public object SyncPreviewRules {

    /**
     * The lines of [change]: the changed columns of an update with the target and the source value, every column with
     * the source value for an insert, every column with the target value for a delete. The values are read in the row
     * layout of [table]; a JSON column is read from its original text, not from the normalized form. A column without a
     * value in the row is left out.
     */
    public fun detail(change: Change, table: SyncTable): List<DetailLine> {
        val index = rowIndex(table)
        return when (change) {
            is Update -> change.changed.mapNotNull { name ->
                val i = index[name]
                if (i == null || i >= change.before.size || i >= change.after.size) {
                    null
                } else {
                    DetailLine(name, change.before[i], change.after[i], hasTarget = true, hasSource = true)
                }
            }
            is Insert -> table.columns.mapNotNull { c ->
                val i = index.getValue(c.name)
                if (i >= change.after.size) null else DetailLine(c.name, null, change.after[i], hasTarget = false, hasSource = true)
            }
            is Delete -> table.columns.mapNotNull { c ->
                val i = index.getValue(c.name)
                if (i >= change.before.size) null else DetailLine(c.name, change.before[i], null, hasTarget = true, hasSource = false)
            }
        }
    }

    /**
     * Index of each column in a row of [table]: a JSON column holds a normalized form in its own slot, so it points at
     * its original text appended after the columns (see [SyncDialect.orderedRead]).
     */
    internal fun rowIndex(table: SyncTable): Map<String, Int> {
        val json = table.columns.filter { it.kind == ColumnKind.JSON }.map { it.name }
        return table.columns.mapIndexed { i, c ->
            c.name to if (c.kind == ColumnKind.JSON) table.columns.size + json.indexOf(c.name) else i
        }.toMap()
    }

    /** The Compare button is enabled only when nothing runs and no compare is in progress. */
    public fun canCompare(running: Boolean, comparing: Boolean): Boolean = !running && !comparing

    /** The Apply button is enabled only when nothing runs, the result of the last apply is not shown and something is left to write. */
    public fun canApply(running: Boolean, comparing: Boolean, applied: Boolean, uncertain: Boolean, changesToWrite: Int): Boolean =
        !running && !comparing && !applied && !uncertain && changesToWrite > 0

    /**
     * The result line shown in place of the status text after an apply: the bundle key and arguments, [OutcomeSeverity.INFO]
     * for an applied one and [OutcomeSeverity.ERROR] for an uncertain commit. Null for the outcomes that write nothing.
     * The arguments of "preview.result.applied" are the counts text and the undo script path.
     */
    public fun resultLine(result: ApplyResult): ApplyOutcomeText? = when (result) {
        is ApplyResult.Applied -> {
            val text = SyncApplyRules.outcome(result)
            ApplyOutcomeText("preview.result.applied", listOf(text.args[0], text.args[2]), OutcomeSeverity.INFO)
        }
        is ApplyResult.CommitUncertain -> SyncApplyRules.outcome(result)
        is ApplyResult.Changed, ApplyResult.LockTimeout -> null
    }

    /**
     * The database to name in a confirmation. On MySQL a schema is a database, so it is the schema the user chose; on
     * PostgreSQL it is the target database, and null when there is none: the schema name is never used in its place.
     */
    public fun databaseName(engine: Engine, targetDatabase: String?, targetSchema: String): String? =
        if (engine == Engine.MYSQL) targetSchema else targetDatabase

    /**
     * The text of the confirmation, or null when none is needed. The arguments are always, in order: data source,
     * database, environment, changes to write, changes not listed in the preview, rows to delete, expected name. The
     * key ends in `.unlisted` when some changes to write are not listed.
     *
     * @param noDatabaseLabel the text for a PostgreSQL target without a database.
     * @param environmentLabel the environment as the user reads it.
     */
    public fun confirmationText(
        confirmation: Confirmation,
        engine: Engine,
        dataSourceName: String,
        targetDatabase: String?,
        targetSchema: String,
        noDatabaseLabel: String,
        environmentLabel: String,
        request: SyncRequest,
        preview: Preview,
    ): ApplyOutcomeText? {
        val base = when {
            confirmation == Confirmation.NONE -> return null
            confirmation == Confirmation.TYPED_NAME -> "dialog.sync.apply.typed"
            Operation.DELETE in request.operations -> "dialog.sync.apply.delete"
            else -> "dialog.sync.apply.confirm"
        }
        var toWrite = 0
        var unlisted = 0
        var deletes = 0
        for (table in preview.tables) {
            val excluded = request.excluded[table.table].orEmpty()
            table.changes.forEachIndexed { index, change ->
                if (change.key in excluded) return@forEachIndexed
                toWrite++
                if (index >= PREVIEW_ROW_LIMIT) unlisted++
                if (change is Delete) deletes++
            }
        }
        val database = databaseName(engine, targetDatabase, targetSchema) ?: noDatabaseLabel
        val args = listOf(
            dataSourceName, database, environmentLabel, toWrite.toString(), unlisted.toString(), deletes.toString(),
            SyncApplyRules.expectedName(engine, targetDatabase, targetSchema).orEmpty(),
        )
        return ApplyOutcomeText(if (unlisted > 0) "$base.unlisted" else base, args, OutcomeSeverity.WARNING)
    }
}
