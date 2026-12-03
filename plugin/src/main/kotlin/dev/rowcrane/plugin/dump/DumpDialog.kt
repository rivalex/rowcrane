package dev.rowcrane.plugin.dump

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.ui.CollectionComboBoxModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpDefaults
import dev.rowcrane.engine.core.dump.DumpFileName
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpMessages
import dev.rowcrane.engine.core.dump.DumpStep
import dev.rowcrane.engine.core.dump.DumpTableChoice
import dev.rowcrane.engine.core.dump.DumpWizard
import dev.rowcrane.engine.core.dump.MessageText
import dev.rowcrane.plugin.datagrip.ConnectionNotEstablishedException
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.sync.SyncCatalogs
import dev.rowcrane.plugin.sync.SyncSelection
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.ZonedDateTime
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer

/** What the user chose in the [DumpDialog]: the database, the options for the engine and the new file to write. */
internal class DumpDialogResult(val database: String, val options: DumpOptions, val path: Path)

/**
 * The dump dialog, a wizard of three steps shown as cards: Source (the database, chosen among those of the data
 * source, and the content), Tables (one grid) and File (file name template and folder, with the full path the dump
 * will write and a recap of the database, the content and the summary). Back and Next move between the steps and keep
 * the choices; the last step's button is Dump. The grid has a row per table with two boxes, Dump (the table is in the
 * file) and Data (its rows are in the file, editable only for a dumped table when the content has data), a filter on
 * the table name, buttons that act on the tables the filter shows (Dump all, Dump none, Data all, Data none, Default
 * exclusions) and a summary line. The database list and the tables are read on the DataGrip connection under a
 * modal progress: the tables of a database are read when the Tables step is entered, and again only when the database
 * changed. The folder and the template are remembered per data source, the tables without data per data source and
 * database. Every rule of the grid and of the steps is in `DumpTableChoice` and
 * `DumpWizard`; this class only shows them and forwards the clicks. The rules for names and messages are in
 * `DumpFileName` and `DumpMessages`; the key and the encoding of the remembered set are in `DumpMessages`.
 */
internal class DumpDialog(
    private val project: Project,
    private val selection: SyncSelection,
    private val target: Target,
    private val database: String,
) : DialogWrapper(project) {

    private val properties = PropertiesComponent.getInstance()
    private val folderKey = "dev.rowcrane.dump.folder.${target.id}"
    private val templateKey = "dev.rowcrane.dump.template.${target.id}"

    /** Database names come from the server: never let Swing read them as HTML. */
    private val databaseCombo = ComboBox<String>().apply { renderer = PlainNameRenderer() }
    private val cards = CardLayout()
    private val cardPanel = JPanel(cards)
    private val backAction = object : DialogWrapperAction(RowcraneBundle.message("dialog.dump.back")) {
        override fun doAction(e: ActionEvent) {
            DumpWizard.previous(step)?.let { showStep(it) }
        }
    }
    private val bothRadio = JBRadioButton(RowcraneBundle.message("dialog.dump.content.both"), true)
    private val structureRadio = JBRadioButton(RowcraneBundle.message("dialog.dump.content.structure"))
    private val dataRadio = JBRadioButton(RowcraneBundle.message("dialog.dump.content.data"))
    private val filterField = JBTextField()
    private val summaryLabel = JBLabel()
    private val recapDatabase = boldLabel()
    private val recapContent = boldLabel()
    private val recapTables = boldLabel()
    private val recapWithData = boldLabel()
    private val recapObjects = boldLabel()
    private val tableModel = GridModel()
    private val grid = createGrid()
    private val templateField = JBTextField(properties.getValue(templateKey, DumpFileName.DEFAULT_TEMPLATE))
    private val folderField = TextFieldWithBrowseButton().apply {
        text = properties.getValue(folderKey, System.getProperty("user.home"))
    }
    private val pathLabel = plainLabel("")

    /** The time of the preview line: fixed when the dialog opens. The file written uses the time of the OK press. */
    private val opened: ZonedDateTime = ZonedDateTime.now()

    /** The choice of the grid; empty when the read failed or was cancelled. */
    private var choice = DumpTableChoice(emptyList(), emptySet(), null)

    /** True when the table list of [readFor] was read: the dump is not allowed before, so no excluded table is silently included. */
    private var tablesRead = false

    /** The database whose tables [choice] holds, or null when none were read. */
    private var readFor: String? = null

    /** The step shown. */
    private var step = DumpStep.SOURCE

    /** The database chosen in the combo box. */
    private fun chosen(): String = databaseCombo.selectedItem as? String ?: database

    /** The database of the dump, fixed when OK is pressed. */
    private var confirmedDatabase: String? = null

    /** The file to write, fixed when OK is pressed. */
    private var confirmedPath: Path? = null

    init {
        title = RowcraneBundle.message("dialog.dump.title")
        setOKButtonText(RowcraneBundle.message("dialog.dump.next"))
        folderField.addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle(RowcraneBundle.message("dialog.dump.folder.chooser")),
        )
        val changed = object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = onNameChanged()
        }
        templateField.document.addDocumentListener(changed)
        folderField.textField.document.addDocumentListener(changed)
        filterField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refresh(reloadRows = true)
        })
        listOf(bothRadio, structureRadio, dataRadio).forEach { it.addActionListener { refresh() } }
        databaseCombo.addActionListener { updateButtons() }
        init()
        databaseCombo.model = CollectionComboBoxModel(loadDatabases(), database)
        showStep(DumpStep.SOURCE)
        refresh(reloadRows = true)
    }

    override fun createActions(): Array<Action> = arrayOf(backAction, okAction, cancelAction)

    override fun createCenterPanel(): JComponent {
        val scroll = JBScrollPane(grid).apply { preferredSize = Dimension(560, 220) }
        val source = panel {
            stepHeader("dialog.dump.step.source")
            row(RowcraneBundle.message("dialog.dump.data.source")) { cell(plainLabel(target.displayName)) }
            row(RowcraneBundle.message("dialog.dump.database")) { cell(databaseCombo).align(Align.FILL) }
            // The UI DSL groups radio buttons itself and refuses one outside a buttonsGroup.
            group(RowcraneBundle.message("dialog.dump.group.content")) {
                buttonsGroup {
                    row { cell(bothRadio) }
                    row { cell(structureRadio) }
                    row { cell(dataRadio) }
                }
            }
        }
        val tables = panel {
            stepHeader("dialog.dump.step.tables")
            group(RowcraneBundle.message("dialog.dump.group.tables")) {
                row(RowcraneBundle.message("dialog.dump.filter")) { cell(filterField).align(Align.FILL) }
                row { cell(scroll).align(Align.FILL) }.resizableRow()
                row {
                    cell(gridButton("dialog.dump.dump.all") { choice.setDumpAll(it, true) })
                    cell(gridButton("dialog.dump.dump.none") { choice.setDumpAll(it, false) })
                    cell(gridButton("dialog.dump.data.all") { choice.setDataAll(it, true) })
                    cell(gridButton("dialog.dump.data.none") { choice.setDataAll(it, false) })
                    cell(gridButton("dialog.dump.data.defaults") { choice.defaultExclusions(it) })
                }
                row { comment(RowcraneBundle.message("dialog.dump.tables.hint")) }
                row { cell(summaryLabel) }
            }
        }
        val file = panel {
            stepHeader("dialog.dump.step.file")
            group(RowcraneBundle.message("dialog.dump.group.file")) {
                row(RowcraneBundle.message("dialog.dump.template")) { cell(templateField).align(Align.FILL) }
                row { comment(RowcraneBundle.message("dialog.dump.template.hint")) }
                row(RowcraneBundle.message("dialog.dump.folder")) { cell(folderField).align(Align.FILL) }
                row { cell(pathLabel) }
            }
            group(RowcraneBundle.message("dialog.dump.recap.title")) {
                row(RowcraneBundle.message("dialog.dump.recap.data.source")) { cell(boldLabel().apply { text = target.displayName }) }
                row(RowcraneBundle.message("dialog.dump.recap.database")) { cell(recapDatabase) }
                row(RowcraneBundle.message("dialog.dump.recap.content")) { cell(recapContent) }
                row(RowcraneBundle.message("dialog.dump.recap.tables")) { cell(recapTables) }
                row(RowcraneBundle.message("dialog.dump.recap.with.data")) { cell(recapWithData) }
                row(RowcraneBundle.message("dialog.dump.recap.objects")) { cell(recapObjects) }
            }
        }
        cardPanel.add(source, DumpStep.SOURCE.name)
        cardPanel.add(tables, DumpStep.TABLES.name)
        cardPanel.add(file, DumpStep.FILE.name)
        return cardPanel
    }

    /** Shows the card of [to] and sets the buttons and the validation for it. */
    private fun showStep(to: DumpStep) {
        step = to
        cards.show(cardPanel, to.name)
        setOKButtonText(RowcraneBundle.message(if (DumpWizard.isLast(to)) "dialog.dump.ok" else "dialog.dump.next"))
        backAction.isEnabled = DumpWizard.previous(to) != null
        refresh(reloadRows = true)
    }

    // ---- loading (modal progress, never on the event dispatch thread) ----

    /**
     * Runs [compute] under a modal progress. A cancelled run gives null; a failed one notifies as a failed table read
     * does for [forDatabase] and gives null.
     */
    private fun <T> readUnderProgress(forDatabase: String, titleKey: String, compute: () -> T): T? = try {
        ProgressManager.getInstance().runProcessWithProgressSynchronously(
            ThrowableComputable<T, Exception> { compute() },
            RowcraneBundle.message(titleKey),
            true,
            project,
        )
    } catch (_: ProcessCanceledException) {
        null
    } catch (_: java.util.concurrent.CancellationException) {
        null
    } catch (e: Exception) {
        RowcraneNotifier.error(project, tablesFailed(e, forDatabase))
        null
    }

    /** The databases to offer: those of the data source, or only [database] when the read failed. */
    private fun loadDatabases(): List<String> {
        val listed = readUnderProgress(database, "task.dump.databases.title") {
            DumpMessages.dumpDatabases(
                target.engine,
                { SyncCatalogs.databases(project, target, false) },
                { SyncCatalogs.schemas(project, target, false) },
            )
        }
        return DumpWizard.databases(listed.orEmpty(), database)
    }

    /** Reads the tables of [chosen] and builds the choice; false when the read failed or was cancelled. */
    private fun loadTables(chosen: String): Boolean {
        val chosenTarget = target.copy(database = chosen)
        val read = readUnderProgress(chosen, "task.dump.load.title") {
            DumpMessages.tableSchemas(chosenTarget.engine, chosen) {
                SyncCatalogs.schemas(project, chosenTarget, false)
            }.flatMap { schema ->
                ProgressManager.checkCanceled()
                SyncCatalogs.tables(project, chosenTarget, schema).map { TableRef(it.schema, it.name) }
            }
        }
        tablesRead = read != null
        readFor = if (read != null) chosen else null
        // A filter typed for another database would hide rows of this one.
        if (read != null) filterField.text = ""
        choice = DumpTableChoice(
            read.orEmpty(),
            if (DumpWizard.selectionApplies(chosen, database)) {
                selection.tables.map { TableRef(selection.schema, it) }.toSet()
            } else {
                emptySet()
            },
            DumpMessages.decodeExcluded(properties.getValue(DumpMessages.excludedKey(target.engine, target.id, chosen))),
            DumpDefaults.parseNames(properties.getValue(DumpDefaults.SETTING_KEY)),
        )
        return read != null
    }

    // ---- the grid ----

    private fun contentLabel(): String = listOf(bothRadio, structureRadio, dataRadio).first { it.isSelected }.text

    private fun content(): DumpContent = when {
        structureRadio.isSelected -> DumpContent.STRUCTURE
        dataRadio.isSelected -> DumpContent.DATA
        else -> DumpContent.STRUCTURE_AND_DATA
    }

    /** Table names come from the database: never let Swing read them as HTML. A Data box that cannot change looks disabled. */
    private fun createGrid(): JBTable {
        val table = object : JBTable(tableModel) {
            override fun prepareRenderer(renderer: TableCellRenderer, row: Int, column: Int): Component {
                val component = super.prepareRenderer(renderer, row, column)
                component.isEnabled = convertColumnIndexToModel(column) != 1 || tableModel.isCellEditable(row, 1)
                return component
            }
        }
        for (type in listOf(Any::class.java, String::class.java)) {
            (table.getDefaultRenderer(type) as? JComponent)?.putClientProperty("html.disable", true)
        }
        table.columnModel.getColumn(0).preferredWidth = 60
        table.columnModel.getColumn(0).maxWidth = 80
        table.columnModel.getColumn(1).preferredWidth = 60
        table.columnModel.getColumn(1).maxWidth = 80
        table.putClientProperty("terminateEditOnFocusLost", true)
        return table
    }

    private fun gridButton(key: String, action: (List<Int>) -> Unit): JButton =
        JButton(RowcraneBundle.message(key)).apply {
            addActionListener {
                action(choice.visible(filterField.text))
                refresh()
            }
        }

    /**
     * Redraws the grid and the summary and recomputes whether Dump is allowed. Only a new filter changes the rows
     * shown ([reloadRows]); any other change repaints the rows in place, so the selection and the focused row stay.
     */
    private fun refresh(reloadRows: Boolean = false) {
        if (reloadRows) tableModel.reload() else tableModel.repaintRows()
        val summary = format(choice.summary(content()))
        summaryLabel.text = summary
        val recap = choice.recap(content())
        recapDatabase.text = chosen()
        recapContent.text = contentLabel()
        recapTables.text = format(recap.tables)
        recapWithData.text = recap.withData
        recapObjects.text = format(recap.objects)
        onNameChanged()
    }

    private inner class GridModel : AbstractTableModel() {
        private var view: List<Int> = emptyList()
        private val names = listOf("dialog.dump.column.dump", "dialog.dump.column.data", "dialog.dump.column.table")
            .map { RowcraneBundle.message(it) }

        fun reload() {
            view = choice.visible(filterField.text)
            fireTableDataChanged()
        }

        fun repaintRows() {
            if (view.isNotEmpty()) fireTableRowsUpdated(0, view.size - 1)
        }

        override fun getRowCount(): Int = view.size
        override fun getColumnCount(): Int = names.size
        override fun getColumnName(column: Int): String = names[column]
        override fun getColumnClass(column: Int): Class<*> =
            if (column < 2) java.lang.Boolean::class.java else String::class.java

        override fun isCellEditable(row: Int, column: Int): Boolean = when (column) {
            0 -> true
            1 -> choice.dataEditable(view[row], content())
            else -> false
        }

        override fun getValueAt(row: Int, column: Int): Any {
            val index = view[row]
            return when (column) {
                0 -> choice.dump(index)
                1 -> choice.data(index)
                else -> choice.tables[index].let { if (it.schema == null) it.name else "${it.schema}.${it.name}" }
            }
        }

        override fun setValueAt(value: Any?, row: Int, column: Int) {
            val index = view[row]
            when (column) {
                0 -> choice.setDump(index, value == true)
                1 -> choice.setData(index, value == true)
                else -> return
            }
            refresh()
        }
    }

    /** The text of a failed table read: the rule is in `DumpMessages`. */
    private fun tablesFailed(e: Throwable, forDatabase: String): String =
        if (e is ConnectionNotEstablishedException) e.message else format(DumpMessages.tablesFailed(e, forDatabase))

    private fun format(text: MessageText): String = RowcraneBundle.message(text.key, *text.args.toTypedArray())

    // ---- the path ----

    private fun templateProblem() = DumpFileName.check(templateField.text)

    private fun folderProblem(): String? {
        val folder = folderField.text.trim()
        val dir = try {
            Path.of(folder)
        } catch (_: InvalidPathException) {
            null
        }
        return DumpMessages.folderProblem(folder, dir != null && Files.exists(dir), dir != null && Files.isDirectory(dir))
    }

    /** The full path the dump would write at [at], or null when the template or the folder has a problem. */
    private fun fullPath(at: ZonedDateTime): Path? {
        if (templateProblem() != null || folderProblem() != null) return null
        return try {
            Path.of(folderField.text.trim()).resolve(
                DumpFileName.expand(templateField.text, target.displayName, chosen(), target.safety.environment, at),
            )
        } catch (_: InvalidPathException) {
            null
        }
    }

    private fun onNameChanged() {
        pathLabel.text = fullPath(opened)?.let { RowcraneBundle.message("dialog.dump.path", it.toString()) }.orEmpty()
        updateButtons()
        initValidation()
    }

    private fun fileReady(): Boolean = templateProblem() == null && folderProblem() == null && fullPath(opened) != null

    private fun updateButtons() {
        isOKActionEnabled = DumpWizard.canAdvance(step, databaseCombo.selectedItem is String, tablesRead, choice.anyDumped(), fileReady())
    }

    override fun doValidate(): ValidationInfo? {
        if (DumpWizard.canAdvance(step, databaseCombo.selectedItem is String, tablesRead, choice.anyDumped(), fileReady())) return null
        if (!tablesRead) return ValidationInfo(RowcraneBundle.message("dialog.dump.error.tables.unread"))
        if (!choice.anyDumped()) return ValidationInfo(RowcraneBundle.message("dialog.dump.summary.none"))
        templateProblem()?.let { return ValidationInfo(RowcraneBundle.message(DumpMessages.templateProblemKey(it)), templateField) }
        folderProblem()?.let { return ValidationInfo(RowcraneBundle.message(it), folderField) }
        if (fullPath(opened) == null) return ValidationInfo(RowcraneBundle.message("dialog.dump.error.path.invalid"), templateField)
        return null
    }

    // ---- result ----

    override fun doOKAction() {
        val nextStep = DumpWizard.next(step)
        if (nextStep != null) {
            // Back and Next again on the same database keep the grid: the tables are read only when the database changed.
            // A failed or cancelled read keeps the dialog on its step, so the user can try again.
            if (nextStep == DumpStep.TABLES && DumpWizard.mustReadTables(chosen(), readFor) && !loadTables(chosen())) return
            showStep(nextStep)
            return
        }
        // The name is expanded again here, so a dialog left open still writes the time of the press.
        val path = fullPath(ZonedDateTime.now())
        if (!DumpMessages.canDump(tablesRead, templateProblem(), folderProblem(), choice.anyDumped()) || path == null) return
        val excludedKey = DumpMessages.excludedKey(target.engine, target.id, chosen())
        properties.setValue(templateKey, templateField.text)
        properties.setValue(folderKey, folderField.text.trim())
        choice.rememberedAfter(DumpMessages.decodeExcluded(properties.getValue(excludedKey)), content())
            ?.let { properties.setValue(excludedKey, DumpMessages.encodeExcluded(it)) }
        confirmedPath = path
        confirmedDatabase = chosen()
        super.doOKAction()
    }

    /** The choice of the user; call after the dialog was confirmed. */
    fun result(): DumpDialogResult {
        val path = checkNotNull(confirmedPath) { "The dialog was confirmed with an invalid file name" }
        return DumpDialogResult(checkNotNull(confirmedDatabase), choice.options(content()), path)
    }
}

/** Renders a name read from the server as plain text: Swing never reads it as HTML. */
private class PlainNameRenderer : SimpleListCellRenderer<String>() {
    override fun customize(list: javax.swing.JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
        putClientProperty("html.disable", true)
        text = value.orEmpty()
    }
}
