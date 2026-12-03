package dev.rowcrane.engine.core

/**
 * Rules for colouring a data source with the colour of its environment tag, through the data source colour of the IDE.
 * The colour ids are the names of the IDE's own muted, theme-aware palette, never a bright RGB value. A colour the user
 * chose by hand is never replaced: Rowcrane changes only a data source with no colour or with the colour it set itself.
 */
public object EnvironmentColours {
    /** What to do with the data source colour of the IDE. */
    public sealed interface Change {
        /** Leave the colour as it is. */
        public data object Keep : Change

        /** Set the colour to [id] and remember it as set by Rowcrane. */
        public data class Set(public val id: String) : Change

        /** Remove the colour Rowcrane had set and forget it. */
        public data object Clear : Change
    }

    /** The IDE's "No Color" marker: the default state of a data source, shown as "No Color (Current)". */
    public const val NO_COLOUR: String = "-"

    /** The name, in the IDE palette, of the colour that stands for [dot]. */
    public fun ideColour(dot: EnvironmentDot): String = when (dot) {
        EnvironmentDot.BLUE -> "blue"
        EnvironmentDot.TEAL -> "teal"
        EnvironmentDot.GREEN -> "green"
        EnvironmentDot.YELLOW -> "yellow"
        EnvironmentDot.ORANGE -> "orange"
        EnvironmentDot.RED -> "red"
        EnvironmentDot.PURPLE -> "violet"
        EnvironmentDot.GRAY -> "gray"
    }

    /**
     * The change for one data source.
     *
     * @param enabled the setting "colour data sources" is on.
     * @param declared the colour id the IDE holds for the data source; null, empty or [NO_COLOUR] when it has none.
     * @param owned the colour id Rowcrane set last time for it, or null when it set none.
     * @param wanted the IDE colour of its environment tag, or null for no tag.
     */
    public fun change(enabled: Boolean, declared: String?, owned: String?, wanted: String?): Change {
        // The IDE reports "no colour" either as an empty id or as its "No Color" marker "-", which is also the state of
        // every new data source and cannot be removed: both mean that the user chose no colour.
        val declared = declared?.takeIf { it.isNotEmpty() && it != NO_COLOUR }
        val ours = owned != null && declared == owned
        if (declared != null && !ours) return Change.Keep
        val target = if (enabled) wanted else null
        return when {
            target == null -> if (ours) Change.Clear else Change.Keep
            declared == target -> Change.Keep
            else -> Change.Set(target)
        }
    }
}
