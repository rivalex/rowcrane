package dev.rowcrane.engine.core

/**
 * Receives result rows one at a time, so result sets are never loaded fully in memory.
 */
public fun interface RowSink {
    public fun accept(row: List<Any?>)
}

/**
 * An open session on a [Target]. Implementations are provided by the host:
 * a DataGrip remote connection (sync, DDL, introspection) or a direct JDBC connection (dump, restore).
 */
public interface DbSession : AutoCloseable {
    public val target: Target
    public val serverVersion: Version

    /**
     * Executes a read query and streams every row to [sink].
     * SQL arrays reach the sink as `List<Any?>`, nested arrays as nested lists.
     */
    public fun query(sql: String, params: List<Any?> = emptyList(), sink: RowSink)
}

/**
 * Opens sessions on targets. The engine never knows which transport backs a session.
 */
public fun interface ConnectionFactory {
    public fun open(target: Target): DbSession
}
