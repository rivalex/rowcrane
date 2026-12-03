package dev.rowcrane.plugin.sync

import com.intellij.ide.util.PropertiesComponent
import dev.rowcrane.engine.core.sync.MaskRule
import dev.rowcrane.engine.core.sync.MaskRules

/** The masking rules of the CSV exports, kept in the application-level settings. */
internal object MaskSettings {

    /** The saved rules; the defaults while the list was never saved. */
    fun rules(): MaskRules = MaskRules.parse(PropertiesComponent.getInstance().getValue(MaskRules.SETTING_KEY))

    fun save(rules: List<MaskRule>) {
        PropertiesComponent.getInstance().setValue(MaskRules.SETTING_KEY, MaskRules.encode(rules))
    }
}
