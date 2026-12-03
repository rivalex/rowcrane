package dev.rowcrane.engine.core.dump

/**
 * Thrown when the source holds object types a dump cannot reproduce.
 *
 * @property found names of every unsupported object.
 */
public class DumpUnsupportedException(public val found: List<String>) :
    RuntimeException("Dump stopped, unsupported objects: ${found.joinToString(", ")}")

/** Completeness rule: a dump never silently leaves objects out. */
public object Completeness {
    /** Throws [DumpUnsupportedException] listing every entry of [found] when it is not empty. */
    public fun check(found: List<String>) {
        if (found.isNotEmpty()) throw DumpUnsupportedException(found.toList())
    }
}
