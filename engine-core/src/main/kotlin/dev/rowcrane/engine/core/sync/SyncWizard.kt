package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.sync.SyncDialogRules.Blocked
import dev.rowcrane.engine.core.sync.SyncDialogRules.Problem

/** The steps of the sync wizard, in order. */
public enum class SyncStep { SOURCE, TARGET, TABLES, OPTIONS }

/** The rules of the sync wizard: step order, the step of each problem, when Next is enabled, the table filter. */
public object SyncWizard {
    /** The step after [step], or null on the last one. */
    public fun next(step: SyncStep): SyncStep? = SyncStep.entries.getOrNull(step.ordinal + 1)

    /** The step before [step], or null on the first one. */
    public fun previous(step: SyncStep): SyncStep? = SyncStep.entries.getOrNull(step.ordinal - 1)

    /** True when [step] is the last one: its forward button is Compare. */
    public fun isLast(step: SyncStep): Boolean = next(step) == null

    /** The step where [problem] is shown and fixed. */
    public fun stepOf(problem: Problem): SyncStep = when (problem) {
        Problem.NO_SOURCE_SCHEMA -> SyncStep.SOURCE
        Problem.NO_TARGET, Problem.TARGET_READ_ONLY, Problem.NO_TARGET_SCHEMA, Problem.SAME_TARGET -> SyncStep.TARGET
        Problem.NO_TABLE, Problem.NO_KEY -> SyncStep.TABLES
        Problem.NO_OPERATION -> SyncStep.OPTIONS
    }

    /** The first reason of [blocked] that belongs to [step], or null. */
    public fun blockedOn(step: SyncStep, blocked: List<Blocked>): Blocked? = blocked.firstOrNull { stepOf(it.problem) == step }

    /**
     * True when the forward button of [step] is enabled: no reason of [blocked] belongs to it or to an earlier step,
     * and, from the tables step on, no included row has a choice error ([choiceError]).
     */
    public fun canAdvance(step: SyncStep, blocked: List<Blocked>, choiceError: Boolean): Boolean {
        if (blocked.any { stepOf(it.problem) <= step }) return false
        return !(choiceError && step >= SyncStep.TABLES)
    }

    /** The [names] that contain [text], ignoring case; a blank text keeps them all. */
    public fun filter(names: List<String>, text: String): List<String> {
        val wanted = text.trim()
        return if (wanted.isEmpty()) names else names.filter { it.contains(wanted, ignoreCase = true) }
    }
}
