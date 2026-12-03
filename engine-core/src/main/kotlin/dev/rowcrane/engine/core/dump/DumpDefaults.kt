package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef

/** Defaults offered the first time a dump dialog is opened for a data source. */
public object DumpDefaults {
    /** The application properties key of the saved list of default tables without data. */
    public const val SETTING_KEY: String = "dev.rowcrane.dump.default.excluded"

    /** Tables whose data is offered as left out until the setting is saved: sessions, cache, queue and failed jobs. */
    public val DEFAULT_DATA_EXCLUDED: Set<String> =
        setOf("sessions", "cache", "cache_locks", "jobs", "job_batches", "failed_jobs")

    /**
     * The table names of the saved [text], one per line, trimmed, blank lines dropped. A null [text] (never saved)
     * gives [DEFAULT_DATA_EXCLUDED]; an empty or blank text gives the empty set.
     */
    public fun parseNames(text: String?): Set<String> {
        if (text == null) return DEFAULT_DATA_EXCLUDED
        return text.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    /** The text to save for [names]: sorted, one per line. */
    public fun encodeNames(names: Set<String>): String = names.sorted().joinToString("\n")

    /** The tables of [tables] whose name is in [names] (exact match), in any schema. */
    public fun dataExcludedFirstTime(
        tables: List<TableRef>,
        names: Set<String> = DEFAULT_DATA_EXCLUDED,
    ): Set<TableRef> = tables.filter { it.name in names }.toSet()
}
