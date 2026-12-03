package dev.rowcrane.plugin.ddl

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.util.Disposer
import dev.rowcrane.engine.core.model.DdlStyle
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The DDL style chosen in the tool window title bar. Shared by the toggle action and the [DdlPanel].
 */
@Service(Service.Level.PROJECT)
internal class DdlStyleState {
    private val listeners = CopyOnWriteArrayList<(DdlStyle) -> Unit>()

    @Volatile
    var style: DdlStyle = DdlStyle.CLEAN
        set(value) {
            if (field == value) return
            field = value
            listeners.forEach { it(value) }
        }

    fun addListener(parent: Disposable, listener: (DdlStyle) -> Unit) {
        listeners.add(listener)
        Disposer.register(parent) { listeners.remove(listener) }
    }
}
