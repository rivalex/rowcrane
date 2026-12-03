package dev.rowcrane.plugin.compare

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.Project
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import dev.rowcrane.engine.core.compare.CompareFilter
import dev.rowcrane.engine.core.compare.CompareLine
import dev.rowcrane.engine.core.compare.CompareMode
import dev.rowcrane.engine.core.compare.QuickCompareCsv
import dev.rowcrane.engine.core.compare.QuickCompareRules
import dev.rowcrane.engine.core.compare.TableComparison
import dev.rowcrane.engine.core.sync.Change
import dev.rowcrane.engine.core.sync.Delete
import dev.rowcrane.engine.core.sync.Insert
import dev.rowcrane.engine.core.sync.KeyText
import dev.rowcrane.engine.core.sync.SyncCsv
import dev.rowcrane.engine.core.sync.Update
import dev.rowcrane.engine.core.sync.ValueText
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datasource.DataSourceColor
import dev.rowcrane.plugin.environment.FlatDotIcon
import dev.rowcrane.plugin.sync.MaskSettings
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.JToggleButton
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellRenderer

/** The background of a column whose values differ in the selected row. */
private val DIFFERENT_BACKGROUND = JBColor(Color(0xFFF2CC), Color(0x4A4430))

/** The Result cell of a table: the outcome, the reason when only the counts are compared, and a tooltip. */
private class ResultCell(val outcome: String, val reason: String?, val tooltip: String?) {
    override fun toString(): String = outcome
}

/** One listed difference of the selected table. */
private class DifferenceRow(val change: Change) {
    val where: String = RowcraneBundle.message(
        "compare.where." + when (change) {
            is Insert -> "ONLY_A"
            is Delete -> "ONLY_B"
            is Update -> "DIFFERENT"
        },
    )
    val key: String = KeyText.of(change.key)
    val changed: String = (change as? Update)?.changed?.joinToString(", ").orEmpty()
}

/**
 * The result of a Quick Compare: the summary per table with the filters and, for a table compared row by row, its listed
 * differences and the values of the selected one. Compare Again runs the compare once more with the same choices and
 * replaces the result; Export CSV writes the differences with the masking rules of the settings.
 */
internal class QuickComparePanel(
    private val project: Project,
    private val choice: QuickCompareChoice,
    initial: QuickCompareResult,
) : JPanel(BorderLayout()) {

    private val sameEngine = choice.a.target.engine == choice.b.target.engine

    private var tables: List<TableComparison> = emptyList()
    private var shown: List<TableComparison> = emptyList()
    private var filter = CompareFilter.ALL

    private val summaryModel = SummaryModel()
    private val summary = noHtml(JBTable(summaryModel)).apply {
        setDefaultRenderer(Long::class.javaObjectType, NumberRenderer())
        setDefaultRenderer(ResultCell::class.java, ResultRenderer())
        autoCreateRowSorter = true
    }
    private val rowsModel = RowsModel()
    private val rowsTable = noHtml(JBTable(rowsModel))
    private val rowsTitle = SimpleColoredComponent()
    private val remaining = JBLabel()
    private val detailModel = DetailModel()
    private val detail = noHtml(
        object : JBTable(detailModel) {
            override fun prepareRenderer(renderer: TableCellRenderer, row: Int, column: Int): Component {
                val component = super.prepareRenderer(renderer, row, column)
                // Set on every call: the default renderer keeps the last colour as its unselected background.
                if (!isRowSelected(row)) {
                    component.background =
                        if (detailModel.lines.getOrNull(row)?.differs == true) DIFFERENT_BACKGROUND else background
                }
                return component
            }
        },
    )
    private val detailTitle = SimpleColoredComponent()

    private val filterButtons = CompareFilter.entries.associateWith { JToggleButton() }
    private val nameField = SearchTextField(false)

    private val againButton = JButton(RowcraneBundle.message("compare.again"))
    private val exportButton = JButton(RowcraneBundle.message("compare.export"))
    private val whenLabel = JBLabel().apply { putClientProperty("html.disable", true) }

    init {
        add(header(), BorderLayout.NORTH)
        val center = JPanel(BorderLayout())
        if (sameEngine) {
            center.add(filterBar(), BorderLayout.NORTH)
            val rowsPanel = JPanel(BorderLayout()).apply {
                add(rowsTitle, BorderLayout.NORTH)
                add(JBScrollPane(rowsTable), BorderLayout.CENTER)
                add(remaining, BorderLayout.SOUTH)
            }
            val detailPanel = JPanel(BorderLayout()).apply {
                add(detailTitle, BorderLayout.NORTH)
                add(JBScrollPane(detail), BorderLayout.CENTER)
            }
            val lower = OnePixelSplitter(false, 0.45f).apply {
                firstComponent = rowsPanel
                secondComponent = detailPanel
            }
            val split = OnePixelSplitter(true, 0.5f).apply {
                firstComponent = JBScrollPane(summary)
                secondComponent = lower
            }
            center.add(split, BorderLayout.CENTER)
        } else {
            center.add(JBScrollPane(summary), BorderLayout.CENTER)
        }
        add(center, BorderLayout.CENTER)
        summary.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showRows() }
        rowsTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDetail() }
        againButton.addActionListener { again() }
        exportButton.addActionListener { export() }
        show(initial)
    }

    // Names and values come from the databases: never let Swing read them as HTML.
    private fun noHtml(table: JBTable): JBTable = table.apply {
        for (type in listOf(Any::class.java, String::class.java)) {
            (getDefaultRenderer(type) as? JComponent)?.putClientProperty("html.disable", true)
        }
    }

    private fun header(): JComponent {
        val sides = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(sideLine("dialog.compare.side.a", choice.a))
            add(sideLine("dialog.compare.side.b", choice.b))
            add(whenLabel)
        }
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
            add(exportButton)
            add(againButton)
        }
        val top = JPanel(BorderLayout()).apply {
            add(sides, BorderLayout.CENTER)
            add(buttons, BorderLayout.EAST)
        }
        if (sameEngine) return top
        return JPanel(BorderLayout()).apply {
            add(top, BorderLayout.CENTER)
            add(
                EditorNotificationPanel(EditorNotificationPanel.Status.Warning).apply {
                    text = RowcraneBundle.message("compare.banner.engines")
                },
                BorderLayout.NORTH,
            )
        }
    }

    /** The side letter, the data source with its colour dot, the database or schema and the engine. */
    private fun sideLine(letterKey: String, side: QuickCompareSide): JComponent = SimpleColoredComponent().apply {
        icon = DataSourceColor.of(project, side.dataSource)?.let { FlatDotIcon(it) }
        append(RowcraneBundle.message(letterKey), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
        append("  " + side.target.displayName)
        val place = listOfNotNull(side.target.database, side.schema).joinToString(".")
        val engine = RowcraneBundle.message("compare.engine.${side.target.engine.name}")
        append("  $place  $engine", SimpleTextAttributes.GRAYED_ATTRIBUTES)
    }

    private fun filterBar(): JComponent {
        val group = ButtonGroup()
        val bar = JPanel(FlowLayout(FlowLayout.LEFT))
        for ((entry, button) in filterButtons) {
            group.add(button)
            button.isSelected = entry == CompareFilter.ALL
            button.addActionListener {
                filter = entry
                applyFilter()
            }
            bar.add(button)
        }
        bar.add(JBLabel(RowcraneBundle.message("compare.filter.name")))
        bar.add(nameField)
        nameField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = applyFilter()
        })
        return bar
    }

    /** Shows a new [result]: the counts of the filter buttons, the summary and the time of the compare. */
    private fun show(result: QuickCompareResult) {
        tables = result.tables
        for ((entry, button) in filterButtons) {
            val count = tables.count { QuickCompareRules.matches(entry, it.pair.mode, it.outcome) }
            button.text = RowcraneBundle.message("compare.filter.${entry.name}", count)
        }
        val at = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(result.finishedAt))
        whenLabel.text = RowcraneBundle.message("compare.when", at, "%.1f".format(Locale.ROOT, result.elapsedMillis / 1000.0))
        applyFilter()
    }

    /** The tables of the filter button and of the name field; with different engines every table. */
    private fun applyFilter() {
        shown = if (sameEngine) {
            tables.filter {
                QuickCompareRules.matches(filter, it.pair.mode, it.outcome) &&
                    QuickCompareRules.nameMatches(nameOf(it), nameField.text)
            }
        } else {
            tables
        }
        summaryModel.fireTableDataChanged()
        if (shown.isNotEmpty()) summary.setRowSelectionInterval(0, 0) else showRows()
    }

    private fun again() {
        againButton.isEnabled = false
        QuickCompareTask(project, choice, onResult = { show(it) }, onDone = { againButton.isEnabled = true }).queue()
    }

    /** Writes every difference of every table to a CSV file chosen by the user (the file can hold production data). */
    private fun export() {
        val descriptor = FileSaverDescriptor(
            RowcraneBundle.message("compare.export.title"), RowcraneBundle.message("compare.export.description"), "csv",
        )
        val wrapper = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            .save(RowcraneBundle.message("compare.export.file")) ?: return
        val path = wrapper.file.toPath()
        val tablesNow = tables
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                SyncCsv.write(path, QuickCompareCsv.csv(tablesNow, MaskSettings.rules()))
                RowcraneNotifier.info(project, RowcraneBundle.message("notification.compare.export.done", path.toString()))
            } catch (e: Exception) {
                // Any failure (a file system error or an unexpected one) is reported: the user must know the file is not there.
                RowcraneNotifier.error(project, RowcraneBundle.message("error.compare.export", path.toString()))
            }
        }
    }

    private fun nameOf(table: TableComparison): String = (table.pair.a ?: table.pair.b)?.name.orEmpty()

    private fun selectedComparison(): TableComparison? {
        val row = summary.selectedRow
        if (row < 0) return null
        return shown.getOrNull(summary.convertRowIndexToModel(row))
    }

    /** The listed differences of the selected table and what is not listed. */
    private fun showRows() {
        val selected = selectedComparison()
        val comparison = selected?.rows
        rowsModel.rows = if (selected?.pair?.mode == CompareMode.ROWS && comparison != null) comparison.listed.map { DifferenceRow(it) } else emptyList()
        rowsModel.fireTableDataChanged()
        rowsTitle.clear()
        if (selected != null && comparison != null) {
            rowsTitle.append(RowcraneBundle.message("compare.rows.title", nameOf(selected)))
            val key = selected.pair.a?.primaryKey?.columns.orEmpty().joinToString(", ")
            rowsTitle.append("  $key", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
        val extra = if (comparison == null) 0L else comparison.onlyA + comparison.onlyB + comparison.different - comparison.listed.size
        remaining.text = if (extra > 0) RowcraneBundle.message("compare.rows.remaining", extra.toString()) else ""
        showDetail()
    }

    /** The values of the selected difference, column by column. */
    private fun showDetail() {
        val row = rowsModel.rows.getOrNull(rowsTable.selectedRow.takeIf { it >= 0 } ?: -1)
        val layout = selectedComparison()?.layout
        detailModel.lines = if (row == null || layout == null) emptyList() else QuickCompareRules.detail(row.change, layout)
        detailModel.fireTableDataChanged()
        detailTitle.clear()
        if (row != null) detailTitle.append(RowcraneBundle.message("compare.detail.title", row.key))
    }

    // ---- renderers and models ----

    /** A number right aligned with thousands separators; no value is an empty cell. */
    private class NumberRenderer : DefaultTableCellRenderer() {
        init {
            horizontalAlignment = SwingConstants.RIGHT
            putClientProperty("html.disable", true)
        }

        override fun setValue(value: Any?) {
            text = (value as? Long)?.let { NumberFormat.getIntegerInstance().format(it) }.orEmpty()
        }
    }

    /** The outcome, then the reason of a counts only table in grey. */
    private class ResultRenderer : ColoredTableCellRenderer() {
        override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
            val cell = value as? ResultCell
            toolTipText = cell?.tooltip
            if (cell == null) return
            append(cell.outcome)
            cell.reason?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        }
    }

    private class Column(val key: String, val type: Class<*>, val value: (TableComparison) -> Any?)

    private fun resultOf(table: TableComparison): ResultCell {
        val reason = table.pair.reason?.takeIf { table.pair.mode == CompareMode.COUNTS }
        val notCompared = table.pair.notCompared.size
        return ResultCell(
            RowcraneBundle.message("compare.outcome.${table.outcome.name}"),
            reason?.let { RowcraneBundle.message("compare.counts.${it.name}") },
            if (notCompared > 0) RowcraneBundle.message("compare.not.compared", notCompared) else null,
        )
    }

    private inner class SummaryModel : AbstractTableModel() {
        private val number = Long::class.javaObjectType
        private val columns: List<Column> = if (sameEngine) {
            listOf(
                Column("table", String::class.java) { nameOf(it) },
                Column("rowsA", number) { it.rowsA },
                Column("rowsB", number) { it.rowsB },
                Column("onlyA", number) { it.rows?.onlyA },
                Column("onlyB", number) { it.rows?.onlyB },
                Column("different", number) { it.rows?.different },
                Column("same", number) { it.rows?.same },
                Column("result", ResultCell::class.java) { resultOf(it) },
            )
        } else {
            listOf(
                Column("table", String::class.java) { nameOf(it) },
                Column("rowsA", number) { it.rowsA },
                Column("rowsB", number) { it.rowsB },
                Column("difference", number) { table -> table.rowsA?.let { a -> table.rowsB?.let { b -> a - b } } },
                Column("result", ResultCell::class.java) { resultOf(it) },
            )
        }

        override fun getRowCount(): Int = shown.size
        override fun getColumnCount(): Int = columns.size
        override fun getColumnName(column: Int): String = RowcraneBundle.message("compare.column.${columns[column].key}")
        override fun getColumnClass(column: Int): Class<*> = columns[column].type
        override fun isCellEditable(row: Int, column: Int): Boolean = false
        override fun getValueAt(row: Int, column: Int): Any? = columns[column].value(shown[row])
    }

    private class RowsModel : AbstractTableModel() {
        var rows: List<DifferenceRow> = emptyList()
        private val names = listOf("compare.column.where", "compare.column.key", "compare.column.changed")
            .map { RowcraneBundle.message(it) }

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = names.size
        override fun getColumnName(column: Int): String = names[column]
        override fun isCellEditable(row: Int, column: Int): Boolean = false

        override fun getValueAt(row: Int, column: Int): Any = when (column) {
            0 -> rows[row].where
            1 -> rows[row].key
            else -> rows[row].changed
        }
    }

    /** Read-only: the column with the A and the B value of the selected difference. */
    private class DetailModel : AbstractTableModel() {
        var lines: List<CompareLine> = emptyList()
        private val names = listOf("compare.column.detail.column", "compare.column.detail.a", "compare.column.detail.b")
            .map { RowcraneBundle.message(it) }

        override fun getRowCount(): Int = lines.size
        override fun getColumnCount(): Int = names.size
        override fun getColumnName(column: Int): String = names[column]
        override fun isCellEditable(row: Int, column: Int): Boolean = false

        override fun getValueAt(row: Int, column: Int): Any {
            val line = lines[row]
            return when (column) {
                0 -> line.column
                1 -> if (line.hasA) ValueText.plain(line.a) else ""
                else -> if (line.hasB) ValueText.plain(line.b) else ""
            }
        }
    }
}
