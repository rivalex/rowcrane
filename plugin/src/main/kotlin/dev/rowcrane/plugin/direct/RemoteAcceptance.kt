package dev.rowcrane.plugin.direct

import com.intellij.ide.util.PropertiesComponent
import dev.rowcrane.engine.core.direct.AcceptedRisk

/**
 * The risk (see [AcceptedRisk]) the user accepted to connect to a remote host list, kept in the IDE application
 * properties per target. The stored form is `AcceptedRisk.encode()`.
 */
class RemoteAcceptance(targetId: String) {
    private val key = "dev.rowcrane.direct.accepted.$targetId"

    /** The accepted risk, or null when none is stored or the stored value is not readable. */
    fun get(): AcceptedRisk? = AcceptedRisk.decode(PropertiesComponent.getInstance().getValue(key))

    fun set(risk: AcceptedRisk) {
        PropertiesComponent.getInstance().setValue(key, risk.encode())
    }

    fun forget() {
        PropertiesComponent.getInstance().unsetValue(key)
    }
}
