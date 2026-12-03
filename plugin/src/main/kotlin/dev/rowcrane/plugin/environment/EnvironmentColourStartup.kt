package dev.rowcrane.plugin.environment

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Colours the tagged data sources of a project when it opens, so tags set earlier show their colour. */
class EnvironmentColourStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        withContext(Dispatchers.EDT) { EnvironmentColouring.applyTo(project) }
    }
}
