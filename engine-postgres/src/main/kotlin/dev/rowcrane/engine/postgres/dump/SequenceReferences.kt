package dev.rowcrane.engine.postgres.dump

/**
 * Finds the sequences a column default refers to. The default text comes from `pg_get_expr` in a session with an
 * empty `search_path`, so a sequence is always written as `nextval('schema.name'::regclass)`.
 */
internal object SequenceReferences {

    private val NEXTVAL = Regex("nextval\\('((?:[^']|'')*)'::regclass\\)")

    /** The `(schema, name)` of every sequence named by a `nextval('...'::regclass)` call in [defaultExpression]. */
    fun referenced(defaultExpression: String): List<Pair<String, String>> =
        NEXTVAL.findAll(defaultExpression).mapNotNull { qualified(it.groupValues[1].replace("''", "'")) }.toList()

    /** Splits `schema.name` (each part bare or double-quoted); null when it is not exactly two non-empty parts. */
    private fun qualified(text: String): Pair<String, String>? {
        val parts = ArrayList<String>()
        var i = 0
        while (i <= text.length) {
            val part = StringBuilder()
            if (i < text.length && text[i] == '"') {
                i++
                while (i < text.length) {
                    if (text[i] == '"') {
                        if (i + 1 < text.length && text[i + 1] == '"') {
                            part.append('"')
                            i += 2
                            continue
                        }
                        break
                    }
                    part.append(text[i])
                    i++
                }
                if (i >= text.length) return null
                i++
            } else {
                while (i < text.length && text[i] != '.') {
                    part.append(text[i])
                    i++
                }
            }
            parts.add(part.toString())
            if (i < text.length && text[i] != '.') return null
            i++
        }
        return if (parts.size == 2 && parts.none { it.isEmpty() }) parts[0] to parts[1] else null
    }
}
