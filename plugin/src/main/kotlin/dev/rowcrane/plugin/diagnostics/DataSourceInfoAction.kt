package dev.rowcrane.plugin.diagnostics

import com.intellij.database.psi.DbElement
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.LangDataKeys
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datasource.DataSourceColor
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.TargetMapping

/**
 * Reports name, DBMS, engine, read-only flag and color of the selected data sources.
 */
class DataSourceInfoAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val elements = e.getData(LangDataKeys.PSI_ELEMENT_ARRAY).orEmpty()
        e.presentation.isEnabled = e.project != null && elements.any { it is DbElement }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        for (resolved in DataSourceResolver.fromEvent(e)) {
            val dbDataSource = resolved.dbDataSource
            val engine = TargetMapping.engineOf(dbDataSource.dbms)?.name
                ?: RowcraneBundle.message("notification.datasource.info.unsupported")
            val color = DataSourceColor.of(project, dbDataSource)
                ?.let { String.format("#%02X%02X%02X", it.red, it.green, it.blue) }
                ?: RowcraneBundle.message("notification.datasource.info.color.none")
            val displayName = resolved.database
                ?.let { RowcraneBundle.message("notification.datasource.info.name.database", dbDataSource.name, it) }
                ?: dbDataSource.name
            RowcraneNotifier.info(
                project,
                RowcraneBundle.message(
                    "notification.datasource.info",
                    displayName,
                    dbDataSource.dbms.name,
                    engine,
                    resolved.local.isReadOnly,
                    color,
                ),
            )
        }
    }
}
