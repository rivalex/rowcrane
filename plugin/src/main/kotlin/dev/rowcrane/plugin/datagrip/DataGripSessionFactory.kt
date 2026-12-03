package dev.rowcrane.plugin.datagrip

import com.intellij.database.dataSource.DataSourceStorage
import com.intellij.database.dataSource.DatabaseConnectionManager
import com.intellij.database.model.ObjectKind
import com.intellij.database.util.ObjectPath
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import dev.rowcrane.engine.core.ConnectionFactory
import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.core.Target

/**
 * Opens sessions over the DataGrip remote connection. Blocking: never call it on the event dispatch thread.
 *
 * `createBlocking()` needs a progress indicator on the thread. The DDL panel reads on a pooled thread without one,
 * so in that case the call runs inside `runProcess` with an [EmptyProgressIndicator].
 */
class DataGripSessionFactory(
    private val project: Project,
    private val queryTimeoutSeconds: Int = 0,
) : ConnectionFactory {
    init {
        require(queryTimeoutSeconds >= 0) { "queryTimeoutSeconds must be >= 0" }
    }

    override fun open(target: Target): DbSession {
        check(!ApplicationManager.getApplication().isDispatchThread) {
            "DataGripSessionFactory.open must not run on the event dispatch thread"
        }
        val local = DataSourceStorage.getStorage(project).getDataSourceById(target.id)
            ?: DataSourceStorage.getProjectStorage(project).getDataSourceById(target.id)
            ?: throw ConnectionNotEstablishedException(target.displayName)
        val base = DatabaseConnectionManager.getInstance().build(project, local)
        val database = target.database
        val builder = if (database != null) base.setDestination(ObjectPath.create(database, ObjectKind.DATABASE)) else base
        val ref = if (ProgressManager.getInstance().progressIndicator == null) {
            ProgressManager.getInstance().runProcess(Computable { builder.createBlocking() }, EmptyProgressIndicator())
        } else {
            builder.createBlocking()
        }
            ?: throw ConnectionNotEstablishedException(target.displayName)
        return RemoteDbSession(target, ref, queryTimeoutSeconds)
    }
}
