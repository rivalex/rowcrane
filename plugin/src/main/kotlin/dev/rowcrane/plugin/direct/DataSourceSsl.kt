package dev.rowcrane.plugin.direct

import com.intellij.database.dataSource.LocalDataSource
import dev.rowcrane.engine.core.direct.SslMode
import dev.rowcrane.engine.core.direct.SslSettings

/**
 * Reads the SSL tab of a data source. The mapping to driver settings lives in the engine modules.
 */
object DataSourceSsl {
    fun of(local: LocalDataSource): SslSettings {
        val cfg = local.sslCfg ?: return SslSettings.NONE
        return SslSettings(
            enabled = cfg.myEnabled,
            mode = cfg.myMode.let { m -> SslMode.entries.firstOrNull { it.name == m.name } },
            caPath = cfg.myCaCertPath.takeUnless { it.isNullOrBlank() },
            clientCertPath = cfg.myClientCertPath.takeUnless { it.isNullOrBlank() },
            clientKeyPath = cfg.myClientKeyPath.takeUnless { it.isNullOrBlank() },
        )
    }
}
