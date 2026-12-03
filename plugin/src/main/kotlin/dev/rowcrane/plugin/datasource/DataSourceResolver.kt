package dev.rowcrane.plugin.datasource

import com.intellij.database.dataSource.DataSourceStorage
import com.intellij.database.model.DasObject
import com.intellij.database.model.ObjectKind
import com.intellij.database.psi.DbDataSource
import com.intellij.database.psi.DbElement
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.TableRef

/**
 * Resolves the data sources and tables selected in the Database tool window.
 */
object DataSourceResolver {
    fun resolve(project: Project, dbDataSource: DbDataSource, database: String?): ResolvedDataSource? {
        val id = dbDataSource.uniqueId
        val local = DataSourceStorage.getStorage(project).getDataSourceById(id)
            ?: DataSourceStorage.getProjectStorage(project).getDataSourceById(id)
        return local?.let { ResolvedDataSource(dbDataSource, it, database) }
    }

    /**
     * Name of the first node of kind DATABASE found walking up from [element] (included), or null.
     */
    fun databaseOf(element: DasObject): String? {
        var node: DasObject? = element
        while (node != null) {
            if (node.kind == ObjectKind.DATABASE) return node.name.takeIf { it.isNotBlank() }
            node = node.dasParent
        }
        return null
    }

    /**
     * Name of the first node of kind SCHEMA found walking up from [element] (included), or null.
     */
    fun schemaOf(element: DasObject): String? {
        var node: DasObject? = element
        while (node != null) {
            if (node.kind == ObjectKind.SCHEMA) return node.name.takeIf { it.isNotBlank() }
            node = node.dasParent
        }
        return null
    }

    fun fromEvent(e: AnActionEvent): List<ResolvedDataSource> {
        val project = e.project ?: return emptyList()
        return selectedElements(e)
            .map { it.dataSource to databaseOf(it) }
            .distinctBy { (dataSource, database) -> dataSource.uniqueId to database }
            .mapNotNull { (dataSource, database) -> resolve(project, dataSource, database) }
    }

    fun selectedTables(e: AnActionEvent): List<Pair<ResolvedDataSource, TableRef>> {
        val project = e.project ?: return emptyList()
        return selectedElements(e)
            .filter { it.kind == ObjectKind.TABLE }
            .mapNotNull { element ->
                val resolved = resolve(project, element.dataSource, databaseOf(element)) ?: return@mapNotNull null
                val parent = element.dasParent
                val schema = if (parent?.kind == ObjectKind.SCHEMA) parent.name else null
                resolved to TableRef(schema, element.name)
            }
    }

    fun selectedElements(e: AnActionEvent): List<DbElement> =
        e.getData(LangDataKeys.PSI_ELEMENT_ARRAY).orEmpty().filterIsInstance<DbElement>()
}
