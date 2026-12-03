package dev.rowcrane.plugin.direct

import dev.rowcrane.engine.core.direct.DirectSpec
import java.sql.Connection

/** An open direct JDBC connection and the spec it was opened with. Closing it closes the connection. */
class DirectConnection(val connection: Connection, val spec: DirectSpec) : AutoCloseable {
    override fun close() {
        connection.close()
    }
}

/** The user cancelled a dialog while a direct connection was being opened. */
class DirectConnectionCancelledException : RuntimeException("Direct connection cancelled")

/**
 * A direct connection cannot be opened. The message is user-visible and holds no password, user name or property value.
 *
 * @property refusal true when Rowcrane refuses on purpose (unsupported settings or access policy), not a failure.
 */
class DirectConnectionException(
    message: String,
    cause: Throwable? = null,
    val refusal: Boolean = false,
) : RuntimeException(message, cause)
