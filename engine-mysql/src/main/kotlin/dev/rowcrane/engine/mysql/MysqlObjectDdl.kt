package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.model.DdlObjectKind
import dev.rowcrane.engine.core.model.DdlStyle
import dev.rowcrane.engine.core.model.SchemaModel

/**
 * Chooses what to render for one selected object and turns plain text into SQL comments.
 */
public object MysqlObjectDdl {

    /**
     * Renders the object [name] of kind [kind] in [schema] (a MySQL database) from [model], or returns null when the
     * model has no such object. MySQL has no sequences: [DdlObjectKind.SEQUENCE] always gives null.
     */
    public fun render(model: SchemaModel, schema: String, kind: DdlObjectKind, name: String, style: DdlStyle): String? {
        val scope = model.schemas.firstOrNull { it.name == schema } ?: return null
        return when (kind) {
            DdlObjectKind.TABLE ->
                scope.tables.firstOrNull { it.name == name }?.let { MysqlDdlRenderer.table(it, style) }
            DdlObjectKind.VIEW ->
                scope.views.firstOrNull { it.name == name }?.let { MysqlDdlRenderer.view(it, style) }
            DdlObjectKind.SEQUENCE -> null
        }
    }

    /**
     * Turns [text] into SQL comment lines, one `--` per line, ending with a newline.
     */
    public fun comment(text: String): String =
        text.lines().joinToString("\n", postfix = "\n") { if (it.isEmpty()) "--" else "-- $it" }
}
