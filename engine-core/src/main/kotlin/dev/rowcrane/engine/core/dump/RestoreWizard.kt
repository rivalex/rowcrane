package dev.rowcrane.engine.core.dump

/** The steps of the restore wizard, in order. */
public enum class RestoreStep { DUMP, TARGET, CHECK }

/** The rules of the restore wizard: step order, when Next is enabled, when the file is read and checked again. */
public object RestoreWizard {
    /** The step after [step], or null on the last one. */
    public fun next(step: RestoreStep): RestoreStep? = RestoreStep.entries.getOrNull(step.ordinal + 1)

    /** The step before [step], or null on the first one. */
    public fun previous(step: RestoreStep): RestoreStep? = RestoreStep.entries.getOrNull(step.ordinal - 1)

    /** True when [step] is the last one: its forward button is Restore. */
    public fun isLast(step: RestoreStep): Boolean = next(step) == null

    /**
     * True when the choice of the target step is complete: a name that is not blank for a new database, a database
     * that is not null or blank for the other modes.
     */
    public fun choiceComplete(mode: RestoreMode, newName: String, database: String?): Boolean = when (mode) {
        RestoreMode.NEW_DATABASE -> newName.isNotBlank()
        RestoreMode.EMPTY_DATABASE, RestoreMode.REPLACE_TABLES -> !database.isNullOrBlank()
    }

    /**
     * True when the forward button of [step] is enabled. On the dump step a file must be named ([fileNamed]): Next reads
     * it. On the target step a read-only data source blocks it; on the
     * check step the shown check must be the check of the [current] choice and have no blocker.
     */
    public fun canAdvance(
        step: RestoreStep,
        fileNamed: Boolean,
        readOnly: Boolean,
        choiceComplete: Boolean,
        checked: CheckedChoice?,
        current: CheckedChoice,
        blockers: List<RestoreBlocker>?,
    ): Boolean = when (step) {
        RestoreStep.DUMP -> fileNamed
        RestoreStep.TARGET -> !readOnly && choiceComplete
        RestoreStep.CHECK -> !readOnly && RestoreUiRules.canConfirm(checked, current, blockers)
    }

    /**
     * True when the dump file at [path] must be read: no file was read yet ([readPath] null), another path is given,
     * or the stamp differs from the one taken at the read or cannot be read ([currentStamp] null).
     */
    public fun mustRead(path: String, readPath: String?, readStamp: FileStamp?, currentStamp: FileStamp?): Boolean =
        readPath == null || path != readPath || readStamp == null || currentStamp == null || currentStamp != readStamp

    /** True when the check must run: unless the shown check [checked] is the check of the [current] choice. */
    public fun mustCheck(checked: CheckedChoice?, current: CheckedChoice): Boolean = checked != current

    /** The folder where the file chooser starts: the [remembered] dump folder when not blank, else [home]. */
    public fun startFolder(remembered: String?, home: String): String =
        if (remembered.isNullOrBlank()) home else remembered
}
