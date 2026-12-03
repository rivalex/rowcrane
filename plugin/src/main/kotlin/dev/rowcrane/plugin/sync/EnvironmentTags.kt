package dev.rowcrane.plugin.sync

import com.intellij.ide.util.PropertiesComponent
import dev.rowcrane.engine.core.Environment

/**
 * Environment tag of each data source, kept at application level under
 * `dev.rowcrane.environment.<data source id>`. A missing or unknown value reads as UNKNOWN.
 */
object EnvironmentTags {
    private const val KEY_PREFIX = "dev.rowcrane.environment."

    fun get(dataSourceId: String): Environment {
        val stored = PropertiesComponent.getInstance().getValue(KEY_PREFIX + dataSourceId) ?: return Environment.UNKNOWN
        return Environment.entries.firstOrNull { it.name == stored } ?: Environment.UNKNOWN
    }

    /** UNKNOWN unsets the key. */
    fun set(dataSourceId: String, environment: Environment) {
        val properties = PropertiesComponent.getInstance()
        if (environment == Environment.UNKNOWN) {
            properties.unsetValue(KEY_PREFIX + dataSourceId)
        } else {
            properties.setValue(KEY_PREFIX + dataSourceId, environment.name)
        }
    }
}
