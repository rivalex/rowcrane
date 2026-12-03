package dev.rowcrane.plugin.datagrip

import dev.rowcrane.plugin.RowcraneBundle

/**
 * DataGrip could not establish the connection to a data source.
 *
 * @property targetDisplayName name of the target shown to the user.
 */
class ConnectionNotEstablishedException(val targetDisplayName: String) : RuntimeException() {
    override val message: String
        get() = RowcraneBundle.message("error.connection.not.established", targetDisplayName)
}
