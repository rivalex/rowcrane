package dev.rowcrane.plugin.sync

import com.intellij.database.dataSource.DataSourceSchemaMapping
import com.intellij.database.model.ObjectKind
import com.intellij.database.psi.DbDataSource
import com.intellij.database.psi.DbElement
import com.intellij.database.psi.DbPsiFacade
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.SyncDialogRules
import dev.rowcrane.engine.mysql.MysqlCatalog
import dev.rowcrane.engine.postgres.PostgresCatalog
import dev.rowcrane.plugin.datagrip.DataGripSessionFactory
import dev.rowcrane.plugin.datasource.DataSourceResolver

private const val CATALOG_TIMEOUT_SECONDS = 60

/**
 * The lists of the sync dialog, read on the DataGrip connection. Blocking: call them inside a progress,
 * never on the event dispatch thread.
 *
 * Databases and schemas are the objects DataGrip shows under the data source in the Database tree: the model of the
 * [DbDataSource], read through [DbPsiFacade] (public API). The server is read only when the model holds none
 * (schemas) or when [showAll] asks for it (databases); the rules are in [SyncDialogRules.listed] and
 * [SyncDialogRules.modelOrServer].
 */
internal object SyncCatalogs {

    /**
     * The databases of a PostgreSQL data source: the ones DataGrip shows, else the database of its URL; with [showAll],
     * the databases of the server too.
     */
    fun databases(project: Project, target: Target, showAll: Boolean): List<String> =
        SyncDialogRules.listed(modelNames(project, target, ObjectKind.DATABASE, null), urlDatabase(project, target), showAll) {
            serverDatabases(project, target)
        }

    /**
     * The schemas of the database of [target]. On MySQL a schema is a database: the ones DataGrip shows, else the default
     * database of the URL; with [showAll], the databases of the server too.
     */
    fun schemas(project: Project, target: Target, showAll: Boolean): List<String> = when (target.engine) {
        Engine.POSTGRESQL -> SyncDialogRules.modelOrServer(
            modelNames(project, target, ObjectKind.SCHEMA, target.database ?: urlDatabase(project, target)),
        ) {
            DataGripSessionFactory(project, CATALOG_TIMEOUT_SECONDS).open(target).use { PostgresCatalog.schemas(it) }
        }
        Engine.MYSQL -> SyncDialogRules.listed(
            modelNames(project, target, ObjectKind.SCHEMA, null) + modelNames(project, target, ObjectKind.DATABASE, null),
            urlDatabase(project, target),
            showAll,
        ) { serverDatabases(project, target) }
    }

    private fun serverDatabases(project: Project, target: Target): List<String> =
        DataGripSessionFactory(project, CATALOG_TIMEOUT_SECONDS).open(target).use {
            when (target.engine) {
                Engine.POSTGRESQL -> PostgresCatalog.databases(it)
                Engine.MYSQL -> MysqlCatalog.databases(it)
            }
        }

    private fun dataSourceOf(project: Project, target: Target): DbDataSource? =
        DbPsiFacade.getInstance(project).dataSources.firstOrNull { it.uniqueId == target.id }

    /** The database named in the URL of the data source [dataSource], if any. */
    fun urlDatabaseOf(project: Project, dataSource: DbDataSource): String? = ReadAction.computeBlocking<String?, RuntimeException> {
        SyncDialogRules.urlDatabase(DataSourceResolver.resolve(project, dataSource, null)?.local?.url)
    }

    /** The database named in the URL of the data source of [target], if any. */
    private fun urlDatabase(project: Project, target: Target): String? = ReadAction.computeBlocking<String?, RuntimeException> {
        val dataSource = dataSourceOf(project, target) ?: return@computeBlocking null
        SyncDialogRules.urlDatabase(DataSourceResolver.resolve(project, dataSource, null)?.local?.url)
    }

    /**
     * The names of the objects of [kind] that the model of the data source of [target] holds and that its "Schemas" scope
     * shows. With [inDatabase] the objects are searched below the DATABASE node of that name, else directly below the
     * data source.
     */
    private fun modelNames(project: Project, target: Target, kind: ObjectKind, inDatabase: String?): List<String> =
        ReadAction.computeBlocking<List<String>, RuntimeException> {
            val dataSource = dataSourceOf(project, target) ?: return@computeBlocking emptyList()
            val parent: DbElement = if (inDatabase == null) {
                dataSource
            } else {
                dataSource.getDasChildren(ObjectKind.DATABASE).firstOrNull { it.name == inDatabase } ?: return@computeBlocking emptyList()
            }
            val scope = DataSourceResolver.resolve(project, dataSource, null)?.local?.introspectionScope
            parent.getDasChildren(kind)
                .filter { scope == null || DataSourceSchemaMapping.isIntrospected(scope, it) }
                .map { it.name }.filter { it.isNotBlank() }.toList()
        }

    /** The tables of [schema], with their structure. */
    fun tables(project: Project, target: Target, schema: String): List<TableDef> =
        DataGripSessionFactory(project, CATALOG_TIMEOUT_SECONDS).open(target).use {
            SyncEngines.introspect(it, schema).schemas.firstOrNull { s -> s.name == schema }?.tables.orEmpty()
        }
}
