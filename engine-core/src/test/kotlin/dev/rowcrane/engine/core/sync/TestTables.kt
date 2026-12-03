package dev.rowcrane.engine.core.sync

internal fun col(name: String, kind: ColumnKind = ColumnKind.TEXT) = SyncColumn(name, kind, true, false, true)

internal fun table(
    name: String,
    foreignKeys: List<SyncForeignKey> = emptyList(),
    schema: String = "public",
    naturalKey: List<String>? = null,
) = SyncTable(
    schema, name,
    listOf(col("id", ColumnKind.NUMBER), col("name"), col("code")),
    listOf("id"), listOf("id"), listOf("name", "code"), naturalKey, foreignKeys, emptyList(), emptyList(),
)

/** A table of text columns named [names] (the first is the key), with the JSON ones named in [json]. */
internal fun layoutOf(name: String, vararg names: String, json: Set<String> = emptySet()) = SyncTable(
    "public", name,
    names.map { col(it, if (it in json) ColumnKind.JSON else ColumnKind.TEXT) },
    listOf(names[0]), listOf(names[0]), emptyList(), null, emptyList(), emptyList(), emptyList(),
)

internal fun fk(refTable: String, refSchema: String = "public") =
    SyncForeignKey(listOf("x"), refSchema, refTable, listOf("id"))
