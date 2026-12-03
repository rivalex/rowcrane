package dev.rowcrane.plugin.dump

import dev.rowcrane.engine.core.dump.MessageText
import dev.rowcrane.plugin.RowcraneBundle

/**
 * The one place that turns an engine [MessageText] into the localized string. The engine builds every argument as a
 * string; a bundle text that formats its argument as a number (a choice format) needs a number, so the arguments of
 * those keys are converted here.
 */
internal object MessageTexts {
    /** Keys whose bundle text has a `{n,choice,...}` or `{n,number,...}` pattern. Add a key here when its text gets one. */
    private val NUMERIC_KEYS = setOf("dialog.restore.rows", "dialog.restore.rows.about")

    fun format(text: MessageText): String {
        val args: List<Any> = if (text.key in NUMERIC_KEYS) text.args.map { it.toLongOrNull() ?: it } else text.args
        return RowcraneBundle.message(text.key, *args.toTypedArray())
    }
}
