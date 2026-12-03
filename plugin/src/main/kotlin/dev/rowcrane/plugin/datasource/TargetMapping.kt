package dev.rowcrane.plugin.datasource

import com.intellij.database.Dbms
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import dev.rowcrane.plugin.sync.EnvironmentTags

/**
 * Maps IDE data sources to engine targets. The environment tag is the one stored for the data source.
 */
object TargetMapping {
    fun engineOf(dbms: Dbms): Engine? = when (dbms) {
        Dbms.POSTGRES -> Engine.POSTGRESQL
        Dbms.MYSQL, Dbms.MYSQL_AURORA -> Engine.MYSQL
        else -> null
    }

    fun targetOf(resolved: ResolvedDataSource): Target? {
        val engine = engineOf(resolved.dbDataSource.dbms) ?: return null
        return Target(
            id = resolved.dbDataSource.uniqueId,
            displayName = resolved.dbDataSource.name,
            engine = engine,
            database = resolved.database,
            safety = SafetyMetadata(
                readOnly = resolved.local.isReadOnly,
                environment = EnvironmentTags.get(resolved.dbDataSource.uniqueId),
            ),
        )
    }
}
