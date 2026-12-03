package dev.rowcrane.engine.core.sync

/** How a [MaskRule] picks what to mask. */
public enum class MaskMatch {
    /** The column name holds the rule text. */
    CONTAINS,

    /** The column name is equal to the rule text. */
    EXACT,

    /** Every value of the table's rows, the key included: the column is not used and the table must be named. */
    WHOLE_ROW,
}

/**
 * One masking rule. [table] null or blank means any table. There is no validation here: the settings table holds rules
 * while they are being typed, see [MaskRules.problems].
 */
public data class MaskRule(val table: String?, val match: MaskMatch, val column: String)

/** What is wrong with a [MaskRule] that cannot be applied. */
public enum class MaskRuleProblem { BLANK_COLUMN, WHOLE_ROW_WITHOUT_TABLE, CONTROL_CHARACTER }

/**
 * What a file written from row data must not show in clear. Matching is by name, ignoring case: it cannot see the
 * content, so it errs on the side of masking.
 */
public class MaskRules(public val rules: List<MaskRule>) {

    /** True when [table] is masked as a whole, or a rule of that table (or of any table) matches the name [column]. */
    public fun column(table: String, column: String): Boolean {
        if (wholeRow(table)) return true
        val name = column.lowercase()
        return rules.any { rule ->
            val text = rule.column.trim().lowercase()
            text.isNotEmpty() && appliesTo(rule, table) && when (rule.match) {
                MaskMatch.CONTAINS -> text in name
                MaskMatch.EXACT -> text == name
                MaskMatch.WHOLE_ROW -> false
            }
        }
    }

    /** A table whose rows are secrets as a whole, key included: a Laravel session id opens the session. */
    public fun wholeRow(table: String): Boolean =
        rules.any { it.match == MaskMatch.WHOLE_ROW && !it.table.isNullOrBlank() && appliesTo(it, table) }

    /**
     * True when the key field of a row of [table] must be masked as a whole: the table is masked whole, or any of the
     * [keyColumns] matches a rule, so a composite key does not reveal part of a secret.
     */
    public fun key(table: String, keyColumns: List<String>): Boolean =
        wholeRow(table) || keyColumns.any { column(table, it) }

    private fun appliesTo(rule: MaskRule, table: String): Boolean =
        rule.table.isNullOrBlank() || rule.table.trim().lowercase() == table.lowercase()

    public companion object {

        /** The text written in place of a masked value. */
        public const val MASK: String = "[masked]"

        /** The application-level setting that holds the encoded rules. */
        public const val SETTING_KEY: String = "dev.rowcrane.mask.rules"

        /**
         * The rules used while the user has never saved the list: names taken from Laravel applications, the session
         * rows, the cache value and the options of a job batch.
         */
        public val DEFAULTS: MaskRules = MaskRules(
            listOf(
                "password", "passwd", "secret", "token", "credential", "recovery_code", "api_key", "apikey",
                "private_key", "privatekey", "payload",
            ).map { MaskRule(null, MaskMatch.CONTAINS, it) } + listOf(
                MaskRule("sessions", MaskMatch.WHOLE_ROW, ""),
                MaskRule("cache", MaskMatch.EXACT, "value"),
                MaskRule("job_batches", MaskMatch.EXACT, "options"),
            ),
        )

        /** The index and the problem of each rule that cannot be applied. */
        public fun problems(rules: List<MaskRule>): List<Pair<Int, MaskRuleProblem>> {
            val found = ArrayList<Pair<Int, MaskRuleProblem>>()
            rules.forEachIndexed { index, rule ->
                // A TAB or a line break would make the stored line unreadable and drop the rule.
                if ((rule.table.orEmpty() + rule.column).any { it == '\t' || it == '\r' || it == '\n' }) {
                    found.add(index to MaskRuleProblem.CONTROL_CHARACTER)
                } else if (rule.match == MaskMatch.WHOLE_ROW) {
                    if (rule.table.isNullOrBlank()) found.add(index to MaskRuleProblem.WHOLE_ROW_WITHOUT_TABLE)
                } else if (rule.column.isBlank()) {
                    found.add(index to MaskRuleProblem.BLANK_COLUMN)
                }
            }
            return found
        }

        /** One line per rule: the table, the match and the column separated by a TAB; the table is empty for any. */
        public fun encode(rules: List<MaskRule>): String =
            rules.joinToString("\n") { "${it.table.orEmpty()}\t${it.match.name}\t${it.column}" }

        /**
         * The rules of an encoded text. Null (never saved) gives [DEFAULTS]; an empty text gives no rules. A line without
         * exactly three fields or with an unknown match is skipped; the fields are trimmed.
         */
        public fun parse(text: String?): MaskRules {
            if (text == null) return DEFAULTS
            val rules = ArrayList<MaskRule>()
            for (line in text.lines()) {
                val fields = line.split('\t')
                if (fields.size != 3) continue
                val match = MaskMatch.entries.firstOrNull { it.name == fields[1].trim() } ?: continue
                rules.add(MaskRule(fields[0].trim().ifEmpty { null }, match, fields[2].trim()))
            }
            return MaskRules(rules)
        }
    }
}
