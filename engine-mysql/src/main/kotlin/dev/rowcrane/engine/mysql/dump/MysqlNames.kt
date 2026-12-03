package dev.rowcrane.engine.mysql.dump

import java.sql.Connection

/**
 * How a target server compares the names of databases and tables. Every comparison of a name written in a dump with a
 * name of the target goes through [matcher]: the server stores and compares names in lower case when
 * `lower_case_table_names` is 1 and compares them without case when it is 2, so an exact comparison would miss or hit
 * the wrong table.
 */
internal object MysqlNames {

    /** The matcher of the server [connection] is connected to: exact when `@@lower_case_table_names` is 0, without case otherwise. */
    fun matcher(connection: Connection): (String, String) -> Boolean =
        forSetting(
            connection.createStatement().use { st -> st.executeQuery("SELECT @@lower_case_table_names").use { rs -> rs.next(); rs.getInt(1) } },
        )

    /** The matcher for a `lower_case_table_names` value of [lowerCaseTableNames]. */
    fun forSetting(lowerCaseTableNames: Int): (String, String) -> Boolean =
        if (lowerCaseTableNames == 0) { a, b -> a == b } else { a, b -> a.equals(b, ignoreCase = true) }
}
