package dev.rowcrane.plugin.environment

import com.intellij.database.explorer.structure.DbNodeDecorationLinkParticle
import com.intellij.database.explorer.structure.DbTreeNodeDecoration
import com.intellij.database.explorer.structure.DvDecorationExtension
import com.intellij.database.model.basic.BasicNode
import com.intellij.database.view.DataSourceNode
import dev.rowcrane.engine.core.EnvironmentLabels
import dev.rowcrane.engine.core.EnvironmentDots
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.sync.EnvironmentPopup
import dev.rowcrane.plugin.sync.EnvironmentTags

/** Shows the short label of the environment tag after the name of a tagged data source; a click on it changes the tag. */
class EnvironmentDecoration : DvDecorationExtension {
    override fun decorate(node: BasicNode, decoration: DbTreeNodeDecoration): DbTreeNodeDecoration =
        try {
            val source = node as? DataSourceNode
            val environment = source?.let { EnvironmentTags.get(it.uniqueId) }
            val labelKey = environment?.let { EnvironmentLabels.treeLabel(it) }
            val dot = environment?.let { EnvironmentDotSettings.getInstance().dot(it) }
            if (labelKey == null || dot == null) {
                decoration
            } else {
                // A link particle: a click on the label opens the tag popup. The label ends with an en space before the counter.
                val tag = DbNodeDecorationLinkParticle(EnvironmentDots.particle(RowcraneBundle.message(labelKey))) { clicked, project ->
                    val dataSource = clicked as? DataSourceNode
                    if (dataSource != null) {
                        EnvironmentPopup.create(project, dataSource.uniqueId, dataSource.name).showCenteredInCurrentWindow(project)
                    }
                }
                DbTreeNodeDecoration(decoration.particles + tag, decoration.isDimmed)
            }
        } catch (_: LinkageError) {
            decoration
        }
}
