package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.model.DdlObjectKind
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.SchemaModel

/**
 * Chooses what to render for one selected object and turns plain text into SQL comments.
 */
public object PostgresObjectDdl {

    /**
     * Renders the object [name] of kind [kind] in [schema] from [model], or returns null when the model has no such
     * object. A table comes with the sequences owned by its columns, in an order that runs on an empty schema.
     */
    public fun render(model: SchemaModel, schema: String, kind: DdlObjectKind, name: String, style: DdlStyle): String? {
        val scope = model.schemas.firstOrNull { it.name == schema } ?: return null
        return when (kind) {
            DdlObjectKind.TABLE -> {
                val table = scope.tables.firstOrNull { it.name == name } ?: return null
                val owned = scope.sequences.filter { it.ownedBy?.schema == schema && it.ownedBy?.table == name }
                PostgresDdlRenderer.tableWithOwnedSequences(table, owned, style)
            }
            DdlObjectKind.VIEW ->
                scope.views.firstOrNull { it.name == name }?.let { PostgresDdlRenderer.view(it, style) }
            DdlObjectKind.SEQUENCE ->
                scope.sequences.firstOrNull { it.name == name }?.let { PostgresDdlRenderer.sequence(it, style) }
        }
    }

    /**
     * Turns [text] into SQL comment lines, one `--` per line, ending with a newline.
     */
    public fun comment(text: String): String =
        text.lines().joinToString("\n", postfix = "\n") { if (it.isEmpty()) "--" else "-- $it" }
}
