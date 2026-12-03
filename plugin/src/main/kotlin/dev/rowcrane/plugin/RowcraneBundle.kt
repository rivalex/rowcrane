package dev.rowcrane.plugin

import com.intellij.DynamicBundle
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.PropertyKey

private const val BUNDLE = "messages.RowcraneBundle"

/**
 * Access point for every user-visible string. No UI text is hardcoded outside the resource bundle.
 */
internal object RowcraneBundle {
    private val instance = DynamicBundle(RowcraneBundle::class.java, BUNDLE)

    @JvmStatic
    @Nls
    fun message(@PropertyKey(resourceBundle = BUNDLE) key: String, vararg params: Any): String =
        instance.getMessage(key, *params)

    /** Whether the bundle has [key]; for keys built from a name the engine reports. */
    fun hasKey(key: String): Boolean = instance.containsKey(key)
}
