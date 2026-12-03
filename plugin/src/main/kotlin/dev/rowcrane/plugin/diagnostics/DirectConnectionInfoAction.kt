package dev.rowcrane.plugin.diagnostics

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.direct.DirectAccessPolicy
import dev.rowcrane.engine.core.direct.TlsReport
import dev.rowcrane.engine.mysql.MysqlDirect
import dev.rowcrane.engine.postgres.PostgresDirect
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.TargetMapping
import dev.rowcrane.plugin.direct.DirectConnectionCancelledException
import dev.rowcrane.plugin.direct.DirectConnectionException
import dev.rowcrane.plugin.direct.DirectSessionFactory
import java.sql.Connection
import java.sql.SQLException

/**
 * Opens a direct JDBC connection to the selected PostgreSQL or MySQL data source and reports the engine,
 * whether every host is local, the effective encryption, where the SSL settings come from, the server version and
 * the TLS in use. The text holds no host name, user name or property value.
 */
class DirectConnectionInfoAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && selectedTarget(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val target = selectedTarget(e) ?: return
        InfoTask(project, target).queue()
    }

    private fun selectedTarget(e: AnActionEvent): Target? =
        DataSourceResolver.fromEvent(e).singleOrNull()?.let { TargetMapping.targetOf(it) }

    private class InfoTask(
        private val project: Project,
        private val target: Target,
    ) : Task.Backgroundable(project, RowcraneBundle.message("task.direct.info.title"), true) {

        override fun run(indicator: ProgressIndicator) {
            try {
                DirectSessionFactory(project).openConnection(target).use { direct ->
                    indicator.checkCanceled()
                    val spec = direct.spec
                    val version = direct.connection.metaData.databaseProductVersion.orEmpty()
                    val tls = tlsVersion(direct.connection, target.engine)
                    RowcraneNotifier.info(
                        project,
                        RowcraneBundle.message(
                            "notification.direct.info",
                            target.displayName,
                            target.engine.name,
                            RowcraneBundle.message(
                                if (spec.hosts.all(DirectAccessPolicy::isLocal)) {
                                    "notification.direct.info.yes"
                                } else {
                                    "notification.direct.info.no"
                                },
                            ),
                            spec.encryption.name,
                            spec.sslSource.name,
                            version,
                            when (val report = TlsReport.of(tls, spec.encryption)) {
                                is TlsReport.Seen -> if (report.version.isBlank()) {
                                    RowcraneBundle.message("notification.direct.info.tls.yes.noversion")
                                } else {
                                    RowcraneBundle.message("notification.direct.info.tls.yes", report.version)
                                }
                                TlsReport.EndsBeforeServer -> RowcraneBundle.message("notification.direct.info.tls.before.server")
                                TlsReport.None -> RowcraneBundle.message("notification.direct.info.no")
                            },
                        ),
                    )
                }
            } catch (ex: DirectConnectionCancelledException) {
                RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
            } catch (ex: DirectConnectionException) {
                val message = ex.message ?: ex.toString()
                if (ex.refusal) RowcraneNotifier.warning(project, message) else RowcraneNotifier.error(project, message)
            } catch (ex: SQLException) {
                RowcraneNotifier.error(
                    project,
                    RowcraneBundle.message("error.direct.info.failed", target.displayName, ex.sqlState ?: "-"),
                )
            }
        }

        override fun onCancel() {
            RowcraneNotifier.info(project, RowcraneBundle.message("notification.task.cancelled", title))
        }

        /**
         * The TLS protocol version of the session, or null when it is not encrypted. PostgreSQL answers a row
         * `ssl`, `version`; MySQL answers a row `Ssl_version`, value.
         */
        private fun tlsVersion(connection: Connection, engine: Engine): String? = when (engine) {
            Engine.POSTGRESQL -> connection.createStatement().use { st ->
                st.executeQuery(PostgresDirect.TLS_QUERY).use { rs ->
                    if (rs.next()) PostgresDirect.tlsVersion(rs.getObject("ssl"), rs.getObject("version")) else null
                }
            }
            Engine.MYSQL -> connection.createStatement().use { st ->
                st.executeQuery(MysqlDirect.TLS_QUERY).use { rs ->
                    if (rs.next()) MysqlDirect.tlsVersion(rs.getObject(2)) else null
                }
            }
        }
    }
}
