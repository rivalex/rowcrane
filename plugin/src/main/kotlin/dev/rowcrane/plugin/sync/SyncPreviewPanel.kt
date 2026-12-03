package dev.rowcrane.plugin.sync

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.NamedColorUtil
import dev.rowcrane.engine.core.sync.ApplyOutcomeText
import dev.rowcrane.engine.core.sync.Change
import dev.rowcrane.engine.core.sync.Confirmation
import dev.rowcrane.engine.core.sync.Delete
import dev.rowcrane.engine.core.sync.DetailLine
import dev.rowcrane.engine.core.sync.Insert
import dev.rowcrane.engine.core.sync.KeyText
import dev.rowcrane.engine.core.sync.Operation
import dev.rowcrane.engine.core.sync.OutcomeSeverity
import dev.rowcrane.engine.core.sync.PREVIEW_ROW_LIMIT
import dev.rowcrane.engine.core.sync.Preview
import dev.rowcrane.engine.core.sync.SyncApplyRules
import dev.rowcrane.engine.core.sync.SyncCsv
import dev.rowcrane.engine.core.sync.SyncPreviewRules
import dev.rowcrane.engine.core.sync.SyncRequest
import dev.rowcrane.engine.core.sync.TablePreview
import dev.rowcrane.engine.core.sync.Update
import dev.rowcrane.engine.core.sync.ValueText
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer

/** One listed change and whether the user excluded it. */
private class ChangeRow(val change: Change, var excluded: Boolean = false) {
    val operation: Operation = when (change) {
        is Insert -> Operation.INSERT
        is Update -> Operation.UPDATE
        is Delete -> Operation.DELETE
    }
    val key: String = KeyText.of(change.key)
    val changed: String = (change as? Update)?.changed?.joinToString(", ").orEmpty()
}

/**
 * The preview of a compare: the target banner, the counts per table, the changes of the table selected
 * in the summary and the values of the selected change. Apply writes the changes the user did not exclude.
 * Closing the tab does not cancel a compare or an apply that runs: their tasks are not tied to it.
 */
internal class SyncPreviewPanel(
    private val project: Project,
    private val setup: SyncSetup,
    initial: Preview,
) : JPanel(BorderLayout()) {

    private val summaryModel = SummaryModel()
    private val summary = noHtml(JBTable(summaryModel))
    private val changesModel = ChangesModel { refreshApply() }

    // After an apply the rows stay visible, greyed and without a usable checkbox, until the compare that follows the apply ends.
    private val changes = noHtml(
        object : JBTable(changesModel) {
            override fun prepareRenderer(renderer: TableCellRenderer, row: Int, column: Int): Component {
                val component = super.prepareRenderer(renderer, row, column)
                component.isEnabled = !applied
                if (applied) component.foreground = NamedColorUtil.getInactiveTextColor()
                return component
            }
        },
    )
    private val detailModel = DetailModel()
    private val detail = noHtml(JBTable(detailModel))
    private val remaining = JBLabel()

    // Names and values come from the databases: never let Swing read them as HTML.
    private fun noHtml(table: JBTable): JBTable = table.apply {
        for (type in listOf(Any::class.java, String::class.java)) {
            (getDefaultRenderer(type) as? JComponent)?.putClientProperty("html.disable", true)
        }
    }
    private val compareButton = JButton(RowcraneBundle.message("preview.button.compare"))
    private val applyButton = JButton(RowcraneBundle.message("preview.button.apply")).apply { isEnabled = false }
    private val exportButton = JButton(RowcraneBundle.message("preview.button.export"))

    // The result line of an apply: names, counts and a path, so HTML is disabled before any text is set.
    private val status = JBLabel().apply { putClientProperty("html.disable", true) }

    private var preview: Preview = initial
    private var applied = false
    private var uncertain = false
    private var running = false
    private var comparing = false

    // Rows the user excluded before an apply found the data changed: the new preview no longer lists them.
    private var carried: Map<String, Set<List<Any?>>> = emptyMap()

    // The listed changes per table name, with the exclude choice of each.
    private val rowsByTable = LinkedHashMap<String, List<ChangeRow>>()
    private var tables: List<TablePreview> = emptyList()
    private val layoutsByTable = setup.sourceTables.associateBy { it.name }

    init {
        add(banner(), BorderLayout.NORTH)
        val changesPanel = JPanel(BorderLayout()).apply {
            add(JBScrollPane(changes), BorderLayout.CENTER)
            add(remaining, BorderLayout.SOUTH)
        }
        val lower = OnePixelSplitter(true, 0.6f).apply {
            firstComponent = changesPanel
            secondComponent = JBScrollPane(detail)
        }
        val split = OnePixelSplitter(true, 0.4f).apply {
            firstComponent = JBScrollPane(summary)
            secondComponent = lower
        }
        add(split, BorderLayout.CENTER)
        add(
            JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
                add(status)
                add(exportButton)
                add(compareButton)
                add(applyButton)
            },
            BorderLayout.SOUTH,
        )
        summary.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showChanges() }
        changes.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDetail() }
        compareButton.addActionListener { compare(keepStatus = false) }
        applyButton.addActionListener { apply() }
        exportButton.addActionListener { export() }
        show(initial)
    }

    /**
     * Warning for a target that needs production safeguards, info otherwise. The label of the panel is not reachable,
     * so the text is escaped and wrapped in `<html>`: a name from the database is shown as typed, never read as markup.
     */
    private fun banner(): EditorNotificationPanel {
        val target = setup.target
        val safeguards = target.safety.environment.requiresProductionSafeguards
        val level = if (safeguards) EditorNotificationPanel.Status.Warning else EditorNotificationPanel.Status.Info
        return EditorNotificationPanel(level).apply {
            val message = RowcraneBundle.message(
                "preview.banner",
                target.displayName,
                SyncPreviewRules.databaseName(target.engine, target.database, setup.targetSchema)
                    ?: RowcraneBundle.message("preview.banner.no.database"),
                RowcraneBundle.message("environment.${target.safety.environment.name}"),
            )
            text = "<html>" + StringUtil.escapeXmlEntities(message) + "</html>"
        }
    }

    /**
     * Runs a compare in the background. The result replaces the counts and the rows; [keepStatus] keeps the result line of
     * an apply (the compare that follows it) instead of clearing it.
     */
    private fun compare(keepStatus: Boolean) {
        comparing = true
        compareButton.isEnabled = SyncPreviewRules.canCompare(running, comparing)
        refreshApply()
        SyncCompareTask(
            project, setup, onResult = { show(it, keepStatus) },
            onDone = {
                comparing = false
                compareButton.isEnabled = SyncPreviewRules.canCompare(running, comparing)
                refreshApply()
            },
        ).queue()
    }

    /** A new compare: nothing is applied, no row is carried over. */
    private fun show(preview: Preview, keepStatus: Boolean = false) {
        carried = emptyMap()
        applied = false
        uncertain = false
        if (!keepStatus) showStatus(null)
        showPreview(preview)
    }

    /** Shows [text] in place of the status text, in the error colour for an [OutcomeSeverity.ERROR]; null clears it. */
    private fun showStatus(text: ApplyOutcomeText?) {
        status.foreground = if (text?.severity == OutcomeSeverity.ERROR) NamedColorUtil.getErrorForeground() else JBColor.foreground()
        status.text = text?.let { RowcraneBundle.message(it.key, *it.args.toTypedArray()) }.orEmpty()
    }

    private fun showPreview(preview: Preview) {
        this.preview = preview
        tables = preview.tables
        rowsByTable.clear()
        for (t in preview.tables) rowsByTable[t.table] = t.changes.take(PREVIEW_ROW_LIMIT).map { ChangeRow(it) }
        summaryModel.fireTableDataChanged()
        if (tables.isNotEmpty()) summary.setRowSelectionInterval(0, 0) else showChanges()
        refreshApply()
    }

    /** The key values of the rows to leave out: the ones carried over plus the ones the user ticked. */
    private fun excludedKeys(): Map<String, Set<List<Any?>>> {
        val ticked = rowsByTable.mapValues { (_, rows) -> rows.filter { it.excluded }.map { it.change.key }.toSet() }
        return ticked.keys.plus(carried.keys).associateWith { (ticked[it] ?: emptySet()) + (carried[it] ?: emptySet()) }
    }

    private fun refreshApply() {
        val request = SyncApplyRules.withExcluded(setup.request(), excludedKeys())
        applyButton.isEnabled = SyncPreviewRules.canApply(
            running, comparing, applied, uncertain, SyncApplyRules.changesToWrite(request, preview),
        )
    }

    private fun apply() {
        val request = SyncApplyRules.withExcluded(setup.request(), excludedKeys())
        if (SyncApplyRules.changesToWrite(request, preview) == 0) return
        if (!confirmed(request)) return
        running = true
        compareButton.isEnabled = SyncPreviewRules.canCompare(running, comparing)
        refreshApply()
        SyncApplyTask(
            project, setup, request, SyncApplyRules.approvedFingerprint(request, preview),
            onApplied = {
                applied = true
                showStatus(it)
                changes.repaint()
                // The counts and rows are those of the preview that was applied: compare again, keeping the result line.
                compare(keepStatus = true)
            },
            onChanged = {
                carried = request.excluded
                showStatus(ApplyOutcomeText("notification.sync.changed", emptyList(), OutcomeSeverity.WARNING))
                showPreview(it.preview)
            },
            onUncertain = {
                uncertain = true
                showStatus(it)
            },
            onDone = {
                running = false
                compareButton.isEnabled = SyncPreviewRules.canCompare(running, comparing)
                refreshApply()
            },
        ).queue()
    }

    /** Asks what the target requires: a yes, or the name of the target database typed in full. */
    private fun confirmed(request: SyncRequest): Boolean {
        val target = setup.target
        val safety = target.safety
        val confirmation = SyncApplyRules.confirmation(safety.environment, setup.operations)
        val text = SyncPreviewRules.confirmationText(
            confirmation, target.engine, target.displayName, target.database, setup.targetSchema,
            RowcraneBundle.message("preview.banner.no.database"),
            RowcraneBundle.message("environment.${safety.environment.name}"),
            request, preview,
        ) ?: return true
        val message = RowcraneBundle.message(text.key, *text.args.toTypedArray())
        val title = RowcraneBundle.message("dialog.sync.apply.title")
        return when (confirmation) {
            Confirmation.NONE -> true
            Confirmation.CONFIRM ->
                Messages.showYesNoDialog(project, message, title, Messages.getWarningIcon()) == Messages.YES
            Confirmation.TYPED_NAME -> {
                val expected = SyncApplyRules.expectedName(target.engine, target.database, setup.targetSchema)
                if (expected == null) {
                    RowcraneNotifier.warning(project, RowcraneBundle.message("notification.sync.apply.no.name"))
                    return false
                }
                val typed = Messages.showInputDialog(project, message, title, Messages.getWarningIcon())
                if (typed != null && !SyncApplyRules.typedMatches(typed, expected)) {
                    RowcraneNotifier.warning(project, RowcraneBundle.message("notification.sync.apply.name.mismatch"))
                }
                SyncApplyRules.typedMatches(typed, expected)
            }
        }
    }

    /** Writes every change of every table to a CSV file chosen by the user (the file can hold production data). */
    private fun export() {
        val descriptor = FileSaverDescriptor(
            RowcraneBundle.message("preview.export.title"), RowcraneBundle.message("preview.export.description"), "csv",
        )
        val wrapper = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            .save(RowcraneBundle.message("preview.export.file")) ?: return
        val path = wrapper.file.toPath()
        val tablesNow = tables
        val excluded = excludedKeys()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                SyncCsv.write(path, SyncCsv.csv(tablesNow, layoutsByTable, excluded, MaskSettings.rules()))
                RowcraneNotifier.info(project, RowcraneBundle.message("notification.sync.export.done", path.toString()))
            } catch (e: Exception) {
                // Any failure (a file system error or an unexpected one) is reported: the user must know the file is not there.
                RowcraneNotifier.error(project, RowcraneBundle.message("error.sync.export", path.toString()))
            }
        }
    }

    private fun showChanges() {
        val index = summary.selectedRow
        val selected = tables.getOrNull(index)
        changesModel.rows = selected?.let { rowsByTable[it.table] }.orEmpty()
        changesModel.fireTableDataChanged()
        val extra = (selected?.changes?.size ?: 0) - PREVIEW_ROW_LIMIT
        remaining.text = if (extra > 0) RowcraneBundle.message("preview.changes.remaining", extra.toString()) else ""
        showDetail()
    }

    /** The values of the selected change: changed columns of an update, source values of an insert, target values of a delete. */
    private fun showDetail() {
        val row = changesModel.rows.getOrNull(changes.selectedRow.takeIf { it >= 0 } ?: -1)
        val table = tables.getOrNull(summary.selectedRow)
        val layout = table?.let { layoutsByTable[it.table] }
        detailModel.lines = if (row == null || layout == null) emptyList() else SyncPreviewRules.detail(row.change, layout)
        detailModel.fireTableDataChanged()
    }

    private inner class SummaryModel : AbstractTableModel() {
        private val names = listOf(
            "preview.column.table", "preview.column.insert", "preview.column.update", "preview.column.delete",
            "preview.column.unchanged", "preview.column.null.keys", "preview.column.missing.parents",
        ).map { RowcraneBundle.message(it) }

        override fun getRowCount(): Int = tables.size
        override fun getColumnCount(): Int = names.size
        override fun getColumnName(column: Int): String = names[column]

        override fun getValueAt(row: Int, column: Int): Any {
            val t = tables[row]
            return when (column) {
                0 -> t.table
                1 -> t.counts.inserts
                2 -> t.counts.updates
                3 -> t.counts.deletes
                4 -> t.unchanged
                5 -> "${t.sourceNullKeys} / ${t.targetNullKeys}"
                else -> t.missingParents.joinToString("; ") {
                    RowcraneBundle.message("preview.missing.parent", it.columns.joinToString(","), it.refTable, it.count.toString())
                }
            }
        }
    }

    private inner class ChangesModel(private val onToggle: () -> Unit) : AbstractTableModel() {
        var rows: List<ChangeRow> = emptyList()
        private val names = listOf(
            "preview.column.exclude", "preview.column.operation", "preview.column.key", "preview.column.changed",
        ).map { RowcraneBundle.message(it) }

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = names.size
        override fun getColumnName(column: Int): String = names[column]
        override fun getColumnClass(column: Int): Class<*> = if (column == 0) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(row: Int, column: Int): Boolean = column == 0 && !applied

        override fun getValueAt(row: Int, column: Int): Any = when (column) {
            0 -> rows[row].excluded
            1 -> RowcraneBundle.message("preview.operation.${rows[row].operation.name}")
            2 -> rows[row].key
            else -> rows[row].changed
        }

        override fun setValueAt(value: Any?, row: Int, column: Int) {
            if (applied) return
            if (column == 0) rows[row].excluded = value == true
            fireTableCellUpdated(row, column)
            if (column == 0) onToggle()
        }
    }

    /** Read-only: the column with the target and the source value of the selected change. */
    private class DetailModel : AbstractTableModel() {
        var lines: List<DetailLine> = emptyList()
        private val names = listOf("preview.detail.column", "preview.detail.target", "preview.detail.source")
            .map { RowcraneBundle.message(it) }

        override fun getRowCount(): Int = lines.size
        override fun getColumnCount(): Int = names.size
        override fun getColumnName(column: Int): String = names[column]
        override fun isCellEditable(row: Int, column: Int): Boolean = false

        override fun getValueAt(row: Int, column: Int): Any {
            val line = lines[row]
            return when (column) {
                0 -> line.column
                1 -> if (line.hasTarget) ValueText.display(line.target) else ""
                else -> if (line.hasSource) ValueText.display(line.source) else ""
            }
        }
    }
}
