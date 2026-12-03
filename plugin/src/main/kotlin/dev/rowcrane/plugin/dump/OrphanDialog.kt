package dev.rowcrane.plugin.dump

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.builder.panel
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.OrphanChoice
import dev.rowcrane.engine.core.dump.OrphanForeignKey
import dev.rowcrane.engine.core.dump.RestoreUiRules
import dev.rowcrane.plugin.RowcraneBundle
import java.awt.Dimension
import java.awt.Toolkit
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.Timer

/**
 * Asks, once, what to do with each foreign key that existing rows violate. One row per key with only the choices the
 * engine allows for it, the first choice selected. A note says what the restore holds while this dialog is shown
 * (PostgreSQL: its tables are locked; MySQL: the existing tables of the target are neither locked nor changed) and
 * that the restore is aborted after the timeout; the text depends on [engine] ([RestoreUiRules.orphanNoteKey]).
 * Cancel, closing it, the timeout of [RestoreUiRules.ORPHAN_DIALOG_TIMEOUT] and the cancel button of the task's [indicator] (checked every [CANCEL_CHECK_MILLIS] ms) give [OrphanChoice.ABORT] for
 * every key.
 */
internal class OrphanDialog(
    project: Project?,
    private val engine: Engine,
    private val keys: List<OrphanForeignKey>,
    private val indicator: ProgressIndicator,
) : DialogWrapper(project) {

    private val combos: List<ComboBox<OrphanChoice>> = keys.map { key ->
        ComboBox(RestoreUiRules.orphanChoices(key).toTypedArray()).apply {
            renderer = object : SimpleListCellRenderer<OrphanChoice>() {
                override fun customize(list: JList<out OrphanChoice>, value: OrphanChoice?, index: Int, selected: Boolean, hasFocus: Boolean) {
                    putClientProperty("html.disable", true)
                    text = value?.let { RowcraneBundle.message("dialog.orphan.choice." + it.name.lowercase()) }.orEmpty()
                }
            }
            if (itemCount > 0) selectedIndex = 0
        }
    }

    private val timer = Timer(RestoreUiRules.ORPHAN_DIALOG_TIMEOUT.toMillis().toInt()) {
        close(CANCEL_EXIT_CODE)
    }.apply { isRepeats = false }

    /** Closes the dialog once the task was cancelled; stopped in [dispose]. */
    private val cancelWatch = Timer(CANCEL_CHECK_MILLIS) {
        if (indicator.isCanceled) close(CANCEL_EXIT_CODE)
    }

    init {
        title = RowcraneBundle.message("dialog.orphan.title")
        setOKButtonText(RowcraneBundle.message("dialog.orphan.ok"))
        // The texts wrap at a fixed width: a narrower dialog would only clip them behind a scrollbar.
        isResizable = false
        init()
        timer.start()
        cancelWatch.start()
    }

    override fun createCenterPanel(): JComponent {
        val content = panel {
            row {
                cell(wrappedPlainText(RowcraneBundle.message(RestoreUiRules.orphanNoteKey(engine), RestoreUiRules.ORPHAN_DIALOG_TIMEOUT.toMinutes()), TEXT_WIDTH))
            }
            row { cell(wrappedPlainText(RowcraneBundle.message("dialog.orphan.intro"), TEXT_WIDTH)) }
            keys.forEachIndexed { index, key ->
                separator()
                row { cell(wrappedPlainText(plainTitle(key), TEXT_WIDTH, bold = true)) }
                row(RowcraneBundle.message("dialog.orphan.referenced")) { cell(plainLabel(name(key.referenced))) }
                row(RowcraneBundle.message("dialog.orphan.rows")) { cell(plainLabel(key.orphanRows.toString())) }
                row(RowcraneBundle.message("dialog.orphan.choice")) { cell(combos[index]) }
            }
        }
        return JBScrollPane(content).apply {
            border = null
            // At most 60% of the screen height: a longer list scrolls, its width leaves room for the scrollbar.
            val wanted = preferredSize
            val limit = (Toolkit.getDefaultToolkit().screenSize.height * MAX_HEIGHT_SHARE).toInt()
            preferredSize = if (wanted.height <= limit) wanted else Dimension(wanted.width + verticalScrollBar.preferredSize.width, limit)
        }
    }

    private fun plainTitle(key: OrphanForeignKey): String = RowcraneBundle.message("dialog.orphan.key", name(key.table), key.name)

    private fun name(table: TableRef): String = (table.schema?.let { "$it." } ?: "") + table.name

    override fun dispose() {
        timer.stop()
        cancelWatch.stop()
        super.dispose()
    }

    private companion object {
        /** Width, in unscaled pixels, at which the texts wrap. */
        const val TEXT_WIDTH = 560

        /** How often the cancel button of the task is looked at. */
        const val CANCEL_CHECK_MILLIS = 500

        /** The list is never taller than this share of the screen height. */
        const val MAX_HEIGHT_SHARE = 0.6
    }

    /** The choice per key after the dialog closed: what the user picked on OK, [OrphanChoice.ABORT] for every key otherwise. */
    fun choices(): Map<OrphanForeignKey, OrphanChoice> =
        if (exitCode == OK_EXIT_CODE) {
            keys.indices.associate { keys[it] to (combos[it].selectedItem as? OrphanChoice ?: OrphanChoice.ABORT) }
        } else {
            keys.associateWith { OrphanChoice.ABORT }
        }
}
