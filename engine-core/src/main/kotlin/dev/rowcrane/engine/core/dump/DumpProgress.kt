package dev.rowcrane.engine.core.dump

/** Receives the progress of a dump. */
public interface DumpProgress {
    /** A new phase starts, for example "structure" or "data". */
    public fun phase(name: String)

    /** Table number [index] of [total] (1-based) starts. */
    public fun table(name: String, index: Int, total: Int)

    /** [count] more rows were written. */
    public fun rows(count: Long)

    /** [count] more uncompressed bytes were written. */
    public fun bytes(count: Long)
}

/** Asked by a running dump whether the user cancelled it. */
public interface CancelToken {
    public val cancelled: Boolean

    public companion object {
        /** A token that is never cancelled. */
        public val never: CancelToken = object : CancelToken {
            override val cancelled: Boolean = false
        }
    }
}

/** Thrown by a dump that observed a cancelled [CancelToken]. The partial file has been deleted. */
public class DumpCancelledException : RuntimeException("Dump cancelled")
