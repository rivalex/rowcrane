package dev.rowcrane.engine.core.sync

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * The CSV of a preview (RFC 4180): one line per change of every table with the table, the operation, the key, the
 * changed columns and whether the user excluded the row, then a column, target value and source value triple per
 * column of the change. The text needs no IDE type: the plugin writes it as UTF-8. It holds row data, so it is never
 * logged. Secrets are masked by the [MaskRules] the caller passes (the user's list in the settings): the values of the
 * columns the rules name, and the key and every value of a table whose rows are masked as a whole. The sync itself
 * writes the real values; only the file is masked.
 */
public object SyncCsv {

    private const val EOL = "\r\n"
    private val FIXED = listOf("table", "operation", "key", "changed columns", "excluded")
    private val TRIPLE = listOf("column", "target value", "source value")

    /**
     * Writes [text] to [path] as UTF-8 preceded by the byte order mark (EF BB BF), so that Excel detects the encoding
     * and shows accented and non-Latin characters correctly. Readable by the user only where the file system has POSIX
     * permissions: a new file is created as `rw-------` before any data is written, an existing one gets those
     * permissions before it is truncated (as the undo script is, see [SyncRun.apply]). Blocking: call it off the
     * event dispatch thread.
     */
    public fun write(path: Path, text: String) {
        val posix = "posix" in path.fileSystem.supportedFileAttributeViews()
        val private = PosixFilePermissions.fromString("rw-------")
        if (Files.notExists(path)) {
            if (posix) Files.createFile(path, PosixFilePermissions.asFileAttribute(private)) else Files.createFile(path)
        } else if (posix) {
            Files.setPosixFilePermissions(path, private)
        }
        Files.write(path, BOM + text.toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * One field: in quotes, with the quotes doubled, when it holds a comma, a quote, a CR or a LF; null is empty.
     *
     * Against CSV injection (OWASP): a spreadsheet runs a cell that starts with `=`, `+`, `-`, `@`, a TAB or a CR as a
     * formula, and the values come from a database the user does not control. Such a field gets a leading `'`, and the
     * quoting then applies to the prefixed text. A plain decimal number (`-5`, `+7`, `0.5`, `-1.25e3`) stays unchanged.
     * This CSV is a review export, not a load file: the prefix is the documented price of opening it safely.
     */
    public fun field(value: String?): String {
        if (value == null) return ""
        val text = if (value.isNotEmpty() && value[0] in FORMULA_START && !PLAIN_NUMBER.matches(value)) "'$value" else value
        val special = text.any { it == ',' || it == '"' || it == '\r' || it == '\n' }
        return if (special) "\"" + text.replace("\"", "\"\"") + "\"" else text
    }

    /** A null stays null, so the file still tells a value that is set from one that is not. */
    private fun masked(line: DetailLine): DetailLine = line.copy(
        target = line.target?.let { MaskRules.MASK },
        source = line.source?.let { MaskRules.MASK },
    )

    private val BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private const val FORMULA_START = "=+-@\t\r"
    private val PLAIN_NUMBER = Regex("[-+]?[0-9]+(\\.[0-9]+)?([eE][-+]?[0-9]+)?")

    /**
     * @param layouts the table layout of the values of the changes, per table name.
     * @param excluded the key values the user excluded, per table name.
     * @param mask the rules that say which values are written as [MaskRules.MASK].
     */
    public fun csv(
        tables: List<TablePreview>,
        layouts: Map<String, SyncTable>,
        excluded: Map<String, Set<List<Any?>>>,
        mask: MaskRules,
    ): String {
        class Line(val fixed: List<String>, val triples: List<DetailLine>)

        val lines = ArrayList<Line>()
        for (table in tables) {
            val layout = layouts[table.table]
            val excludedKeys = excluded[table.table].orEmpty()
            for (change in table.changes) {
                val operation = when (change) {
                    is Insert -> Operation.INSERT
                    is Update -> Operation.UPDATE
                    is Delete -> Operation.DELETE
                }
                val changed = (change as? Update)?.changed?.joinToString(", ").orEmpty()
                val wholeRow = mask.wholeRow(table.table)
                val key = if (mask.key(table.table, layout?.key.orEmpty())) MaskRules.MASK else KeyText.of(change.key)
                val fixed = listOf(table.table, operation.name, key, changed, (change.key in excludedKeys).toString())
                val details = if (layout == null) emptyList() else SyncPreviewRules.detail(change, layout)
                lines.add(Line(fixed, details.map { if (wholeRow || mask.column(table.table, it.column)) masked(it) else it }))
            }
        }
        val width = lines.maxOfOrNull { it.triples.size } ?: 0
        val out = StringBuilder()
        val header = FIXED + List(width) { TRIPLE }.flatten()
        out.append(header.joinToString(",") { field(it) }).append(EOL)
        for (line in lines) {
            val fields = ArrayList<String>(line.fixed)
            for (detail in line.triples) {
                fields.add(detail.column)
                fields.add(if (detail.hasTarget) ValueText.plain(detail.target) else "")
                fields.add(if (detail.hasSource) ValueText.plain(detail.source) else "")
            }
            while (fields.size < header.size) fields.add("")
            out.append(fields.joinToString(",") { field(it) }).append(EOL)
        }
        return out.toString()
    }
}
