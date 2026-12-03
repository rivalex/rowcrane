package dev.rowcrane.engine.core.dump

/** The steps of the dump wizard, in order. */
public enum class DumpStep { SOURCE, TABLES, FILE }

/** The rules of the dump wizard: step order, when Next is enabled, when tables are read again. */
public object DumpWizard {
    /** The step after [step], or null on the last one. */
    public fun next(step: DumpStep): DumpStep? = DumpStep.entries.getOrNull(step.ordinal + 1)

    /** The step before [step], or null on the first one. */
    public fun previous(step: DumpStep): DumpStep? = DumpStep.entries.getOrNull(step.ordinal - 1)

    /** True when [step] is the last one: its forward button is Dump. */
    public fun isLast(step: DumpStep): Boolean = next(step) == null

    /** True when the forward button of [step] is enabled. */
    public fun canAdvance(
        step: DumpStep,
        databaseChosen: Boolean,
        tablesRead: Boolean,
        anyDumped: Boolean,
        fileReady: Boolean,
    ): Boolean = when (step) {
        DumpStep.SOURCE -> databaseChosen
        DumpStep.TABLES -> tablesRead && anyDumped
        DumpStep.FILE -> fileReady && tablesRead && anyDumped
    }

    /** True when the tables of the [chosen] database are not the ones already read ([readFor], null when none). */
    public fun mustReadTables(chosen: String, readFor: String?): Boolean = chosen != readFor

    /** True when the tree selection applies to the [chosen] database: only the one it was made in. */
    public fun selectionApplies(chosen: String, initial: String): Boolean = chosen == initial

    /** The databases to offer: [listed] when it holds [current], else [current] first and then [listed]. */
    public fun databases(listed: List<String>, current: String): List<String> =
        if (current in listed) listed else listOf(current) + listed
}
