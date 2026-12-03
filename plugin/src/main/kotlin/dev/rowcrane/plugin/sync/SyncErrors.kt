package dev.rowcrane.plugin.sync

import dev.rowcrane.engine.core.sync.SyncFailures
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.datagrip.ConnectionNotEstablishedException
import dev.rowcrane.plugin.direct.DirectConnectionException

/**
 * The user-visible text of a sync failure. The engine types are mapped in the engine ([SyncFailures]):
 * a driver message can carry row values and is never shown.
 */
internal object SyncErrors {
    fun describe(e: Throwable, dataSourceName: String, targetName: String): String = when (e) {
        is DirectConnectionException -> e.message.orEmpty()
        is ConnectionNotEstablishedException -> e.message
        else -> SyncFailures.failure(e, dataSourceName, targetName).let {
            RowcraneBundle.message(it.key, *it.args.toTypedArray())
        }
    }
}
