package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.mysql.MysqlServers
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.ALL
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.checksums
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.connect
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.database
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.drop
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.dump
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.gunzip
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.insertStatements
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.restore
import dev.rowcrane.engine.mysql.dump.MysqlDumpSupport.scalar
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Statement size bounds, and values that land on the edges of the 8 KiB escape buffer. */
class MysqlDumpBoundsTest {

    companion object {
        @JvmStatic
        fun images(): List<String> = MysqlServers.images

        private const val MIB = 1024 * 1024

        private fun rowsOf(statement: String) = statement.split("\n(").size - 1
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `rows of 300 KB give statements of at most 1 MiB and a row of 2 MiB is its own statement`(image: String, @TempDir dir: Path) {
        val db = database(image) {
            listOf(
                "CREATE TABLE rows300 (id INT NOT NULL PRIMARY KEY, v MEDIUMTEXT NULL)",
                "INSERT INTO rows300 VALUES " + (1..10).joinToString(", ") { "($it, REPEAT('x', 300000))" },
                "CREATE TABLE row2m (id INT NOT NULL PRIMARY KEY, v LONGTEXT NULL)",
                "INSERT INTO row2m VALUES (1, 'small'), (2, REPEAT('y', ${2 * MIB})), (3, 'small')",
            )
        }
        var target: String? = null
        try {
            if (image == "mysql:5.7") {
                // The plan's premise: the default packet limit of the oldest target is 4 MiB.
                assertEquals("4194304", scalar(image, db, "SELECT @@max_allowed_packet"))
            }
            val out = dir.resolve("d.sql.gz")
            dump(image, db, ALL, out)
            val statements = insertStatements(gunzip(out))

            val of300 = statements.filter { "INSERT INTO `rows300`" in it }
            assertTrue(of300.size > 1, "10 rows of 300 KB cannot fit one statement")
            assertEquals(10, of300.sumOf { rowsOf(it) })
            assertTrue(of300.all { it.length <= MIB }, of300.map { it.length }.toString())

            val of2m = statements.filter { "INSERT INTO `row2m`" in it }
            val big = of2m.filter { it.length > 2 * MIB }
            assertEquals(1, big.size, of2m.map { it.length }.toString())
            assertEquals(1, rowsOf(big.single()), "the 2 MiB row is alone in its statement")
            assertEquals(3, of2m.sumOf { rowsOf(it) })

            // The restore runs on every image, in particular 5.7 with its default max_allowed_packet.
            target = restore(image, out)
            assertEquals(checksums(image, db, listOf("rows300", "row2m")), checksums(image, target, listOf("rows300", "row2m")))
            assertEquals("${2 * MIB}", scalar(image, target, "SELECT LENGTH(v) FROM row2m WHERE id = 2"))
        } finally {
            drop(image, db, target)
        }
    }

    @ParameterizedTest
    @MethodSource("images")
    fun `values on the edges of the escape buffer restore unchanged`(image: String, @TempDir dir: Path) {
        // Each expected value is built here, on the client, and compared with what the restored table returns.
        val expected = linkedMapOf(
            1 to "a".repeat(16_383),
            2 to "'".repeat(8_192),
            3 to "a".repeat(8_191) + "'",
            4 to "a".repeat(8_190) + "'",
            5 to "a".repeat(16_382) + "'",
            6 to "a".repeat(8_192),
            7 to "\\".repeat(4_096),
            8 to "a".repeat(8_191) + "\n",
        )
        val db = database(image) { listOf("CREATE TABLE edge (id INT NOT NULL PRIMARY KEY, v MEDIUMTEXT NULL)") }
        var target: String? = null
        try {
            connect(image, db).use { c ->
                c.prepareStatement("INSERT INTO edge VALUES (?, ?)").use { st ->
                    for ((id, v) in expected) {
                        st.setInt(1, id)
                        st.setString(2, v)
                        st.executeUpdate()
                    }
                }
            }
            val out = dir.resolve("d.sql.gz")
            dump(image, db, ALL, out)
            target = restore(image, out)
            val restored = connect(image, target).use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT id, v FROM edge ORDER BY id").use { rs ->
                        val m = LinkedHashMap<Int, String>()
                        while (rs.next()) m[rs.getInt(1)] = rs.getString(2)
                        m
                    }
                }
            }
            assertEquals(expected.keys, restored.keys)
            for ((id, v) in expected) assertTrue(v == restored[id], "value $id differs: length ${v.length} against ${restored[id]?.length}")
            assertEquals(checksums(image, db, listOf("edge")), checksums(image, target, listOf("edge")))
        } finally {
            drop(image, db, target)
        }
    }
}
