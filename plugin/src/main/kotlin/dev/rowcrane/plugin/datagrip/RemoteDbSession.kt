package dev.rowcrane.plugin.datagrip

import com.intellij.database.dataSource.DatabaseConnection
import com.intellij.database.util.GuardedRef
import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.RowSink
import dev.rowcrane.engine.core.SqlValues
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.Version

private const val FETCH_SIZE = 1000

/**
 * A [DbSession] over a DataGrip remote connection. Closing the session closes the guarded connection reference.
 *
 * [queryTimeoutSeconds] bounds every query: 0 means no timeout. A timed-out query throws the driver's exception
 * and the session stays usable.
 */
class RemoteDbSession(
    override val target: Target,
    private val ref: GuardedRef<DatabaseConnection>,
    private val queryTimeoutSeconds: Int = 0,
) : DbSession {

    init {
        require(queryTimeoutSeconds >= 0) { "queryTimeoutSeconds must be >= 0" }
    }

    override val serverVersion: Version by lazy {
        Version.parse(ref.get().remoteConnection.metaData.databaseProductVersion)
    }

    override fun query(sql: String, params: List<Any?>, sink: RowSink) {
        require(params.isEmpty()) { "Query parameters are not supported yet" }
        val connection = ref.get().remoteConnection
        // The PostgreSQL driver streams with the fetch size only when autocommit is off.
        val previousAutoCommit = connection.autoCommit
        if (previousAutoCommit) connection.setAutoCommit(false)
        var failure: Throwable? = null
        // Close actions of the opened statement and result set, in the order they must run.
        var closeResultSet: (() -> Unit)? = null
        var closeStatement: (() -> Unit)? = null
        try {
            val statement = connection.createStatement()
            closeStatement = { statement.close() }
            statement.setFetchSize(FETCH_SIZE)
            if (queryTimeoutSeconds > 0) statement.setQueryTimeout(queryTimeoutSeconds)
            val resultSet = statement.executeQuery(sql)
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
                cleanup { connection.setAutoCommit(true) }
            }
            if (failure == null) cleanupFailure?.let { throw it }
        }
    }

    override fun close() {
        ref.close()
    }
}
