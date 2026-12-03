package dev.rowcrane.plugin.dump

import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.BottomGap
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.TopGap
import com.intellij.util.ui.JBFont
import dev.rowcrane.plugin.RowcraneBundle

/** A bold label for a value that may come from outside the plugin: HTML is disabled. */
internal fun boldLabel(): JBLabel = plainLabel("").apply { font = JBFont.label().asBold() }

/**
 * The header of a wizard step: the title, very large and bold, the line that says what the step is for right under
 * it, and a separator before the content.
 */
internal fun Panel.stepHeader(key: String) {
    row { label(RowcraneBundle.message(key)).applyToComponent { font = JBFont.h0().asBold().biggerOn(10f) } }
        .bottomGap(BottomGap.NONE)
    row { comment(RowcraneBundle.message("$key.hint")) }.topGap(TopGap.NONE)
    separator().bottomGap(BottomGap.MEDIUM)
}

/** A label that shows text from outside the plugin (a name, a path): HTML is disabled before the text is set. */
internal fun plainLabel(text: String): JBLabel = JBLabel().apply {
    putClientProperty("html.disable", true)
    this.text = text
}
