package dev.rowcrane.engine.core

import java.sql.Connection

private const val FETCH_SIZE = 1000

/**
 * A [DbSession] over a direct JDBC [Connection]. Closing the session closes the connection.
 *
 * [queryTimeoutSeconds] bounds every query: 0 means no timeout. A timed-out query throws the driver's
 * [java.sql.SQLException] and the session stays usable.
 */
public class JdbcDbSession(
    override val target: Target,
    private val connection: Connection,
    private val queryTimeoutSeconds: Int = 0,
) : DbSession {

    init {
        require(queryTimeoutSeconds >= 0) { "queryTimeoutSeconds must be >= 0" }
    }

    override val serverVersion: Version by lazy {
        Version.parse(connection.metaData.databaseProductVersion)
    }

    override fun query(sql: String, params: List<Any?>, sink: RowSink) {
        // The PostgreSQL driver streams with the fetch size only when autocommit is off.
        val previousAutoCommit = connection.autoCommit
        if (previousAutoCommit) connection.autoCommit = false
        var failure: Throwable? = null
        // Close actions of the opened statement and result set, in the order they must run.
        var closeResultSet: (() -> Unit)? = null
        var closeStatement: (() -> Unit)? = null
        try {
            val statement = connection.prepareStatement(sql)
            closeStatement = { statement.close() }
            statement.fetchSize = FETCH_SIZE
            if (queryTimeoutSeconds > 0) statement.queryTimeout = queryTimeoutSeconds
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            val resultSet = statement.executeQuery()
            closeResultSet = { resultSet.close() }
            val columnCount = resultSet.metaData.columnCount
            while (resultSet.next()) {
                sink.accept(List(columnCount) { SqlValues.normalize(resultSet.getObject(it + 1)) })
            }
        } catch (e: Throwable) {
            failure = e
            throw e
        } finally {
            // Fixed order: result set, statement, rollback, autocommit restore. A failing step never skips the next.
            var cleanupFailure: Throwable? = failure
            fun cleanup(action: () -> Unit) {
                try {
                    action()
                } catch (e: Throwable) {
                    val first = cleanupFailure
                    if (first == null) cleanupFailure = e else first.addSuppressed(e)
                }
            }
            closeResultSet?.let { cleanup(it) }
            closeStatement?.let { cleanup(it) }
            if (previousAutoCommit) {
                // The query writes nothing: rollback ends the read transaction this call opened.
                cleanup { connection.rollback() }
                cleanup { connection.autoCommit = true }
            }
            if (failure == null) cleanupFailure?.let { throw it }
        }
    }

    override fun close() {
        connection.close()
    }
}
