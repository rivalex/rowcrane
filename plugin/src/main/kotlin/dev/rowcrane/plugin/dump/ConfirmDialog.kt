package dev.rowcrane.plugin.dump

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.rowcrane.engine.core.dump.RestoreUiRules
import dev.rowcrane.plugin.RowcraneBundle
import java.awt.Dimension
import java.awt.Font
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/** Width, in unscaled pixels, at which the text of a confirmation wraps. */
internal const val CONFIRM_TEXT_WIDTH = 520

/**
 * Plain text that wraps at [width] unscaled pixels. A label cannot wrap without HTML, and text from a database or a
 * dump must never be read as HTML, so this is a read-only text area that looks like a label.
 */
internal fun wrappedPlainText(text: String, width: Int = CONFIRM_TEXT_WIDTH, bold: Boolean = false): JBTextArea =
    JBTextArea(text).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        font = UIUtil.getLabelFont().let { if (bold) it.deriveFont(Font.BOLD) else it }
        val scaled = JBUI.scale(width)
        // A text area asks for its height only once it has a width.
        setSize(scaled, Short.MAX_VALUE.toInt())
        preferredSize = Dimension(scaled, preferredSize.height)
    }

/**
 * The confirmation of a restore: the [message] as plain text wrapped at [CONFIRM_TEXT_WIDTH], and, when [typedName] is
 * given, a field whose content must be that name for OK to be enabled ([RestoreUiRules.typedMatches]).
 */
internal class ConfirmDialog(
    project: Project?,
    title: String,
    private val message: String,
    private val typedName: String? = null,
) : DialogWrapper(project) {

    private val typedField = JBTextField()

    init {
        this.title = title
        setOKButtonText(RowcraneBundle.message("dialog.restore.ok"))
        typedField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refresh()
        })
        // The texts wrap at a fixed width: a narrower dialog would only clip them behind a scrollbar.
        isResizable = false
        init()
        refresh()
    }

    override fun createCenterPanel(): JComponent = panel {
        row {
            icon(Messages.getWarningIcon()).gap(RightGap.SMALL)
            cell(wrappedPlainText(message))
        }
        if (typedName != null) {
            row { cell(wrappedPlainText(RowcraneBundle.message("dialog.restore.confirm.typed", typedName))) }
            row { cell(typedField).align(AlignX.FILL) }
        }
    }

    override fun getPreferredFocusedComponent(): JComponent? = if (typedName != null) typedField else super.getPreferredFocusedComponent()

    private fun refresh() {
        isOKActionEnabled = typedName == null || RestoreUiRules.typedMatches(typedField.text, typedName)
    }
}
