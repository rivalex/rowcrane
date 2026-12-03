package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Environment
import java.util.Locale

/** What the user must confirm before an apply starts. */
public enum class Confirmation { NONE, CONFIRM, TYPED_NAME }

/** How loud the outcome of an apply is. */
public enum class OutcomeSeverity { INFO, WARNING, ERROR }

/**
 * The text of the outcome of an apply: a bundle [key] and its [args]. Names, counts, seconds and a file
 * path only, never a row value.
 */
public data class ApplyOutcomeText(
    public val key: String,
    public val args: List<String>,
    public val severity: OutcomeSeverity,
)

/** The rules between the "Apply" button of the preview and the call of [SyncRun.apply]. */
public object SyncApplyRules {

    /**
     * [Confirmation.TYPED_NAME] when the target needs production safeguards and delete is on, [Confirmation.CONFIRM]
     * when it needs them and delete is off or delete is on without them (a second confirmation),
     * [Confirmation.NONE] otherwise.
     */
    public fun confirmation(environment: Environment, operations: Set<Operation>): Confirmation = when {
        !environment.requiresProductionSafeguards ->
            if (Operation.DELETE in operations) Confirmation.CONFIRM else Confirmation.NONE
        Operation.DELETE in operations -> Confirmation.TYPED_NAME
        else -> Confirmation.CONFIRM
    }

    /**
     * The name to type, the same one the confirmation names ([SyncPreviewRules.databaseName]): the schema on MySQL, the
     * target database on PostgreSQL. Null on PostgreSQL without a database: the schema name is never used in its place
     * and the apply is refused.
     */
    public fun expectedName(engine: Engine, targetDatabase: String?, targetSchema: String): String? =
        SyncPreviewRules.databaseName(engine, targetDatabase, targetSchema)

    /** True only when [typed] is exactly [expected]: no trimming, no case folding. */
    public fun typedMatches(typed: String?, expected: String): Boolean = typed != null && typed == expected

    /** The compared request with [excluded] added to the keys it already excludes. */
    public fun withExcluded(compared: SyncRequest, excluded: Map<String, Set<List<Any?>>>): SyncRequest {
        val merged = LinkedHashMap<String, Set<List<Any?>>>()
        for ((table, keys) in compared.excluded) merged[table] = keys
        for ((table, keys) in excluded) merged[table] = (merged[table] ?: emptySet()) + keys
        return compared.copy(excluded = merged.filterValues { it.isNotEmpty() })
    }

    /**
     * The fingerprint the user approves: the one of [request] over the changes of [preview], with the excluded rows
     * left out, as [SyncRun.apply] computes it again under the lock.
     */
    public fun approvedFingerprint(request: SyncRequest, preview: Preview): String =
        Fingerprint.compute(request, preview.tables.associate { it.table to it.changes })

    /** Number of changes the request would write: the listed changes minus the excluded keys. */
    public fun changesToWrite(request: SyncRequest, preview: Preview): Int = preview.tables.sumOf { table ->
        val excluded = request.excluded[table.table].orEmpty()
        table.changes.count { it.key !in excluded }
    }

    /** The message of each outcome of [SyncRun.apply]. */
    public fun outcome(result: ApplyResult): ApplyOutcomeText = when (result) {
        is ApplyResult.Applied -> ApplyOutcomeText(
            "notification.sync.applied",
            listOf(countsText(result.counts), duration(result.millis), result.undoFile.toString()),
            OutcomeSeverity.INFO,
        )
        is ApplyResult.Changed -> ApplyOutcomeText("notification.sync.changed", emptyList(), OutcomeSeverity.WARNING)
        ApplyResult.LockTimeout -> ApplyOutcomeText("notification.sync.lock.timeout", emptyList(), OutcomeSeverity.WARNING)
        is ApplyResult.CommitUncertain -> ApplyOutcomeText(
            "error.sync.commit.uncertain", listOf(result.undoPath.toString()), OutcomeSeverity.ERROR,
        )
    }

    private fun countsText(counts: Map<String, TableCounts>): String = counts.entries.joinToString("; ") { (table, c) ->
        "$table +${c.inserts} ~${c.updates} -${c.deletes}"
    }

    /** Below one second the duration is in milliseconds with its unit (`850 ms`), else seconds with one decimal (`1.2 s`). */
    private fun duration(millis: Long): String =
        if (millis < 1000) "$millis ms" else String.format(Locale.ROOT, "%.1f s", millis / 1000.0)
}
