package dev.rowcrane.plugin.environment

import com.intellij.database.view.DatabaseView
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.TableUtil
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.LabelPosition
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import dev.rowcrane.engine.core.Environment
import dev.rowcrane.engine.core.EnvironmentColours
import dev.rowcrane.engine.core.EnvironmentDot
import dev.rowcrane.engine.core.dump.DumpDefaults
import dev.rowcrane.engine.core.sync.MaskMatch
import dev.rowcrane.engine.core.sync.MaskRule
import dev.rowcrane.engine.core.sync.MaskRules
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.datasource.DataSourceColor
import dev.rowcrane.plugin.sync.MaskSettings
import java.awt.Component
import javax.swing.DefaultCellEditor
import javax.swing.JTable
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Settings page: the dump defaults first, then the masking rules of the CSV exports, then the colour of each environment tag. */
class EnvironmentConfigurable : BoundConfigurable(RowcraneBundle.message("configurable.rowcrane.name")) {
    private val maskModel = MaskTableModel()
    private val maskTable = createMaskTable(maskModel)
    private val maskDecorator = ToolbarDecorator.createDecorator(maskTable)
        .disableUpDownActions()
        .setAddAction {
            TableUtil.stopEditing(maskTable)
            maskModel.add(MaskRule(null, MaskMatch.CONTAINS, ""))
            val row = maskModel.rowCount - 1
            maskTable.setRowSelectionInterval(row, row)
            maskTable.scrollRectToVisible(maskTable.getCellRect(row, 0, true))
        }
        .setRemoveAction {
            TableUtil.stopEditing(maskTable)
            maskModel.remove(maskTable.selectedRows.toList())
        }

    override fun createPanel(): DialogPanel {
        val settings = EnvironmentDotSettings.getInstance()
        return panel {
            group(RowcraneBundle.message("settings.dump.group")) {
                row {
                    textArea()
                        .rows(6)
                        .align(Align.FILL)
                        .label(RowcraneBundle.message("settings.dump.excluded"), LabelPosition.TOP)
                        .comment(RowcraneBundle.message("settings.dump.excluded.hint"))
                        .bindText(
                            {
                                val saved = PropertiesComponent.getInstance().getValue(DumpDefaults.SETTING_KEY)
                                DumpDefaults.encodeNames(DumpDefaults.parseNames(saved))
                            },
                            { text: String ->
                                PropertiesComponent.getInstance()
                                    .setValue(DumpDefaults.SETTING_KEY, DumpDefaults.encodeNames(DumpDefaults.parseNames(text)))
                            },
                        )
                }
            }
            group(RowcraneBundle.message("settings.mask.group")) {
                row {
                    comment(RowcraneBundle.message("settings.mask.hint"))
                }
                row {
                    cell(maskDecorator.createPanel())
                        .align(Align.FILL)
                        .onReset { maskModel.load(MaskSettings.rules().rules) }
                        .onIsModified { maskModel.rules() != MaskSettings.rules().rules }
                        .onApply { MaskSettings.save(maskModel.rules()) }
                }
                row {
                    button(RowcraneBundle.message("settings.mask.restore")) { maskModel.load(MaskRules.DEFAULTS.rules) }
                        .comment(RowcraneBundle.message("settings.mask.restore.hint"))
                }
            }
            group(RowcraneBundle.message("settings.environment.group")) {
                row {
                    checkBox(RowcraneBundle.message("settings.environment.colour"))
                        .bindSelected({ EnvironmentColouring.enabled() }, { EnvironmentColouring.setEnabled(it) })
                        .comment(RowcraneBundle.message("settings.environment.colour.hint"))
                }
                for (environment in TAGS) {
                    row(RowcraneBundle.message("environment.${environment.name}") + ":") {
                        comboBox(EnvironmentDot.entries, DotRenderer())
                            .bindItem({ settings.dot(environment) }, { dot -> if (dot != null) settings.setDot(environment, dot) })
                    }
                }
            }
        }
    }

    override fun apply() {
        TableUtil.stopEditing(maskTable)
        MaskRules.problems(maskModel.rules()).firstOrNull()?.let { (index, problem) ->
            throw ConfigurationException(
                RowcraneBundle.message(
                    "settings.mask.invalid", (index + 1).toString(), RowcraneBundle.message("settings.mask.problem.${problem.name}"),
                ),
            )
        }
        super.apply()
        // A colour or the colour setting may have changed: the data sources follow it.
        EnvironmentColouring.applyAll()
        // The dump list is stored normalized (sorted, trimmed): show what was stored, so the page is no longer modified.
        reset()
        for (project in ProjectManager.getInstance().openProjects) {
            DatabaseView.refreshViewNicely(project)
        }
    }

    private companion object {
        val TAGS = listOf(Environment.LOCAL, Environment.DEV, Environment.STAGING, Environment.PRODUCTION)
    }
}

/** The rules being edited: a mutable list of [MaskRule], changed through [setValueAt]. */
private class MaskTableModel : AbstractTableModel() {
    private val rows = ArrayList<MaskRule>()
    private val names = listOf("settings.mask.column.table", "settings.mask.column.match", "settings.mask.column.column")
        .map { RowcraneBundle.message(it) }

    fun rules(): List<MaskRule> = rows.toList()

    fun load(rules: List<MaskRule>) {
        rows.clear()
        rows.addAll(rules)
        fireTableDataChanged()
    }

    fun add(rule: MaskRule) {
        rows.add(rule)
        fireTableRowsInserted(rows.size - 1, rows.size - 1)
    }

    fun remove(indexes: List<Int>) {
        for (index in indexes.sortedDescending()) rows.removeAt(index)
        fireTableDataChanged()
    }

    override fun getRowCount(): Int = rows.size
    override fun getColumnCount(): Int = names.size
    override fun getColumnName(column: Int): String = names[column]
    override fun getColumnClass(column: Int): Class<*> = String::class.java
    override fun isCellEditable(row: Int, column: Int): Boolean = column != 2 || rows[row].match != MaskMatch.WHOLE_ROW

    override fun getValueAt(row: Int, column: Int): Any {
        val rule = rows[row]
        return when (column) {
            0 -> rule.table.orEmpty()
            1 -> matchText(rule.match)
            else -> if (rule.match == MaskMatch.WHOLE_ROW) "" else rule.column
        }
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
        val text = value?.toString().orEmpty().trim()
        val rule = rows[row]
        rows[row] = when (column) {
            0 -> rule.copy(table = text.ifEmpty { null })
            1 -> rule.copy(match = MaskMatch.entries.firstOrNull { matchText(it) == text } ?: rule.match)
            else -> rule.copy(column = text)
        }
        fireTableRowsUpdated(row, row)
    }
}

private fun matchText(match: MaskMatch): String = RowcraneBundle.message("settings.mask.match.${match.name}")

private fun createMaskTable(model: MaskTableModel): JBTable {
    val table = JBTable(model)
    table.preferredScrollableViewportSize = JBUI.size(400, 160)
    // Names come from the user: never let Swing read a cell as HTML. A blank table means any table, shown in grey.
    val renderer = object : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            val blankTable = column == 0 && value == ""
            val shown = if (blankTable) RowcraneBundle.message("settings.mask.any.table") else value
            // Set on every call: the renderer keeps the unselected colour, so a null resets it to the table colour.
            foreground = if (blankTable) NamedColorUtil.getInactiveTextColor() else null
            super.getTableCellRendererComponent(table, shown, isSelected, hasFocus, row, column)
            return this
        }
    }
    renderer.putClientProperty("html.disable", true)
    table.setDefaultRenderer(String::class.java, renderer)
    val matches = ComboBox(MaskMatch.entries.map { matchText(it) }.toTypedArray())
    table.columnModel.getColumn(1).cellEditor = DefaultCellEditor(matches)
    return table
}

private class DotRenderer : SimpleListCellRenderer<EnvironmentDot>() {
    override fun customize(
        list: javax.swing.JList<out EnvironmentDot>,
        value: EnvironmentDot?,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean,
    ) {
        // The circle of the IDE "Set Color" menu for the same palette entry, else a flat circle.
        icon = value?.let { DataSourceColor.circleIcon(EnvironmentColours.ideColour(it)) ?: FlatDotIcon(dotColour(it)) }
        text = value?.let { RowcraneBundle.message("environment.dot.${it.name}") }.orEmpty()
    }
}
