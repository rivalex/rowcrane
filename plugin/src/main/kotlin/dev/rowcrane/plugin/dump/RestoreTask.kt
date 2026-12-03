package dev.rowcrane.plugin.dump

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.dump.BackupFolderAction
import dev.rowcrane.engine.core.dump.BackupFolderRule
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.OrphanDecider
import dev.rowcrane.engine.core.dump.OrphanForeignKey
import dev.rowcrane.engine.core.dump.ProgressText
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreException
import dev.rowcrane.engine.core.dump.RestoreFormatException
import dev.rowcrane.engine.core.dump.RestoreMessages
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.core.dump.RestoreProgress
import dev.rowcrane.engine.core.dump.RestoreResult
import dev.rowcrane.engine.core.dump.RestoreUiRules
import dev.rowcrane.engine.core.dump.Severity
import dev.rowcrane.engine.mysql.dump.MysqlDumpInventory
import dev.rowcrane.engine.mysql.dump.MysqlRestore
import dev.rowcrane.engine.postgres.dump.PostgresDumpInventory
import dev.rowcrane.engine.postgres.dump.PostgresRestore
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.direct.DirectConnectionCancelledException
import dev.rowcrane.plugin.direct.DirectSessionFactory
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.time.Clock
import java.time.ZonedDateTime
import java.util.concurrent.CancellationException

/**
 * Restores the dump of [request] in the mode it names: opens the direct connections the mode needs, runs the engine
 * entry and closes every connection in every outcome. Replace mode writes its backup first, into the backup folder of
 * the user. The outcome is a notification built from the engine's messages: never from the message of a data error.
 * An error while closing a connection after the restore committed is a success with a warning.
 */
internal class RestoreTask(
    private val project: Project,
    private val request: RestoreDialogResult,
) : Task.Backgroundable(project, RowcraneBundle.message("task.restore.title"), true) {

    /** True once an outcome was shown, so a cancel that arrives afterwards does not show a second one. */
    @Volatile
    private var reported = false

    /** True once a new-database restore created its database (the engine opens the database it created). */
    @Volatile
    private var createdDatabase = false

    /** The backup file a replace restore writes, once its name is chosen; it exists only after the engine wrote it. */
    @Volatile
    private var backupFile: Path? = null

    /** Whether [backupFile] already existed when it was chosen: such a file is not a backup of this restore. */
    @Volatile
    private var backupFileExistedBefore = false

    override fun run(indicator: ProgressIndicator) {
        indicator.isIndeterminate = true
        indicator.text2 = ""
        val progress = RestoreIndicatorProgress(indicator)
        val cancel = RestoreIndicatorCancel(indicator)
        val decider = OrphanDecider { keys -> askOrphans(keys, indicator) }
        val clock = Clock.systemDefaultZone()
        val factory = restoreSessionFactory(project, request.target.engine)
        val closeErrors = mutableListOf<Throwable>()
        var result: RestoreResult? = null
        try {
            val folder = if (request.mode == RestoreMode.REPLACE_TABLES) prepareBackupFolder() ?: return else null
            try {
                // The result is stored while the connection is still open: an error of the close that follows is a warning.
                val store = { done: RestoreResult -> result = done }
                when (request.target.engine) {
                    Engine.POSTGRESQL ->
                        runPostgres(factory, request.inventory as PostgresDumpInventory, folder, indicator, progress, cancel, decider, clock, closeErrors, store)
                    Engine.MYSQL ->
                        runMysql(factory, request.inventory as MysqlDumpInventory, folder, indicator, progress, cancel, decider, clock, store)
                }
            } catch (e: Exception) {
                // Once the engine returned, the restore is committed: what fails after that is the close of a connection.
                if (result == null) throw e
                closeErrors += e
            }
            val done = result ?: return
            report { succeeded(done, closeErrors) }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: DirectConnectionCancelledException) {
            failed(RestoreCancelledException())
        } catch (e: FileAlreadyExistsException) {
            report { RowcraneNotifier.error(project, RowcraneBundle.message("notification.restore.backup.exists", e.file)) }
        } catch (e: Exception) {
            failed(e)
        }
    }

    private fun runPostgres(
        factory: DirectSessionFactory,
        inventory: PostgresDumpInventory,
        folder: Path?,
        indicator: ProgressIndicator,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
        closeErrors: MutableList<Throwable>,
        store: (RestoreResult) -> Unit,
    ) {
        when (request.mode) {
            RestoreMode.NEW_DATABASE -> factory.openConnection(request.target).use { server ->
                indicator.checkCanceled()
                store(
                    PostgresRestore.intoNewDatabase(
                        server.connection, request.database,
                        { name ->
                            createdDatabase = true
                            closeRecorded(factory.openConnection(request.target.copy(database = name)).connection, closeErrors)
                        },
                        request.path, inventory, progress, cancel, decider, clock,
                    ),
                )
            }
            RestoreMode.EMPTY_DATABASE -> factory.openConnection(request.target).use { direct ->
                indicator.checkCanceled()
                store(
                    PostgresRestore.intoEmptyDatabase(
                        direct.connection, request.path, inventory, progress, cancel, decider, clock,
                    ),
                )
            }
            RestoreMode.REPLACE_TABLES -> factory.openConnection(request.target).use { direct ->
                indicator.checkCanceled()
                val backup = backupPath(folder!!, clock)
                store(
                    PostgresRestore.replaceTables(
                        direct.connection, request.database, request.path, inventory, backup,
                        RowcraneVersion.value, progress, cancel, decider, clock,
                    ),
                )
            }
        }
    }

    /**
     * The MySQL connection uses the data source URL as it is, with [MysqlRestore.CONNECTION_PROPERTIES], and the engine
     * is given the database name. The connection is opened for this restore alone and closed at its end.
     */
    private fun runMysql(
        factory: DirectSessionFactory,
        inventory: MysqlDumpInventory,
        folder: Path?,
        indicator: ProgressIndicator,
        progress: RestoreProgress,
        cancel: CancelToken,
        decider: OrphanDecider,
        clock: Clock,
        store: (RestoreResult) -> Unit,
    ) {
        factory.openConnection(request.target).use { server ->
            indicator.checkCanceled()
            store(
                when (request.mode) {
                    RestoreMode.NEW_DATABASE -> MysqlRestore.intoNewDatabase(
                        server.connection, request.database, request.path, inventory, progress, cancel, decider, clock,
                    )
                    RestoreMode.EMPTY_DATABASE -> MysqlRestore.intoEmptyDatabase(
                        server.connection, request.database, request.path, inventory, progress, cancel, decider, clock,
                    )
                    RestoreMode.REPLACE_TABLES -> MysqlRestore.replaceTables(
                        server.connection, request.database, request.path, inventory, backupPath(folder!!, clock),
                        RowcraneVersion.value, progress, cancel, decider, clock,
                    )
                },
            )
        }
    }

    override fun onCancel() {
        if (!reported) failed(RestoreCancelledException())
    }

    private fun report(show: () -> Unit) {
        reported = true
        show()
    }

    /**
     * The backup folder `<user home>/.rowcrane/backups`, ready for a backup: created owner-only, or tightened to
     * owner-only when it is the user's own and looser (the decision is [BackupFolderRule]; a file system with no POSIX
     * permissions keeps the folder as it is). Null, after the reason was shown, when the restore must stop.
     */
    private fun prepareBackupFolder(): Path? {
        val parent = Path.of(System.getProperty("user.home"), ".rowcrane")
        val folder = parent.resolve("backups")
        val posix = folder.fileSystem.supportedFileAttributeViews().contains("posix")
        if (!prepareParent(parent, posix)) return null
        val exists = Files.exists(folder, LinkOption.NOFOLLOW_LINKS)
        // Links are not followed: a link at the path is refused as not a directory, so a backup never lands elsewhere.
        val isDirectory = Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)
        val permissions = if (posix && isDirectory) Files.getPosixFilePermissions(folder, LinkOption.NOFOLLOW_LINKS) else null
        val owned = permissions != null &&
            Files.getOwner(folder, LinkOption.NOFOLLOW_LINKS) ==
            folder.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
        val action = BackupFolderRule.decide(exists, isDirectory, owned, permissions)
        BackupFolderRule.refusal(action, folder.toString())?.let {
            report { RowcraneNotifier.error(project, MessageTexts.format(it)) }
            return null
        }
        when (action) {
            BackupFolderAction.CREATE ->
                if (posix) {
                    Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(BackupFolderRule.OWNER_ONLY))
                } else {
                    Files.createDirectories(folder)
                }
            BackupFolderAction.TIGHTEN -> Files.setPosixFilePermissions(folder, BackupFolderRule.OWNER_ONLY)
            else -> Unit
        }
        return folder
    }

    /**
     * The folder that holds the backup folder, `<user home>/.rowcrane` ([BackupFolderRule.decideParent]): created
     * owner-only when missing, kept when it is a directory of the user. Links are not followed. False, after the
     * reason naming [parent] was shown, when the restore must stop.
     */
    private fun prepareParent(parent: Path, posix: Boolean): Boolean {
        val exists = Files.exists(parent, LinkOption.NOFOLLOW_LINKS)
        val isDirectory = Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
        // Without POSIX attributes there is no owner to compare: the directory counts as the user's own.
        val owned = !posix || !isDirectory ||
            Files.getOwner(parent, LinkOption.NOFOLLOW_LINKS) ==
            parent.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
        val action = BackupFolderRule.decideParent(exists, isDirectory, owned)
        BackupFolderRule.parentRefusal(action, parent.toString())?.let {
            report { RowcraneNotifier.error(project, MessageTexts.format(it)) }
            return false
        }
        if (action == BackupFolderAction.CREATE) {
            if (posix) {
                Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(BackupFolderRule.OWNER_ONLY))
            } else {
                Files.createDirectories(parent)
            }
        }
        return true
    }

    /** The new backup file in [folder]; its path is kept for the failure notifications. */
    private fun backupPath(folder: Path, clock: Clock): Path {
        val name = RestoreUiRules.backupFileName(request.database, request.target.displayName, ZonedDateTime.now(clock))
        return folder.resolve(name).also {
            backupFileExistedBefore = Files.exists(it, LinkOption.NOFOLLOW_LINKS)
            backupFile = it
        }
    }

    /**
     * Called by the engine on the task thread; the dialog runs on the event dispatch thread. PostgreSQL: the restore
     * transaction is open and its tables are locked. MySQL: nothing of the target is locked or moved yet.
     */
    private fun askOrphans(keys: List<OrphanForeignKey>, indicator: ProgressIndicator): Map<OrphanForeignKey, OrphanChoice> {
        var choices: Map<OrphanForeignKey, OrphanChoice> = keys.associateWith { OrphanChoice.ABORT }
        ApplicationManager.getApplication().invokeAndWait({
            val dialog = OrphanDialog(project, request.target.engine, keys, indicator)
            dialog.show()
            choices = dialog.choices()
        }, ModalityState.any())
        return choices
    }

    private fun succeeded(result: RestoreResult, closeErrors: List<Throwable>) {
        // The dump's own table count: the engine counts only the tables that had data.
        val lines = RestoreMessages.success(result, request.inventory.tables.size).map { MessageTexts.format(it) }.toMutableList()
        lines += RowcraneBundle.message("notification.restore.refresh")
        val closeError = closeErrors.firstOrNull()
        if (closeError != null) {
            // Only the class: the message of a driver error can carry a value.
            lines += RowcraneBundle.message("notification.restore.close.warning", closeError.javaClass.simpleName)
        }
        val text = lines.joinToString("\n")
        when (RestoreMessages.successSeverity(closeError != null, result.warnings.isNotEmpty())) {
            Severity.INFO -> RowcraneNotifier.info(project, text)
            Severity.WARNING -> RowcraneNotifier.warning(project, text)
            Severity.ERROR -> RowcraneNotifier.error(project, text)
        }
    }

    /** One notification: the failure lines, the backup path and the state of the new database, each on its own line. */
    private fun failed(e: Throwable) {
        val restoreException = e as? RestoreException
        val lines = when (e) {
            is RestoreFormatException -> listOf(RestoreErrors.format(e))
            is RestoreException -> RestoreMessages.failureLines(e).map { MessageTexts.format(it) }
            else -> listOf(RestoreErrors.runFailed(e, request.target.displayName))
        }.toMutableList()
        val chosen = backupFile
        RestoreMessages.backupToName(
            restoreException?.backup?.toString(), chosen?.toString(), backupFileExistedBefore,
            chosen != null && Files.exists(chosen, LinkOption.NOFOLLOW_LINKS),
        )?.let {
            lines += RowcraneBundle.message("notification.restore.backup.at", it)
        }
        RestoreMessages.newDatabaseNotice(request.database, createdDatabase, restoreException?.leftOverDatabase)?.let {
            lines += MessageTexts.format(it)
        }
        val text = lines.joinToString("\n")
        report {
            when (RestoreMessages.severity(e)) {
                Severity.INFO -> RowcraneNotifier.info(project, text)
                Severity.WARNING -> RowcraneNotifier.warning(project, text)
                Severity.ERROR -> RowcraneNotifier.error(project, text)
            }
        }
    }
}

/**
 * [connection] with a `close` that records its error in [errors] instead of throwing it. The engine throws the error of
 * the final close of the connection it opened for a new database, which would hide the result of a restore that
 * committed.
 */
private fun closeRecorded(connection: Connection, errors: MutableList<Throwable>): Connection =
    Proxy.newProxyInstance(
        Connection::class.java.classLoader,
        arrayOf(Connection::class.java),
        InvocationHandler { _, method, args ->
            if (method.name == "close" && method.parameterCount == 0) {
                try {
                    connection.close()
                } catch (e: Throwable) {
                    errors += e
                }
                null
            } else {
                try {
                    method.invoke(connection, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        },
    ) as Connection

/**
 * The factory for the direct connections of a restore of [engine]. A MySQL restore sends statement text in the
 * encoding of the connection, so the connection carries [MysqlRestore.CONNECTION_PROPERTIES]; PostgreSQL is left as the
 * data source has it.
 */
internal fun restoreSessionFactory(project: Project, engine: Engine): DirectSessionFactory = DirectSessionFactory(
    project,
    driverOverrides = if (engine == Engine.MYSQL) MysqlRestore.CONNECTION_PROPERTIES else emptyMap(),
)

/** The cancel button of the progress, read by the restore. */
internal class RestoreIndicatorCancel(private val indicator: ProgressIndicator) : CancelToken {
    override val cancelled: Boolean get() = indicator.isCanceled
}

/** Shows the line of `ProgressText.restore` (phase, statement or table, percentage); the bar follows the compressed bytes read. */
private class RestoreIndicatorProgress(private val indicator: ProgressIndicator) : RestoreProgress {
    private var phase = ""
    private var statement: String? = null
    private var table: String? = null
    private var index = 0
    private var total = 0
    private var fraction = 0.0

    override fun phase(name: String) {
        val key = RestoreMessages.phase(name)
        phase = if (RowcraneBundle.hasKey(key)) RowcraneBundle.message(key) else name
        statement = null
        table = null
        refresh()
    }

    override fun statement(kind: String, objectName: String?) {
        statement = if (objectName == null) kind else "$kind $objectName"
        refresh()
    }

    override fun table(name: String, index: Int, total: Int) {
        table = name
        this.index = index
        this.total = total
        refresh()
    }

    override fun rows(count: Long) {
        // The bar follows the bytes read; the row count is not shown.
    }

    override fun read(compressedBytes: Long, totalCompressedBytes: Long) {
        if (totalCompressedBytes > 0) {
            fraction = (compressedBytes.toDouble() / totalCompressedBytes).coerceIn(0.0, 1.0)
            indicator.isIndeterminate = false
            indicator.fraction = fraction
            refresh()
        }
    }

    private fun refresh() {
        indicator.text = MessageTexts.format(ProgressText.restore(phase, statement, table, index, total, fraction))
    }
}
