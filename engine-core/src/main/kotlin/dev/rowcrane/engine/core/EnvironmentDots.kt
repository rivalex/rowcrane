package dev.rowcrane.engine.core

/**
 * A colour the user can pick for an environment tag: the colours of the IDE's data source palette, in its order. [rgb]
 * is the fallback colour of the flat dot, used only when the IDE palette cannot be read.
 */
public enum class EnvironmentDot(public val rgb: Int) {
    BLUE(0x548AF7),
    TEAL(0x21A39F),
    GREEN(0x5FB865),
    YELLOW(0xE6B53D),
    ORANGE(0xE08855),
    RED(0xDB5C5C),
    PURPLE(0x9A6CE0),
    GRAY(0x8C8C8C),
}

/** Rules for the dot shown next to a data source: defaults, decoding of a stored choice, particle text. */
public object EnvironmentDots {
    /** Default dot of a tag, or null when nothing is shown (the tag is UNKNOWN). */
    public fun default(environment: Environment): EnvironmentDot? =
        when (environment) {
            Environment.PRODUCTION -> EnvironmentDot.RED
            Environment.STAGING -> EnvironmentDot.ORANGE
            Environment.DEV -> EnvironmentDot.BLUE
            Environment.LOCAL -> EnvironmentDot.GREEN
            Environment.UNKNOWN -> null
        }

    /**
     * Dot for a stored choice: the enum value of that name, else the default of the tag.
     * Null for UNKNOWN whatever is stored.
     */
    public fun decode(stored: String?, environment: Environment): EnvironmentDot? {
        if (environment == Environment.UNKNOWN) return null
        val chosen = EnvironmentDot.entries.firstOrNull { it.name == stored }
        return chosen ?: default(environment)
    }

    /**
     * Text particle shown after the node name in the Database tree: the label, then an en space (U+2002). The tree
     * draws text only; the colour of a row there is the data source colour of the IDE, chosen by the user.
     */
    public fun particle(label: String): String = label + " "
}
