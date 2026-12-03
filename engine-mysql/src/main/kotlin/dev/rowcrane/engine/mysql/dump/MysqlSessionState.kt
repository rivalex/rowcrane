package dev.rowcrane.engine.mysql.dump

import java.sql.Connection
import java.sql.SQLException
import java.sql.Types

/**
 * What a restore changes on the caller's connection and puts back in every outcome: the catalog, auto-commit and the
 * session variables the dump's `SET` lines and the restore itself set (`time_zone`, `sql_mode`, `foreign_key_checks`,
 * `unique_checks` and the `SET NAMES` group).
 */
internal class MysqlSessionState private constructor(
    private val catalog: String?,
    private val autoCommit: Boolean,
    private val text: Map<String, String?>,
    private val flags: Map<String, Int>,
) {

    /**
     * Puts the saved state back. Every step is tried even when an earlier one fails, and a failure is ignored: the
     * outcome of the restore is the one reported, and a connection that cannot be restored fails for its owner. A
     * connection that had no catalog keeps the one the restore used: JDBC has no way to unset it.
     */
    fun restore(connection: Connection) {
        attempt { if (catalog != null && connection.catalog != catalog) connection.catalog = catalog }
        for ((name, value) in text) {
            attempt {
                connection.prepareStatement("SET @@session.$name = ?").use { st ->
                    if (value == null) st.setNull(1, Types.VARCHAR) else st.setString(1, value)
                    st.execute()
                }
            }
        }
        for ((name, value) in flags) {
            attempt { connection.prepareStatement("SET @@session.$name = ?").use { st -> st.setInt(1, value); st.execute() } }
        }
        attempt { if (connection.autoCommit != autoCommit) connection.autoCommit = autoCommit }
    }

    private fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (_: SQLException) {
            // See restore.
        }
    }

    companion object {
        // The names are constants: they are never built from a value. The character set variables come before the
        // collation, which must belong to the connection's character set.
        private val TEXT = listOf(
            "time_zone", "sql_mode", "character_set_client", "character_set_connection", "character_set_results", "collation_connection",
        )
        private val FLAGS = listOf("foreign_key_checks", "unique_checks", "lock_wait_timeout")

        fun save(connection: Connection): MysqlSessionState {
            val sql = "SELECT " + (TEXT + FLAGS).joinToString(", ") { "@@session.$it" }
            return connection.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    rs.next()
                    val text = LinkedHashMap<String, String?>()
                    TEXT.forEachIndexed { i, name -> text[name] = rs.getString(i + 1) }
                    val flags = LinkedHashMap<String, Int>()
                    FLAGS.forEachIndexed { i, name -> flags[name] = rs.getInt(TEXT.size + i + 1) }
                    MysqlSessionState(connection.catalog, connection.autoCommit, text, flags)
                }
            }
        }
    }
}
