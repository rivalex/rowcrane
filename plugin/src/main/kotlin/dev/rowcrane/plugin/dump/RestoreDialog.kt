package dev.rowcrane.plugin.dump

import com.intellij.util.ui.JBUI
import java.awt.event.MouseEvent
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.CheckedChoice
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpMessages
import dev.rowcrane.engine.core.dump.FileStamp
import dev.rowcrane.engine.core.dump.ReplacePlan
import dev.rowcrane.engine.core.dump.RestoreBlocker
import dev.rowcrane.engine.core.dump.RestoreCancelledException
import dev.rowcrane.engine.core.dump.RestoreFormatException
import dev.rowcrane.engine.core.dump.RestoreInventory
import dev.rowcrane.engine.core.dump.RestoreMessages
import dev.rowcrane.engine.core.dump.RestoreMode
import dev.rowcrane.engine.core.dump.RestoreStep
import dev.rowcrane.engine.core.dump.RestoreUiRules
import dev.rowcrane.engine.core.dump.RestoreWizard
import dev.rowcrane.engine.mysql.dump.MysqlDumpInventory
import dev.rowcrane.engine.mysql.dump.MysqlDumpReader
import dev.rowcrane.engine.mysql.dump.MysqlRestore
import dev.rowcrane.engine.postgres.dump.PostgresDumpInventory
import dev.rowcrane.engine.postgres.dump.PostgresDumpReader
import dev.rowcrane.engine.postgres.dump.PostgresRestore
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.direct.DirectConnectionCancelledException
import dev.rowcrane.plugin.sync.SyncCatalogs
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.nio.file.Path
import java.sql.Connection
import javax.swing.Action
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.table.DefaultTableModel

/**
 * What the user confirmed in the [RestoreDialog]: [target] is the data source with the database the connection opens
 * (the data source's own database for a new database), [database] the database the restore creates or restores into.
 */
internal class RestoreDialogResult(
    val target: Target,
    val mode: RestoreMode,
    val database: String,
    val inventory: RestoreInventory,
    val path: Path,
)

/** Width, in unscaled pixels, of the wrapped values next to a label of the dialog. */
private const val HEADER_TEXT_WIDTH = 480

/** The most rows a table of the check shows before it scrolls. */
private const val TABLE_VISIBLE_ROWS = 6

/** Space added to the widest text of a column of the check tables. */
private const val COLUMN_PADDING = 12

/** What one check found: the blockers and, in replace mode, the plan. */
private class CheckOutcome(val blockers: List<RestoreBlocker>, val plan: ReplacePlan?)

/**
 * The restore dialog, a wizard of three steps shown as cards: Dump (the file, read when Next is pressed, and the
 * header of the dump), Target (the data source with its environment, the mode and the database) and Check (the
 * engine's rules run on a direct connection under a modal progress when the step is entered for a choice not checked
 * yet, shown as a recap, the blockers and, in replace mode, tables). Restore, the button of the last step, is enabled
 * only for the choice that was checked and that has no blocker; a read-only data source is refused on Target. Every
 * rule of the steps is in `RestoreWizard`; this class only shows them and forwards the clicks. The databases and the
 * dump file are read under a modal progress. The MySQL check connection uses the data source URL as it is, with
 * [MysqlRestore.CONNECTION_PROPERTIES], and the engine is given the database ([MysqlRestore.CHECK_LOCK_WAIT_SECONDS]
 * is the longest it waits for a metadata lock).
 */
internal class RestoreDialog(
    private val project: Project,
    private val target: Target,
    private val ownDatabase: String,
) : DialogWrapper(project) {

    private val readOnly = RestoreUiRules.refusedReadOnly(target.safety.readOnly)
    private val properties = PropertiesComponent.getInstance()
    private val folderKey = "dev.rowcrane.dump.folder.${target.id}"

    private val cards = CardLayout()
    private val cardPanel = JPanel(cards)
    private val backAction = object : DialogWrapperAction(RowcraneBundle.message("dialog.dump.back")) {
        override fun doAction(e: ActionEvent) {
            RestoreWizard.previous(step)?.let { showStep(it) }
        }
    }

    private val fileField = TextFieldWithBrowseButton()
    private val readError = plainLabel("")
    private val headerHolder = JPanel(BorderLayout())
    private val checkHolder = JPanel(BorderLayout())

    private val newRadio = JBRadioButton(RowcraneBundle.message("dialog.restore.mode.new"), true)
    private val emptyRadio = JBRadioButton(RowcraneBundle.message("dialog.restore.mode.empty"))
    private val replaceRadio = JBRadioButton(RowcraneBundle.message("dialog.restore.mode.replace"))
    private val nameField = JBTextField()
    private lateinit var databaseRow: Row
    private val databaseCombo = ComboBox<String>().apply {
        renderer = object : SimpleListCellRenderer<String>() {
            override fun customize(list: JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
                // Database names come from the server: never let Swing read them as HTML.
                putClientProperty("html.disable", true)
                text = value.orEmpty()
            }
        }
    }

    /** The databases of the target data source, as read; empty when the read failed or was cancelled. */
    private var databaseNames: List<String> = emptyList()

    /** The step shown. */
    private var step = RestoreStep.DUMP

    /** The dump read, with the path and the stamp it was read at; all null until a file was read. */
    private var inventory: RestoreInventory? = null
    private var readPath: String? = null
    private var readStamp: FileStamp? = null

    private var checked: CheckedChoice? = null
    private var blockers: List<RestoreBlocker>? = null
    private var plan: ReplacePlan? = null

    /** The text shown instead of a check: the failure or the cancel of the last one; null when none. */
    private var checkMessage: String? = null

    init {
        title = RowcraneBundle.message("dialog.restore.title")
        setOKButtonText(RowcraneBundle.message("dialog.dump.next"))
        loadDatabases()
        fileField.addActionListener { browse() }
        fileField.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = updateButtons()
        })
        val changed = { invalidate() }
        newRadio.addActionListener { changed() }
        emptyRadio.addActionListener { changed() }
        replaceRadio.addActionListener { changed() }
        databaseCombo.addActionListener { changed() }
        nameField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = changed()
        })
        init()
        showStep(RestoreStep.DUMP)
    }

    override fun createActions(): Array<Action> = arrayOf(backAction, okAction, cancelAction)

    override fun createCenterPanel(): JComponent {
        val environment = RowcraneBundle.message("environment.${target.safety.environment.name}")
        val dump = panel {
            stepHeader("dialog.restore.step.dump")
            row(RowcraneBundle.message("dialog.restore.file")) { cell(fileField).align(Align.FILL) }
            row { cell(readError) }
            row { cell(headerHolder).align(Align.FILL) }
        }
        val targetStep = panel {
            stepHeader("dialog.restore.step.target")
            group(RowcraneBundle.message("dialog.restore.group.target")) {
                row(RowcraneBundle.message("dialog.restore.data.source")) {
                    cell(wrappedPlainText(RowcraneBundle.message("dialog.restore.data.source.value", target.displayName, environment), HEADER_TEXT_WIDTH))
                }
                if (readOnly) row { cell(wrappedPlainText(RowcraneBundle.message("dialog.restore.read.only"), 600)) }
            }
            group(RowcraneBundle.message("dialog.restore.group.mode")) {
                // The UI DSL groups radio buttons itself and refuses one outside a buttonsGroup.
                buttonsGroup {
                    row {
                        cell(newRadio)
                        cell(nameField).align(Align.FILL)
                    }
                    row { comment(RowcraneBundle.message("dialog.restore.mode.new.hint")) }
                    row { cell(emptyRadio) }
                    row { comment(RowcraneBundle.message("dialog.restore.mode.empty.hint")) }
                    row { cell(replaceRadio) }
                    row { comment(RowcraneBundle.message("dialog.restore.mode.replace.hint")) }
                }
                databaseRow = row(RowcraneBundle.message("dialog.restore.database")) { cell(databaseCombo).align(Align.FILL) }
            }
        }
        val check = panel {
            stepHeader("dialog.restore.step.check")
            row { cell(checkHolder).align(Align.FILL) }
        }
        cardPanel.add(dump, RestoreStep.DUMP.name)
        cardPanel.add(targetStep, RestoreStep.TARGET.name)
        cardPanel.add(check, RestoreStep.CHECK.name)
        return cardPanel
    }

    /** Shows the card of [to] and sets the buttons for it. */
    private fun showStep(to: RestoreStep) {
        step = to
        cards.show(cardPanel, to.name)
        setOKButtonText(RowcraneBundle.message(if (RestoreWizard.isLast(to)) "dialog.restore.ok" else "dialog.dump.next"))
        backAction.isEnabled = RestoreWizard.previous(to) != null
        refresh()
    }

    // ---- loading (modal progress, never on the event dispatch thread) ----

    private fun loadDatabases() {
        val read = try {
            ProgressManager.getInstance().runProcessWithProgressSynchronously(
                ThrowableComputable<List<String>, Exception> {
                    DumpMessages.dumpDatabases(
                        target.engine,
                        { SyncCatalogs.databases(project, target, false) },
                        { SyncCatalogs.schemas(project, target, false) },
                    )
                },
                RowcraneBundle.message("task.restore.databases.title"),
                true,
                project,
            )
        } catch (_: ProcessCanceledException) {
            emptyList()
        } catch (_: java.util.concurrent.CancellationException) {
            emptyList()
        } catch (e: Exception) {
            RowcraneNotifier.error(project, RestoreErrors.databasesFailed(e, target.displayName))
            emptyList()
        }
        databaseNames = read
        // When no database could be read the combo still offers the one the selection names.
        val names = read.ifEmpty { listOf(ownDatabase) }
        databaseCombo.model = DefaultComboBoxModel(names.toTypedArray())
        databaseCombo.selectedItem = RestoreUiRules.defaultTargetDatabase(names, ownDatabase)
    }

    // ---- the file ----

    /** The file chooser starts in the dump folder remembered for the data source, else in the user home. */
    private fun browse() {
        val start = RestoreWizard.startFolder(properties.getValue(folderKey), System.getProperty("user.home"))
        val toSelect = LocalFileSystem.getInstance().findFileByPath(start)
        val descriptor = FileChooserDescriptorFactory.singleFile().withTitle(RowcraneBundle.message("dialog.restore.file.chooser"))
        FileChooser.chooseFile(descriptor, project, toSelect)?.let { fileField.text = it.path }
    }

    private fun stampOf(path: String): FileStamp? = try {
        FileStamp.of(Path.of(path))
    } catch (_: Exception) {
        null
    }

    /**
     * Reads the inventory of the file under a modal progress, by the reader of the engine (a dump of the other engine is
     * refused by the reader as the wrong engine). True after a read; after a cancel or an error the dialog stays on its
     * step, and an error shows its reason under the field.
     */
    private fun readFile(path: String): Boolean {
        val stamp = stampOf(path)
        readError.text = ""
        inventory = null
        readPath = null
        readStamp = null
        showHeader()
        val read = try {
            ProgressManager.getInstance().runProcessWithProgressSynchronously(
                ThrowableComputable<RestoreInventory, Exception> {
                    // The reader stops on the cancel button of the progress this computable runs under.
                    val indicator = ProgressManager.getInstance().progressIndicator
                    val cancel = if (indicator == null) CancelToken.never else RestoreIndicatorCancel(indicator)
                    when (target.engine) {
                        Engine.POSTGRESQL -> PostgresDumpReader.inventory(Path.of(path), cancel)
                        Engine.MYSQL -> MysqlDumpReader.inventory(Path.of(path), cancel)
                    }
                },
                RowcraneBundle.message("task.restore.inventory.title"),
                true,
                project,
            )
        } catch (_: ProcessCanceledException) {
            null
        } catch (_: java.util.concurrent.CancellationException) {
            null
        } catch (_: RestoreCancelledException) {
            null
        } catch (e: RestoreFormatException) {
            readError.text = RestoreErrors.format(e)
            null
        } catch (e: Exception) {
            readError.text = RestoreErrors.readFailed(e, path)
            null
        }
        if (read == null) {
            updateButtons()
            return false
        }
        inventory = read
        readPath = path
        readStamp = stamp
        nameField.text = RestoreUiRules.defaultNewName(read.header.database, databaseNames)
        showHeader()
        // A choice checked against another dump is no longer checked.
        invalidate()
        return true
    }

    /** The header of the dump read and the trust note; nothing until a file was read. */
    private fun showHeader() {
        headerHolder.removeAll()
        inventory?.let { headerHolder.add(headerPanel(it, readPath.orEmpty()), BorderLayout.CENTER) }
        headerHolder.revalidate()
        headerHolder.repaint()
    }

    private fun headerPanel(read: RestoreInventory, path: String): JComponent {
        val header = read.header
        val contentText = when (header.content) {
            DumpContent.STRUCTURE_AND_DATA -> RowcraneBundle.message("dialog.dump.content.both")
            DumpContent.STRUCTURE -> RowcraneBundle.message("dialog.dump.content.structure")
            DumpContent.DATA -> RowcraneBundle.message("dialog.dump.content.data")
        }
        val counts = header.objectCounts.entries.joinToString(", ") { "${it.key}: ${it.value}" }
        return panel {
            group(RowcraneBundle.message("dialog.restore.group.dump")) {
                row(RowcraneBundle.message("dialog.restore.header.file")) { cell(wrappedPlainText(path, HEADER_TEXT_WIDTH)) }
                row(RowcraneBundle.message("dialog.restore.header.database")) { cell(plainLabel(header.database)) }
                row(RowcraneBundle.message("dialog.restore.header.server")) { cell(plainLabel(header.serverVersion)) }
                row(RowcraneBundle.message("dialog.restore.header.created")) { cell(plainLabel(header.createdUtc.toString())) }
                row(RowcraneBundle.message("dialog.restore.header.content")) { cell(plainLabel(contentText)) }
                row(RowcraneBundle.message("dialog.restore.header.objects")) { cell(wrappedPlainText(counts, HEADER_TEXT_WIDTH)) }
                row(RowcraneBundle.message("dialog.restore.header.producer")) { cell(plainLabel(header.rowcraneVersion)) }
                row { comment(RowcraneBundle.message("dialog.restore.trust")) }
            }
        }
    }

    // ---- the choice and its check ----

    private fun mode(): RestoreMode = when {
        emptyRadio.isSelected -> RestoreMode.EMPTY_DATABASE
        replaceRadio.isSelected -> RestoreMode.REPLACE_TABLES
        else -> RestoreMode.NEW_DATABASE
    }

    /** The database the restore creates (new) or restores into (empty, replace). */
    private fun chosenDatabase(): String =
        if (mode() == RestoreMode.NEW_DATABASE) nameField.text else databaseCombo.selectedItem as? String ?: ownDatabase

    private fun current(): CheckedChoice = CheckedChoice(mode(), target.id, chosenDatabase())

    /**
     * The data source with the database a connection for [mode] opens. PostgreSQL: its own database for a new database,
     * else the target database. MySQL: no database, the engine works on a server connection and is given the name.
     */
    private fun connectTarget(mode: RestoreMode, database: String): Target = when (target.engine) {
        Engine.POSTGRESQL -> target.copy(database = if (mode == RestoreMode.NEW_DATABASE) ownDatabase else database)
        Engine.MYSQL -> target.copy(database = null)
    }

    /** Any change of mode, database, name or dump drops the check made before. */
    private fun invalidate() {
        checked = null
        blockers = null
        plan = null
        checkMessage = null
        refresh()
    }

    private fun refresh() {
        val newMode = mode() == RestoreMode.NEW_DATABASE
        // A new database has no database to pick: the name field is its choice.
        databaseRow.visible(!newMode)
        nameField.isEnabled = !readOnly && newMode
        databaseCombo.isEnabled = !readOnly && !newMode
        newRadio.isEnabled = !readOnly
        emptyRadio.isEnabled = !readOnly
        replaceRadio.isEnabled = !readOnly
        updateButtons()
    }

    /** The forward button is enabled by the rule of the step; a file is enough on Dump, it is read when Next is pressed. */
    private fun updateButtons() {
        val database = databaseCombo.selectedItem as? String
        isOKActionEnabled = RestoreWizard.canAdvance(
            step,
            fileField.text.isNotBlank(),
            readOnly,
            RestoreWizard.choiceComplete(mode(), nameField.text, database),
            checked,
            current(),
            blockers,
        )
    }

    private fun runCheck() {
        if (readOnly) return
        val read = inventory ?: return
        invalidate()
        val choice = current()
        var failure: String? = null
        val outcome = try {
            ProgressManager.getInstance().runProcessWithProgressSynchronously(
                ThrowableComputable<CheckOutcome, Exception> { check(choice, read) },
                RowcraneBundle.message("task.restore.check.title"),
                true,
                project,
            )
        } catch (_: ProcessCanceledException) {
            null
        } catch (_: java.util.concurrent.CancellationException) {
            null
        } catch (_: DirectConnectionCancelledException) {
            null
        } catch (e: Exception) {
            val message = RestoreErrors.checkFailed(e, target.displayName)
            RowcraneNotifier.error(project, message)
            failure = message
            null
        }
        if (outcome == null) {
            checkMessage = failure ?: RowcraneBundle.message("dialog.restore.result.cancelled")
        } else {
            checked = choice
            blockers = outcome.blockers
            plan = outcome.plan
        }
        showCheck()
        updateButtons()
    }

    /** Runs on a pooled thread under the progress: opens the connection, runs the engine check and closes it. */
    private fun check(choice: CheckedChoice, read: RestoreInventory): CheckOutcome =
        restoreSessionFactory(project, target.engine).openConnection(connectTarget(choice.mode, choice.database)).use { direct ->
            ProgressManager.checkCanceled()
            when (target.engine) {
                Engine.POSTGRESQL -> checkPostgres(direct.connection, choice, read as PostgresDumpInventory)
                Engine.MYSQL -> checkMysql(direct.connection, choice, read as MysqlDumpInventory)
            }
        }

    private fun checkPostgres(connection: Connection, choice: CheckedChoice, inventory: PostgresDumpInventory): CheckOutcome =
        when (choice.mode) {
            RestoreMode.REPLACE_TABLES -> {
                val plan = PostgresRestore.replacePlan(
                    connection, inventory, exactCounts = true, lockWaitSeconds = PostgresRestore.CHECK_LOCK_WAIT_SECONDS,
                )
                CheckOutcome(plan.blockers, plan)
            }
            RestoreMode.NEW_DATABASE ->
                CheckOutcome(PostgresRestore.precheck(connection, choice.mode, inventory, choice.database), null)
            RestoreMode.EMPTY_DATABASE ->
                CheckOutcome(PostgresRestore.precheck(connection, choice.mode, inventory), null)
        }

    private fun checkMysql(connection: Connection, choice: CheckedChoice, inventory: MysqlDumpInventory): CheckOutcome =
        when (choice.mode) {
            RestoreMode.REPLACE_TABLES -> {
                val plan = MysqlRestore.replacePlan(
                    connection, inventory, choice.database, exactCounts = true, lockWaitSeconds = MysqlRestore.CHECK_LOCK_WAIT_SECONDS,
                )
                CheckOutcome(plan.blockers, plan)
            }
            RestoreMode.NEW_DATABASE, RestoreMode.EMPTY_DATABASE ->
                CheckOutcome(MysqlRestore.precheck(connection, choice.mode, inventory, choice.database), null)
        }

    // ---- the check step ----

    /** Shows what the last check found, or why it did not finish with a button to run it again. */
    private fun showCheck() {
        checkHolder.removeAll()
        checkHolder.add(checkPanel(), BorderLayout.CENTER)
        checkHolder.revalidate()
        checkHolder.repaint()
    }

    private fun checkPanel(): JComponent = panel {
        val message = checkMessage
        val shownBlockers = blockers
        if (message != null) {
            row { cell(wrappedPlainText(message, HEADER_TEXT_WIDTH)) }
            row { button(RowcraneBundle.message("dialog.restore.check.again")) { runCheck() } }
        } else if (shownBlockers != null) {
            recap()
            if (shownBlockers.isEmpty()) {
                row { label(RowcraneBundle.message("dialog.restore.result.clean")) }
            } else {
                shownBlockers.forEach {
                    row {
                        icon(AllIcons.General.Warning).gap(RightGap.SMALL)
                        cell(wrappedPlainText(MessageTexts.format(RestoreMessages.blocker(it)), HEADER_TEXT_WIDTH))
                    }
                }
            }
            plan?.let { planTables(it) }
        }
    }

    private fun Panel.recap() {
        val read = checkNotNull(inventory)
        val environment = RowcraneBundle.message("environment.${target.safety.environment.name}")
        // The mode texts of the choice carry the colon of their label; the recap shows the name only.
        val modeText = listOf(newRadio, emptyRadio, replaceRadio).first { it.isSelected }.text.removeSuffix(":")
        // No group: a group without a title adds an empty band and a second separator under the step header.
        indent {
            // A path has no spaces to wrap at: the file name is shown and the whole path is its tooltip.
            val path = readPath.orEmpty()
            row(RowcraneBundle.message("dialog.restore.header.file")) {
                cell(boldLabel().apply { text = Path.of(path).fileName?.toString() ?: path; toolTipText = path })
            }
            row(RowcraneBundle.message("dialog.restore.header.database")) { cell(boldLabel().apply { text = read.header.database }) }
            row(RowcraneBundle.message("dialog.restore.data.source")) {
                cell(wrappedPlainText(RowcraneBundle.message("dialog.restore.data.source.value", target.displayName, environment), HEADER_TEXT_WIDTH, bold = true))
            }
            row(RowcraneBundle.message("dialog.restore.recap.target")) { cell(boldLabel().apply { text = chosenDatabase() }) }
            row(RowcraneBundle.message("dialog.restore.recap.mode")) { cell(boldLabel().apply { text = modeText }) }
        }
    }

    /** The replaced tables, the created tables and the foreign keys of a replace, each group only when not empty. */
    private fun Panel.planTables(plan: ReplacePlan) {
        if (plan.replaced.isNotEmpty()) {
            group(RowcraneBundle.message("dialog.restore.result.replaced", plan.replaced.size)) {
                row {
                    cell(
                        readOnlyTable(
                            listOf(RowcraneBundle.message("dialog.restore.column.table"), RowcraneBundle.message("dialog.restore.column.rows")),
                            plan.replaced.map { listOf(name(it.table), MessageTexts.format(RestoreUiRules.rowsText(it.estimatedRows, it.exact))) },
                        ),
                    ).align(Align.FILL)
                }
            }
        }
        if (plan.created.isNotEmpty()) {
            group(RowcraneBundle.message("dialog.restore.result.created", plan.created.size)) {
                row {
                    cell(
                        readOnlyTable(
                            listOf(RowcraneBundle.message("dialog.restore.column.table")),
                            plan.created.map { listOf(name(it)) },
                        ),
                    ).align(Align.FILL)
                }
            }
        }
        if (plan.foreignKeys.isNotEmpty()) {
            val replacedTables = plan.replaced.map { it.table }.toSet()
            group(RowcraneBundle.message("dialog.restore.result.keys", plan.foreignKeys.size)) {
                row {
                    cell(
                        readOnlyTable(
                            listOf(
                                RowcraneBundle.message("dialog.restore.column.key"),
                                RowcraneBundle.message("dialog.restore.column.table"),
                                RowcraneBundle.message("dialog.restore.column.referenced"),
                                RowcraneBundle.message("dialog.restore.column.action"),
                            ),
                            plan.foreignKeys.map {
                                // The engine names the key of the line; the table shows the action text of the same name.
                                val action = RestoreUiRules.foreignKeyAction(it, replacedTables)
                                listOf(it.name, name(it.table), name(it.referenced), RowcraneBundle.message(action))
                            },
                        ),
                    ).align(Align.FILL)
                }
            }
        }
        row { label(RowcraneBundle.message("dialog.restore.backup.folder", Path.of(System.getProperty("user.home"), ".rowcrane", "backups").toString())) }
    }

    /** A sortable read-only table in a scroll pane; names come from databases, so HTML is disabled in its cells. */
    private fun readOnlyTable(columns: List<String>, rows: List<List<String>>): JBScrollPane {
        val model = object : DefaultTableModel(rows.map { it.toTypedArray() }.toTypedArray(), columns.toTypedArray()) {
            override fun isCellEditable(row: Int, column: Int): Boolean = false
        }
        // Names and action texts are often longer than their column: the cell shows its whole text as tooltip.
        val table = object : JBTable(model) {
            override fun getToolTipText(event: MouseEvent): String? {
                val row = rowAtPoint(event.point)
                val column = columnAtPoint(event.point)
                return if (row < 0 || column < 0) null else getValueAt(row, column)?.toString()
            }
        }
        table.autoCreateRowSorter = true
        for (type in listOf(Any::class.java, String::class.java)) {
            (table.getDefaultRenderer(type) as? JComponent)?.putClientProperty("html.disable", true)
        }
        // Each column starts as wide as its longest text, so the shared width goes first to the long columns.
        for (column in columns.indices) {
            val header = table.tableHeader.defaultRenderer
                .getTableCellRendererComponent(table, columns[column], false, false, -1, column).preferredSize.width
            val widest = (0 until table.rowCount).maxOfOrNull { row ->
                table.prepareRenderer(table.getCellRenderer(row, column), row, column).preferredSize.width
            } ?: 0
            table.columnModel.getColumn(column).preferredWidth = maxOf(header, widest) + JBUI.scale(COLUMN_PADDING)
        }
        table.preferredScrollableViewportSize = Dimension(560, table.rowHeight * minOf(rows.size, TABLE_VISIBLE_ROWS))
        return JBScrollPane(table)
    }

    private fun name(table: TableRef): String = (table.schema?.let { "$it." } ?: "") + table.name

    // ---- result ----

    override fun doOKAction() {
        val nextStep = RestoreWizard.next(step)
        if (nextStep != null) {
            if (step == RestoreStep.DUMP) {
                val path = fileField.text.trim()
                // A failed or cancelled read keeps the dialog on its step, so the user can try again.
                if (RestoreWizard.mustRead(path, readPath, readStamp, stampOf(path)) && !readFile(path)) return
            }
            showStep(nextStep)
            if (nextStep == RestoreStep.CHECK && RestoreWizard.mustCheck(checked, current())) runCheck()
            return
        }
        if (!isOKActionEnabled) return
        super.doOKAction()
    }

    /** The confirmed choice; call after the dialog was confirmed. */
    fun result(): RestoreDialogResult {
        val mode = mode()
        val database = chosenDatabase()
        return RestoreDialogResult(
            connectTarget(mode, database), mode, database, checkNotNull(inventory), Path.of(checkNotNull(readPath)),
        )
    }
}
