package dev.rowcrane.plugin.datasource

import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.psi.DbDataSource

/**
 * A data source shown in the Database tool window paired with its configuration.
 * [database] is the selected database, or null when the selection is the data source itself.
 */
data class ResolvedDataSource(val dbDataSource: DbDataSource, val local: LocalDataSource, val database: String?)
