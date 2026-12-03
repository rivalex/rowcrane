package dev.rowcrane.plugin.dump

import java.util.Properties

private const val RESOURCE = "/rowcrane-version.properties"

/** The plugin version, read from the resource the build generates; `unknown` when the resource is missing. */
internal object RowcraneVersion {
    val value: String by lazy {
        RowcraneVersion::class.java.getResourceAsStream(RESOURCE)?.use { stream ->
            Properties().apply { load(stream) }.getProperty("version")?.takeIf { it.isNotBlank() }
        } ?: "unknown"
    }
}
