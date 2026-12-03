package dev.rowcrane.engine.core

/** Labels of the environment tag, as bundle keys: the engine holds no UI text. */
public object EnvironmentLabels {
    /**
     * Bundle key of the label shown next to a data source in the Database tree, or null when nothing is shown
     * (the tag is UNKNOWN).
     */
    public fun treeLabel(environment: Environment): String? =
        if (environment == Environment.UNKNOWN) null else "environment.${environment.name}"
}
