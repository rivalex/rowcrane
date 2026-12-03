package dev.rowcrane.engine.core

/**
 * Server version, compared numerically component by component.
 */
public data class Version(
    public val major: Int,
    public val minor: Int = 0,
    public val patch: Int = 0,
) : Comparable<Version> {

    init {
        require(major >= 0 && minor >= 0 && patch >= 0) { "Version components must be non-negative: $major.$minor.$patch" }
    }

    override fun compareTo(other: Version): Int =
        compareValuesBy(this, other, Version::major, Version::minor, Version::patch)

    override fun toString(): String = "$major.$minor.$patch"

    public companion object {
        private val LEADING_VERSION = Regex("""^(\d+)(?:\.(\d+))?(?:\.(\d+))?""")

        /**
         * Parses the leading numeric part of a server version string.
         *
         * Accepts the values returned by PostgreSQL `SHOW server_version` (e.g. `18.0`, `16.4 (Debian 16.4-1)`)
         * and MySQL `SELECT VERSION()` (e.g. `8.0.36-0ubuntu0.22.04.1`, `5.7.44-log`).
         *
         * @throws IllegalArgumentException when the string does not start with a number.
         */
        public fun parse(text: String): Version {
            val match = LEADING_VERSION.find(text.trim())
                ?: throw IllegalArgumentException("Unrecognized server version: '$text'")
            val (major, minor, patch) = match.destructured
            return Version(
                major = major.toInt(),
                minor = minor.ifEmpty { "0" }.toInt(),
                patch = patch.ifEmpty { "0" }.toInt(),
            )
        }
    }
}
