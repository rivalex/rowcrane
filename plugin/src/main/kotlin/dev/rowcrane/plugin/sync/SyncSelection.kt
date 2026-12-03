package dev.rowcrane.plugin.sync

import com.intellij.database.model.ObjectKind
import com.intellij.database.psi.DbDataSource
import com.intellij.database.psi.DbElement
import com.intellij.openapi.actionSystem.AnActionEvent
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.sync.SyncDialogRules
import dev.rowcrane.engine.core.sync.TreeNode
import dev.rowcrane.engine.core.sync.TreeNodeKind
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.ResolvedDataSource
import dev.rowcrane.plugin.datasource.TargetMapping

/**
 * What the Database tree selection stands for: one data source of a supported engine with, optionally, a database, a
 * schema and tables of that schema. The scope rules are in [SyncDialogRules.scope]; the dialog presets from this.
 */
internal class SyncSelection(
    val resolved: ResolvedDataSource,
    val target: Target,
    val schema: String?,
    val tables: List<String>,
) {
    companion object {
        /** Null unless the selected nodes (data source, database, schema, table) stand for one scope. */
        fun of(e: AnActionEvent): SyncSelection? {
            val project = e.project ?: return null
            val elements = DataSourceResolver.selectedElements(e)
            val dataSource = elements.firstOrNull()?.dataSource ?: return null
            val engine = TargetMapping.engineOf(dataSource.dbms) ?: return null
            val nodes = elements.map { nodeOf(it) ?: return null }
            val scope = SyncDialogRules.scope(engine, nodes) ?: return null
            val resolved = DataSourceResolver.resolve(project, dataSource, scope.database) ?: return null
            val target = TargetMapping.targetOf(resolved) ?: return null
            return SyncSelection(resolved, target, scope.schema, scope.tables)
        }

        private fun nodeOf(element: DbElement): TreeNode? {
            val kind = when {
                element is DbDataSource -> TreeNodeKind.DATA_SOURCE
                element.kind == ObjectKind.DATABASE -> TreeNodeKind.DATABASE
                element.kind == ObjectKind.SCHEMA -> TreeNodeKind.SCHEMA
                element.kind == ObjectKind.TABLE -> TreeNodeKind.TABLE
                else -> return null
            }
            return TreeNode(
                kind,
                element.dataSource.uniqueId,
                DataSourceResolver.databaseOf(element),
                DataSourceResolver.schemaOf(element),
                element.name,
            )
        }
    }
}
