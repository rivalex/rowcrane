package dev.rowcrane.plugin.ddl

import com.intellij.database.model.basic.BasicElement
import com.intellij.database.view.DatabaseView
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import javax.swing.Timer

private const val POLL_INTERVAL_MS = 300

/**
 * Polls the Database tool window selection while the Rowcrane tool window is visible.
 * Runs on the Swing EDT; the cost of each read is measured and reported through [onStats].
 */
internal class SelectionPoller(
    private val project: Project,
    private val toolWindow: ToolWindow,
    parent: Disposable,
    private val onChanged: (BasicElement?) -> Unit,
    private val onStats: (polls: Long, averageMicros: Long, maxMicros: Long) -> Unit,
) : Disposable {
    private val timer = Timer(POLL_INTERVAL_MS) { poll() }
    private var previous: BasicElement? = null
    private var polls = 0L
    private var totalNanos = 0L
    private var maxNanos = 0L

    init {
        project.messageBus.connect(parent).subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun stateChanged(toolWindowManager: ToolWindowManager) {
                    syncWithVisibility()
                }
            },
        )
        syncWithVisibility()
    }

    private fun syncWithVisibility() {
        if (toolWindow.isVisible) {
            if (!timer.isRunning) timer.start()
        } else {
            timer.stop()
        }
    }

    private fun poll() {
        val start = System.nanoTime()
        val first = DatabaseView.getDatabaseView(project).selectedElements.first()
        val elapsed = System.nanoTime() - start
        polls++
        totalNanos += elapsed
        if (elapsed > maxNanos) maxNanos = elapsed
        onStats(polls, totalNanos / polls / 1000, maxNanos / 1000)
        if (first != previous) {
            previous = first
            onChanged(first)
        }
    }

    override fun dispose() {
        timer.stop()
    }
}
