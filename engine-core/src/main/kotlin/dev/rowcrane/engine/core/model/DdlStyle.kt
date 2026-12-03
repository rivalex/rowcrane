package dev.rowcrane.engine.core.model

/**
 * How much of the definition a DDL renderer writes.
 */
public enum class DdlStyle {
    /** Omits only what is identical by definition, and quotes identifiers only where required. */
    CLEAN,

    /** Writes every clause explicitly and quotes every identifier. */
    FULL,
}
