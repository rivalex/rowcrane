package dev.rowcrane.engine.core

/**
 * Environment tag assigned by Rowcrane to a data source.
 */
public enum class Environment {
    LOCAL,
    DEV,
    STAGING,
    PRODUCTION,
    UNKNOWN;

    /**
     * Whether production safeguards apply. UNKNOWN is treated as PRODUCTION by design.
     */
    public val requiresProductionSafeguards: Boolean
        get() = this == PRODUCTION || this == UNKNOWN
}

/**
 * Safety metadata attached to every target. The read-only flag is always read from the IDE data source.
 */
public data class SafetyMetadata(
    public val readOnly: Boolean,
    public val environment: Environment = Environment.UNKNOWN,
) {
    public val writable: Boolean
        get() = !readOnly
}

/**
 * A database endpoint the engine can open a session on.
 *
 * @property id stable identifier of the data source in the host (e.g. the DataGrip data source id).
 * @property displayName name shown to the user in banners and reports.
 * @property database database to open the session on; null means the data source's default database.
 */
public data class Target(
    public val id: String,
    public val displayName: String,
    public val engine: Engine,
    public val safety: SafetyMetadata,
    public val database: String? = null,
) {
    init {
        require(id.isNotBlank()) { "Target id must not be blank" }
        require(displayName.isNotBlank()) { "Target display name must not be blank" }
        require(database == null || database.isNotBlank()) { "Target database must be null or not blank" }
    }
}
