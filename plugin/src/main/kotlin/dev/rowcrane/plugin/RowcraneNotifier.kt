package dev.rowcrane.plugin

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil

/**
 * Shows balloon notifications through the Rowcrane notification group.
 * Content is plain text: every line is XML-escaped here because the platform renders it as HTML, and the lines are
 * joined with `<br>` because a plain newline does not break a line there.
 */
object RowcraneNotifier {
    private const val GROUP_ID = "Rowcrane"

    fun info(project: Project, content: String) = notify(project, content, NotificationType.INFORMATION)

    fun warning(project: Project, content: String) = notify(project, content, NotificationType.WARNING)

    fun error(project: Project, content: String) = notify(project, content, NotificationType.ERROR)

    private fun notify(project: Project, content: String, type: NotificationType) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(content.lines().joinToString("<br>") { StringUtil.escapeXmlEntities(it) }, type)
            .notify(project)
    }
}
