package dev.rowcrane.engine.core.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SyncCsvTest {

    private fun preview(vararg changes: Change) = TablePreview("t", changes.toList(), TableCounts(changes.size, 0, 0), 0, 0, 0)

    private val columns = mapOf("t" to layoutOf("t", "id", "name", "doc"))

    @Test
    fun `a field is quoted when it holds a comma, a quote, a CR or a LF and the quotes are doubled`() {
        assertEquals("plain", SyncCsv.field("plain"))
        assertEquals("", SyncCsv.field(null))
        assertEquals("", SyncCsv.field(""))
        assertEquals("\"a,b\"", SyncCsv.field("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", SyncCsv.field("say \"hi\""))
        assertEquals("\"a\rb\"", SyncCsv.field("a\rb"))
        assertEquals("\"a\nb\"", SyncCsv.field("a\nb"))
        assertEquals("\"a\r\nb\"", SyncCsv.field("a\r\nb"))
    }

    @Test
    fun `a field that a spreadsheet would run as a formula gets a leading apostrophe`() {
        assertEquals("'=1+1", SyncCsv.field("=1+1"))
        assertEquals("'+1+cmd|x", SyncCsv.field("+1+cmd|x"))
        assertEquals("'@SUM(A1)", SyncCsv.field("@SUM(A1)"))
        assertEquals("'\tx", SyncCsv.field("\tx"))
        assertEquals("\"'\rx\"", SyncCsv.field("\rx"))
        assertEquals("'-2+3", SyncCsv.field("-2+3"))
    }

    @Test
    fun `plain numbers, empty and null stay unchanged`() {
        assertEquals("-5", SyncCsv.field("-5"))
        assertEquals("+7", SyncCsv.field("+7"))
        assertEquals("-1.25e3", SyncCsv.field("-1.25e3"))
        assertEquals("0.5", SyncCsv.field("0.5"))
        assertEquals("", SyncCsv.field(""))
        assertEquals("", SyncCsv.field(null))
    }

    @Test
    fun `a neutralised field that also needs quotes is prefixed and then quoted`() {
        assertEquals("\"'=a,b\"", SyncCsv.field("=a,b"))
    }

    @Test
    fun `a JSON value with commas and quotes stays one field`() {
        val json = "{\"a\": 1, \"b\": \"x,y\"}"
        val text = SyncCsv.csv(listOf(preview(Insert(listOf(1), listOf(1, "n", json)))), columns, emptyMap(), MaskRules.DEFAULTS)
        val expected = "{\"\"a\"\": 1, \"\"b\"\": \"\"x,y\"\"}"
        assertEquals(
            "table,operation,key,changed columns,excluded,column,target value,source value,column,target value,source value," +
                "column,target value,source value\r\n" +
                "t,INSERT,1,,false,id,,1,name,,n,doc,,\"$expected\"\r\n",
            text,
        )
    }

    @Test
    fun `an update lists the changed columns with the target and the source value and a null is empty`() {
        val update = Update(listOf(1), listOf(1, "old", null), listOf(1, "new", "d"), listOf("name", "doc"))
        val text = SyncCsv.csv(listOf(preview(update)), columns, emptyMap(), MaskRules.DEFAULTS)
        assertEquals(
            "table,operation,key,changed columns,excluded,column,target value,source value,column,target value,source value\r\n" +
                "t,UPDATE,1,\"name, doc\",false,name,old,new,doc,,d\r\n",
            text,
        )
    }

    @Test
    fun `a delete lists the target values and the excluded rows are marked`() {
        val keep = Delete(listOf(1), listOf(1, "a", "b"))
        val drop = Delete(listOf(2), listOf(2, "c", "d"))
        val text = SyncCsv.csv(listOf(preview(keep, drop)), columns, mapOf("t" to setOf(listOf<Any?>(2))), MaskRules.DEFAULTS)
        val lines = text.split("\r\n")
        assertEquals("t,DELETE,1,,false,id,1,,name,a,,doc,b,", lines[1])
        assertEquals("t,DELETE,2,,true,id,2,,name,c,,doc,d,", lines[2])
        assertEquals("", lines[3])
    }

    @Test
    fun `rows with fewer columns are padded to the header width and the changes of every table are listed`() {
        val a = TablePreview("a", listOf(Update(listOf(1), listOf(1, "x"), listOf(1, "y"), listOf("v"))), TableCounts(0, 1, 0), 0, 0, 0)
        val b = TablePreview("b", listOf(Insert(listOf(7), listOf(7, "p", "q"))), TableCounts(1, 0, 0), 0, 0, 0)
        val text = SyncCsv.csv(listOf(a, b), mapOf("a" to layoutOf("a", "id", "v"), "b" to layoutOf("b", "id", "w", "z")), emptyMap(), MaskRules.DEFAULTS)
        val lines = text.trimEnd().split("\r\n")
        assertEquals(3, lines.size)
        val width = lines[0].split(",").size
        assertEquals("a,UPDATE,1,v,false,v,x,y,,,,,,", lines[1])
        assertEquals(width, lines[1].split(",").size)
        assertEquals("b,INSERT,7,,false,id,,7,w,,p,z,,q", lines[2])
    }

    @Test
    fun `no change gives the fixed header only and bytes are written in hex`() {
        assertEquals("table,operation,key,changed columns,excluded\r\n", SyncCsv.csv(emptyList(), emptyMap(), emptyMap(), MaskRules.DEFAULTS))
        val bytes = Insert(listOf(1), listOf(1, byteArrayOf(0x0a, 0xff.toByte()), "z"))
        val text = SyncCsv.csv(listOf(preview(bytes)), columns, emptyMap(), MaskRules.DEFAULTS)
        assertEquals("t,INSERT,1,,false,id,,1,name,,0x0aff,doc,,z", text.split("\r\n")[1])
    }

    @Test
    fun `a JSON column is written from its original text and not from the normalized form`() {
        val layout = mapOf("t" to layoutOf("t", "id", "doc", json = setOf("doc")))
        val update = Update(
            listOf(1),
            listOf(1, "{\"a\":1}", "{ \"a\" : 1 }"),
            listOf(1, "{\"a\":2}", "{ \"a\" : 2 }"),
            listOf("doc"),
        )
        val text = SyncCsv.csv(listOf(preview(update)), layout, emptyMap(), MaskRules.DEFAULTS)
        assertEquals("t,UPDATE,1,doc,false,doc,\"{ \"\"a\"\" : 1 }\",\"{ \"\"a\"\" : 2 }\"", text.split("\r\n")[1])
    }

    private fun mode(path: java.nio.file.Path) =
        java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(path))

    @Test
    fun `a new file is written as UTF-8 with user-only permissions`(@org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        org.junit.jupiter.api.Assumptions.assumeTrue("posix" in dir.fileSystem.supportedFileAttributeViews())
        val path = dir.resolve("out.csv")
        SyncCsv.write(path, "a,è\r\n")
        assertEquals("rw-------", mode(path))
        assertEquals("${Char(0xFEFF)}a,è\r\n", java.nio.file.Files.readString(path, Charsets.UTF_8))
    }

    @Test
    fun `a written file starts with the UTF-8 byte order mark and the rest is the CSV text`(@org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        val path = dir.resolve("bom.csv")
        val text = "a,è\r\n"
        SyncCsv.write(path, text)
        val bytes = java.nio.file.Files.readAllBytes(path)
        assertEquals(listOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), bytes.take(3))
        assertEquals(text, String(bytes, 3, bytes.size - 3, Charsets.UTF_8))
    }

    @Test
    fun `an existing file gets user-only permissions and its content is replaced`(@org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        org.junit.jupiter.api.Assumptions.assumeTrue("posix" in dir.fileSystem.supportedFileAttributeViews())
        val path = dir.resolve("out.csv")
        java.nio.file.Files.writeString(path, "old content that is longer")
        java.nio.file.Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        SyncCsv.write(path, "new")
        assertEquals("rw-------", mode(path))
        assertEquals("${Char(0xFEFF)}new", java.nio.file.Files.readString(path, Charsets.UTF_8))
    }

    @Test
    fun `sensitive columns are masked on both sides and a null stays empty`() {
        val layouts = mapOf("users" to layoutOf("users", "id", "name", "two_factor_secret", "remember_token"))
        val update = Update(
            listOf(1), listOf(1, "Alessandro", "old-secret", null), listOf(1, "Alessandro Rivolta", "new-secret", "tok"),
            listOf("name", "two_factor_secret", "remember_token"),
        )
        val preview = TablePreview("users", listOf(update), TableCounts(0, 1, 0), 0, 0, 0)
        val line = SyncCsv.csv(listOf(preview), layouts, emptyMap(), MaskRules.DEFAULTS).split("\r\n")[1]
        assertEquals(
            "users,UPDATE,1,\"name, two_factor_secret, remember_token\",false," +
                "name,Alessandro,Alessandro Rivolta,two_factor_secret,[masked],[masked],remember_token,,[masked]",
            line,
        )
    }

    @Test
    fun `a sessions row is masked as a whole, key included`() {
        val layouts = mapOf("sessions" to layoutOf("sessions", "id", "user_id", "ip_address"))
        val insert = Insert(listOf("abc123"), listOf("abc123", 1, "10.0.0.1"))
        val preview = TablePreview("sessions", listOf(insert), TableCounts(1, 0, 0), 0, 0, 0)
        val line = SyncCsv.csv(listOf(preview), layouts, emptyMap(), MaskRules.DEFAULTS).split("\r\n")[1]
        assertEquals("sessions,INSERT,[masked],,false,id,,[masked],user_id,,[masked],ip_address,,[masked]", line)
    }

    @Test
    fun `a rule on a key column masks the key field too`() {
        val layouts = mapOf("customers" to layoutOf("customers", "iban", "name"))
        val update = Update(listOf("IT60X0542811101000000123456"), listOf("IT60X0542811101000000123456", "a"),
            listOf("IT60X0542811101000000123456", "b"), listOf("name"))
        val preview = TablePreview("customers", listOf(update), TableCounts(0, 1, 0), 0, 0, 0)
        val mask = MaskRules(listOf(MaskRule("customers", MaskMatch.EXACT, "iban")))
        val line = SyncCsv.csv(listOf(preview), layouts, emptyMap(), mask).split("\r\n")[1]
        assertEquals("customers,UPDATE,[masked],name,false,name,a,b", line)
    }

}
