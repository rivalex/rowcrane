package dev.rowcrane.plugin.datasource

import com.intellij.database.psi.DbDataSource
import com.intellij.database.explorer.ColorBunches
import com.intellij.database.explorer.icons.DvNiceForderIconsProducer
import com.intellij.database.view.DatabaseColorManager
import com.intellij.openapi.project.Project
import java.awt.Color
import javax.swing.Icon

/**
 * Single adapter over the experimental color API. The color is cosmetic: safety never depends on it.
 */
object DataSourceColor {
    fun of(project: Project, dbDataSource: DbDataSource): Color? =
        try {
            DatabaseColorManager.getEffectiveColorBunch(project, dbDataSource)?.fileColor
        } catch (_: LinkageError) {
            null
        }

    /** The colour the IDE draws for the palette colour [name] (for example "red"), or null when it cannot be read. */
    fun palette(name: String): Color? =
        try {
            ColorBunches.getBunch(name)?.fileColor
        } catch (_: LinkageError) {
            null
        }

    /** The circle icon of the IDE "Set Color" menu for the palette colour [name], or null when it cannot be made. */
    fun circleIcon(name: String): Icon? =
        try {
            ColorBunches.getBunch(name)?.let { DvNiceForderIconsProducer.getCircleIcon(name) }
        } catch (_: LinkageError) {
            null
        }
}
