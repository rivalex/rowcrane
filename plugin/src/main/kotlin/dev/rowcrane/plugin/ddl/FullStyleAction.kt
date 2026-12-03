package dev.rowcrane.plugin.ddl

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.IconLoader
import dev.rowcrane.engine.core.model.DdlStyle

/**
 * Title bar toggle of the Rowcrane tool window: selected means [DdlStyle.FULL], otherwise [DdlStyle.CLEAN].
 */
class FullStyleAction : ToggleAction(), DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        super.update(e)
        // The icon shows the style in use: grey lines for the clean style, coloured keywords for the full one.
        e.presentation.icon = if (isSelected(e)) FULL_ICON else SMART_ICON
    }

    override fun isSelected(e: AnActionEvent): Boolean =
        e.project?.service<DdlStyleState>()?.style == DdlStyle.FULL

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        e.project?.service<DdlStyleState>()?.style = if (state) DdlStyle.FULL else DdlStyle.CLEAN
    }

    private companion object {
        val SMART_ICON = IconLoader.getIcon("/icons/ddlSmart.svg", FullStyleAction::class.java)
        val FULL_ICON = IconLoader.getIcon("/icons/ddlFull.svg", FullStyleAction::class.java)
    }
}
