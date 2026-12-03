package dev.rowcrane.plugin.direct

import com.intellij.database.dataSource.DataSourceStorage
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import dev.rowcrane.engine.core.ConnectionFactory
import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.direct.AcceptedRisk
import dev.rowcrane.engine.core.direct.AccessDecision
import dev.rowcrane.engine.core.direct.ConfirmReason
import dev.rowcrane.engine.core.direct.CredentialFlow
import dev.rowcrane.engine.core.direct.CredentialFlowCancelledException
import dev.rowcrane.engine.core.direct.DirectAccessPolicy
import dev.rowcrane.engine.core.direct.DirectConfigException
import dev.rowcrane.engine.core.direct.DirectSpec
import dev.rowcrane.engine.core.direct.RefuseReason
import dev.rowcrane.engine.mysql.MysqlDirect
import dev.rowcrane.engine.mysql.MysqlTruststore
import dev.rowcrane.engine.postgres.PostgresDirect
import dev.rowcrane.plugin.RowcraneBundle
import java.io.IOException
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.util.Properties

/**
 * Opens direct JDBC connections to a data source. Blocking: never call it on the event dispatch
 * thread. Every rule (URL parsing, SSL mapping, access decision, authentication failure) is in the engine modules;
 * this class reads the data source, asks the user and opens the connection.
 *
 * [driverOverrides] are driver properties set after the ones of the data source (the restore of a MySQL dump sets
 * `characterEncoding`); they never name a host, a transport or an SSL key.
 *
 * Failures are [DirectConnectionException] with a message that holds no password, user name or property value, and
 * [DirectConnectionCancelledException] when the user cancels a dialog.
 */
class DirectSessionFactory(
    private val project: Project,
    private val queryTimeoutSeconds: Int = 0,
    private val driverOverrides: Map<String, String> = emptyMap(),
) : ConnectionFactory {
    init {
        require(queryTimeoutSeconds >= 0) { "queryTimeoutSeconds must be >= 0" }
    }

    override fun open(target: Target): DbSession {
        val direct = openConnection(target)
        try {
            return JdbcDbSession(target, direct.connection, queryTimeoutSeconds)
        } catch (e: Throwable) {
            direct.close()
            throw e
        }
    }

    fun openConnection(target: Target): DirectConnection {
        check(!ApplicationManager.getApplication().isDispatchThread) {
            "DirectSessionFactory.openConnection must not run on the event dispatch thread"
        }
        val local = DataSourceStorage.getStorage(project).getDataSourceById(target.id)
            ?: DataSourceStorage.getProjectStorage(project).getDataSourceById(target.id)
            ?: throw DirectConnectionException(RowcraneBundle.message("error.direct.data.source.missing", target.displayName))
        val spec = specOf(target, local)
        checkAccess(target, local, spec)

        val user = local.username.orEmpty()
        val connection = try {
            CredentialFlow.open(
                user = user,
                hostKey = DirectAccessPolicy.hostKey(spec.hosts),
                store = RowcraneCredentials(target.id),
                prompt = { askPassword(target, it) },
                isAuthenticationFailure = { isAuthenticationFailure(target.engine, it) },
                connect = { connect(target, spec, user, it) },
            )
        } catch (e: CredentialFlowCancelledException) {
            throw DirectConnectionCancelledException()
        } catch (e: SQLException) {
            throw failed(target, e)
        }
        return DirectConnection(connection, spec)
    }

    private fun specOf(target: Target, local: LocalDataSource): DirectSpec {
        val url = local.url
        if (url.isNullOrBlank()) throw configError(DirectConfigException.Reason.NOT_THIS_ENGINE_URL, null, target)
        val properties = local.driverProperties.orEmpty()
        val ssl = DataSourceSsl.of(local)
        try {
            return when (target.engine) {
                Engine.POSTGRESQL -> PostgresDirect.spec(url, target.database, properties, ssl)
                Engine.MYSQL -> MysqlDirect.spec(url, target.database, properties, ssl)
            }
        } catch (e: DirectConfigException) {
            throw configError(e.reason, e.detail, target)
        }
    }

    private fun configError(reason: DirectConfigException.Reason, detail: String?, target: Target): DirectConnectionException {
        val message = when (reason) {
            DirectConfigException.Reason.NOT_THIS_ENGINE_URL ->
                RowcraneBundle.message("error.direct.url.not.engine", target.displayName)
            DirectConfigException.Reason.UNPARSABLE_URL -> RowcraneBundle.message("error.direct.url.unparsable")
            DirectConfigException.Reason.UNSUPPORTED_URL_FORM -> RowcraneBundle.message("error.direct.url.unsupported")
            DirectConfigException.Reason.CONFLICTING_SSL_KEY ->
                RowcraneBundle.message("error.direct.ssl.conflict", detail.orEmpty())
            DirectConfigException.Reason.LEGACY_SSL_KEYS -> RowcraneBundle.message("error.direct.ssl.legacy")
            DirectConfigException.Reason.CLIENT_CERTIFICATE_UNSUPPORTED ->
                RowcraneBundle.message("error.direct.client.certificate")
            DirectConfigException.Reason.TRANSPORT_OVERRIDE ->
                RowcraneBundle.message("error.direct.transport.override", detail.orEmpty())
        }
        return DirectConnectionException(message, refusal = true)
    }

    private fun checkAccess(target: Target, local: LocalDataSource, spec: DirectSpec) {
        val acceptance = RemoteAcceptance(target.id)
        val decision = DirectAccessPolicy.decide(
            hosts = spec.hosts,
            encryption = spec.encryption,
            sshTunnel = local.sshConfiguration?.isEnabled == true,
            accepted = acceptance.get(),
        )
        when (decision) {
            AccessDecision.Allow -> Unit
            is AccessDecision.Refuse -> throw DirectConnectionException(
                RowcraneBundle.message(
                    when (decision.reason) {
                        RefuseReason.SSH_TUNNEL -> "error.direct.ssh.tunnel"
                        RefuseReason.NO_HOST -> "error.direct.no.host"
                    },
                ),
                refusal = true,
            )
            is AccessDecision.Confirm -> {
                var answer = Messages.NO
                ApplicationManager.getApplication().invokeAndWait {
                    answer = Messages.showYesNoDialog(
                        project,
                        RowcraneBundle.message(
                            when (decision.reason) {
                                ConfirmReason.NOT_ENCRYPTED -> "dialog.direct.confirm.not.encrypted"
                                ConfirmReason.NOT_VERIFIED -> "dialog.direct.confirm.not.verified"
                            },
                            target.displayName,
                        ),
                        RowcraneBundle.message("dialog.direct.title"),
                        Messages.getWarningIcon(),
                    )
                }
                if (answer != Messages.YES) throw DirectConnectionCancelledException()
                acceptance.set(AcceptedRisk(DirectAccessPolicy.hostKey(spec.hosts), decision.reason))
            }
        }
    }

    private fun askPassword(target: Target, user: String): String? {
        var password: String? = null
        ApplicationManager.getApplication().invokeAndWait {
            password = Messages.showPasswordDialog(
                project,
                if (user.isBlank()) {
                    RowcraneBundle.message("dialog.direct.password.message.nouser", target.displayName)
                } else {
                    RowcraneBundle.message("dialog.direct.password.message", user, target.displayName)
                },
                RowcraneBundle.message("dialog.direct.password.title"),
                null,
            )
        }
        return password
    }

    private fun connect(target: Target, spec: DirectSpec, user: String, password: String): Connection {
        val pemPath = spec.trustPemPath
        if (target.engine != Engine.MYSQL || pemPath == null) return connectWith(target, spec, user, password)
        val truststore = try {
            MysqlTruststore.create(Path.of(pemPath))
        } catch (e: IllegalArgumentException) {
            throw DirectConnectionException(RowcraneBundle.message("error.direct.truststore"), e)
        } catch (e: IOException) {
            throw DirectConnectionException(RowcraneBundle.message("error.direct.truststore"), e)
        }
        // The trust store file lives only around the connect and is deleted afterwards.
        try {
            return connectWith(target, MysqlDirect.withTruststore(spec, truststore), user, password)
        } finally {
            // A failed delete must neither replace a successful result nor hide the connect exception.
            try {
                truststore.close()
            } catch (e: IOException) {
                LOG.warn("Cannot delete the temporary trust store: ${e.javaClass.name}")
            }
        }
    }

    private fun connectWith(target: Target, spec: DirectSpec, user: String, password: String): Connection {
        val properties = Properties()
        spec.properties.forEach { (key, value) -> properties.setProperty(key, value) }
        driverOverrides.forEach { (key, value) ->
            // The driver reads keys ignoring case: a key of the data source that differs only in case must not survive.
            properties.stringPropertyNames().filter { it.equals(key, ignoreCase = true) }.forEach { properties.remove(it) }
            properties.setProperty(key, value)
        }
        properties.setProperty("user", user)
        properties.setProperty("password", password)
        // The drivers live in the plugin class loader: DriverManager would not see them.
        return service<DirectDrivers>().driverFor(target.engine).connect(spec.url, properties)
            ?: throw DirectConnectionException(RowcraneBundle.message("error.direct.driver.rejected"))
    }

    private fun isAuthenticationFailure(engine: Engine, e: SQLException): Boolean = when (engine) {
        Engine.POSTGRESQL -> PostgresDirect.isAuthenticationFailure(e)
        Engine.MYSQL -> MysqlDirect.isAuthenticationFailure(e)
    }

    /** The driver message can name the user or the host: only the SQLState goes to the user, the cause is kept. */
    private fun failed(target: Target, e: SQLException): DirectConnectionException =
        DirectConnectionException(
            RowcraneBundle.message("error.direct.connect.failed", target.displayName, e.sqlState ?: "-"),
            e,
        )

    private companion object {
        val LOG = Logger.getInstance(DirectSessionFactory::class.java)
    }
}
