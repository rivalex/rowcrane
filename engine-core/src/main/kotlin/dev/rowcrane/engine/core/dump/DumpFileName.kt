package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.Environment
import java.time.ZonedDateTime

/** Why a dump file name template is refused. */
public enum class TemplateProblem {
    BLANK,
    PATH_SEPARATOR,
    UNKNOWN_TOKEN,

    /** The literal part has a control, format or `:*?"<>|` character, or the name would start with a dot. */
    INVALID_CHARACTER,
    NOT_SQL_GZ,
}

/**
 * File names of dumps, built from a template with tokens: `{connection}`, `{database}`, `{env}`, `{yyyy}`, `{mm}`
 * (month), `{dd}`, `{HH}`, `{MM}` (minute) and `{ss}`. A token value never adds a path separator, a control
 * character, a format character (bidi controls, zero width), a trailing dot or space or a leading dot, and the
 * template itself is a file name, not a path. A name whose stem, up to its first dot, is a
 * Windows device name gets an underscore after that part. An empty token value expands to an underscore.
 */
public object DumpFileName {
    /** Template used when the user has not chosen one. */
    public const val DEFAULT_TEMPLATE: String = "{database}_{connection}_{yyyy}{mm}{dd}-{HH}{MM}.sql.gz"

    internal const val SUFFIX: String = ".sql.gz"

    private val TOKENS = setOf("connection", "database", "env", "yyyy", "mm", "dd", "HH", "MM", "ss")
    private val TOKEN = Regex("\\{([^{}]*)}")
    private const val FORBIDDEN = ":*?\"<>|"
    private val RESERVED = Regex("(?i)CON|PRN|AUX|NUL|COM[1-9\u00B9\u00B2\u00B3]|LPT[1-9\u00B9\u00B2\u00B3]")

    /** Expands [template]; call [check] first, the result is only a valid name when it returns null. */
    public fun expand(
        template: String,
        connection: String,
        database: String,
        environment: Environment,
        at: ZonedDateTime,
    ): String = avoidDeviceName(TOKEN.replace(template) { match ->
        when (match.groupValues[1]) {
            "connection" -> sanitize(connection)
            "database" -> sanitize(database)
            "env" -> sanitize(environment.name.lowercase())
            "yyyy" -> pad(at.year, 4)
            "mm" -> pad(at.monthValue, 2)
            "dd" -> pad(at.dayOfMonth, 2)
            "HH" -> pad(at.hour, 2)
            "MM" -> pad(at.minute, 2)
            "ss" -> pad(at.second, 2)
            else -> match.value
        }
    })

    /** The problem of [template], or null when it can be used. */
    public fun check(template: String): TemplateProblem? {
        if (template.isBlank()) return TemplateProblem.BLANK
        if (template.any { it == '/' || it == '\\' }) return TemplateProblem.PATH_SEPARATOR
        if (TOKEN.findAll(template).any { it.groupValues[1] !in TOKENS }) return TemplateProblem.UNKNOWN_TOKEN
        val rest = TOKEN.replace(template, "")
        if (rest.contains('{') || rest.contains('}')) return TemplateProblem.UNKNOWN_TOKEN
        if (rest.codePoints().anyMatch { isForbidden(it) } || template.startsWith(".")) return TemplateProblem.INVALID_CHARACTER
        if (!template.endsWith(SUFFIX)) return TemplateProblem.NOT_SQL_GZ
        return null
    }

    /**
     * Replaces every separator, control character, format character (Unicode category `Cf`) and `:*?"<>|` of [value]
     * by `_`, a trailing dot or space too, and a leading `.` too. An empty [value] becomes `_`.
     */
    internal fun sanitize(value: String): String {
        if (value.isEmpty()) return "_"
        val replaced = buildString {
            value.codePoints().forEach { cp -> if (isForbidden(cp)) append('_') else appendCodePoint(cp) }
        }
        val trimmed = if (replaced.endsWith(".") || replaced.endsWith(" ")) replaced.dropLast(1) + "_" else replaced
        return if (trimmed.startsWith(".")) "_" + trimmed.substring(1) else trimmed
    }

    private fun isForbidden(cp: Int): Boolean =
        cp == '/'.code || cp == '\\'.code || Character.isISOControl(cp) || cp < 0x10000 && cp.toChar() in FORBIDDEN ||
            Character.getType(cp) == Character.FORMAT.toInt()

    /**
     * A name whose stem, before [SUFFIX], starts with a Windows device name (the part before its first `.`) gets `_`
     * appended to that part: Windows reads `CON.2026.sql.gz` as the device.
     */
    private fun avoidDeviceName(name: String): String {
        if (!name.endsWith(SUFFIX)) return name
        val stem = name.removeSuffix(SUFFIX)
        val device = stem.substringBefore('.')
        return if (RESERVED.matches(device)) device + "_" + stem.substring(device.length) + SUFFIX else name
    }

    internal fun pad(value: Int, width: Int): String = value.toString().padStart(width, '0')
}
