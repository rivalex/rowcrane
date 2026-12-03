package dev.rowcrane.plugin.environment

import com.intellij.database.psi.DbDataSource
import com.intellij.ide.IconLayerProvider
import com.intellij.openapi.util.Iconable
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import dev.rowcrane.engine.core.EnvironmentColours
import dev.rowcrane.engine.core.EnvironmentDot
import dev.rowcrane.plugin.datasource.DataSourceColor
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.sync.EnvironmentTags
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.Icon

/** Draws a dot of the chosen colour over the icon of a tagged data source. */
class EnvironmentLayer : IconLayerProvider {
    override fun getLayerIcon(element: Iconable, isLocked: Boolean): Icon? {
        val source = element as? DbDataSource ?: return null
        val environment = EnvironmentTags.get(source.uniqueId)
        val dot = EnvironmentDotSettings.getInstance().dot(environment) ?: return null
        return ICONS.getValue(dot)
    }

    override fun getLayerDescription(): String = RowcraneBundle.message("environment.layer.description")

    private companion object {
        /** One icon per dot, made once. */
        val ICONS: Map<EnvironmentDot, Icon> by lazy { EnvironmentDot.entries.associateWith { DotIcon(dotColour(it)) } }
    }
}

/** A 16 x 16 icon with a 7 px dot in the bottom right corner, ringed with the component background. */
private class DotIcon(private val color: Color) : Icon {
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val size = JBUI.scale(16)
            val dot = JBUI.scale(7)
            val ring = JBUI.scale(1)
            val left = x + size - dot - ring
            val top = y + size - dot - ring
            g2.color = c?.background ?: JBColor.background()
            g2.fillOval(left - ring, top - ring, dot + 2 * ring, dot + 2 * ring)
            g2.color = color
            g2.fillOval(left, top, dot, dot)
        } finally {
            g2.dispose()
        }
    }

    override fun getIconWidth(): Int = JBUI.scale(16)

    override fun getIconHeight(): Int = JBUI.scale(16)
}

/** The colour of [dot]: the IDE palette colour of the same name, else the fallback RGB of the dot. */
internal fun dotColour(dot: EnvironmentDot): Color =
    DataSourceColor.palette(EnvironmentColours.ideColour(dot)) ?: Color(dot.rgb)

/** A flat filled circle of [color], 12 px, centred in a 16 x 16 icon, without shading. */
internal class FlatDotIcon(private val color: Color) : Icon {
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val size = JBUI.scale(16)
            val dot = JBUI.scale(12)
            val offset = (size - dot) / 2
            g2.color = color
            g2.fillOval(x + offset, y + offset, dot, dot)
        } finally {
            g2.dispose()
        }
    }

    override fun getIconWidth(): Int = JBUI.scale(16)

    override fun getIconHeight(): Int = JBUI.scale(16)
}
