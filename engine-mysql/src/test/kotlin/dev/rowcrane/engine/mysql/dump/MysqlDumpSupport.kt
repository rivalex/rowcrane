package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.dump.CancelToken
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpOptions
import dev.rowcrane.engine.core.dump.DumpProgress
import dev.rowcrane.engine.core.dump.DumpResult
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.mysql.MysqlIntrospector
import dev.rowcrane.engine.mysql.MysqlServers
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.util.UUID
import java.util.zip.GZIPInputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.testcontainers.utility.MountableFile

/** Helpers shared by the MySQL dump server tests: a database per test, a restore with the `mysql` client inside the container. */
internal object MysqlDumpSupport {

    val ALL = DumpOptions(DumpContent.STRUCTURE_AND_DATA, null, emptySet())

    val NEVER = object : CancelToken {
        override val cancelled: Boolean = false
    }

    open class NoProgress : DumpProgress {
        override fun phase(name: String) {}
        override fun table(name: String, index: Int, total: Int) {}
        override fun rows(count: Long) {}
        override fun bytes(count: Long) {}
    }

    /** The file that the hostile shell commands of the tests would create if the `mysql` client ran them. */
    const val MARKER = "/tmp/rowcrane-pwned"

    fun connect(image: String, database: String): Connection {
        val server = MysqlServers.container(image)
        val url = "jdbc:mysql://${server.host}:${server.firstMappedPort}/${database}?allowMultiQueries=true"
        return DriverManager.getConnection(url, server.username, server.password)
    }

    /** Creates an empty database with a random name (character set utf8mb4) and returns its name. */
    fun newDatabase(image: String): String {
        val name = "t_" + UUID.randomUUID().toString().replace("-", "")
        MysqlServers.rawConnection(image).use { c ->
            c.createStatement().use { it.execute("CREATE DATABASE $name CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci") }
        }
        return name
    }

    /** A new database on [image]; [scripts] get its name and run on it, in order, with `sql_mode` empty. */
    fun database(image: String, scripts: (String) -> List<String>): String {
        val name = newDatabase(image)
        connect(image, name).use { c ->
            c.createStatement().use { it.execute("SET SESSION sql_mode = ''") }
            for (script in scripts(name)) c.createStatement().use { it.execute(script) }
        }
        return name
    }

    fun drop(image: String, vararg databases: String?) {
        MysqlServers.rawConnection(image).use { c ->
            for (name in databases.filterNotNull()) {
                c.createStatement().use { it.execute("DROP DATABASE IF EXISTS `${name.replace("`", "``")}`") }
            }
        }
    }

    fun scalar(c: Connection, sql: String): String? =
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null } }

    fun scalar(image: String, database: String, sql: String): String? = connect(image, database).use { scalar(it, sql) }

    /** `[major, minor, patch]` of `VERSION()`. */
    fun version(image: String): List<Int> =
        MysqlServers.rawConnection(image).use { scalar(it, "SELECT VERSION()")!! }
            .split('.', '-').take(3).map { it.toInt() }

    fun atLeast(image: String, major: Int, minor: Int, patch: Int): Boolean {
        val v = version(image)
        return (v[0] * 1_000_000 + v[1] * 1_000 + v[2]) >= (major * 1_000_000 + minor * 1_000 + patch)
    }

    fun dump(
        image: String,
        database: String,
        options: DumpOptions,
        out: Path,
        progress: DumpProgress = NoProgress(),
        cancel: CancelToken = NEVER,
        connection: Connection? = null,
    ): DumpResult =
        if (connection != null) {
            MysqlDump.dump(connection, database, options, out, progress, cancel, Clock.systemUTC(), "test")
        } else {
            MysqlServers.rawConnection(image).use {
                MysqlDump.dump(it, database, options, out, progress, cancel, Clock.systemUTC(), "test")
            }
        }

    fun gunzip(file: Path): String = GZIPInputStream(Files.newInputStream(file)).use { it.readBytes().toString(Charsets.UTF_8) }

    /**
     * Restores the gzip [file] with `gunzip -c | mysql --default-character-set=utf8mb4` inside the container into
     * [database]. Returns the exit code and the combined output.
     */
    fun restoreInto(image: String, database: String, file: Path): Pair<Int, String> {
        val server = MysqlServers.container(image)
        val remote = "/tmp/" + UUID.randomUUID() + ".sql.gz"
        server.copyFileToContainer(MountableFile.forHostPath(file), remote)
        val result = server.execInContainer(
            "sh", "-c",
            "gunzip -c $remote | MYSQL_PWD='${server.password}' mysql --default-character-set=utf8mb4 -u${server.username} $database",
        )
        server.execInContainer("rm", "-f", remote)
        return result.exitCode to (result.stdout + result.stderr)
    }

    fun restoreOk(image: String, database: String, file: Path) {
        val (exit, output) = restoreInto(image, database, file)
        assertEquals(0, exit, output)
    }

    /** Restores [file] into a new empty database and returns its name. */
    fun restore(image: String, file: Path): String {
        val name = newDatabase(image)
        restoreOk(image, name, file)
        return name
    }

    /** True when [path] exists inside the container of [image]. */
    fun pathExists(image: String, path: String): Boolean =
        MysqlServers.container(image).execInContainer("test", "-e", path).exitCode == 0

    fun touchInContainer(image: String, path: String) {
        assertEquals(0, MysqlServers.container(image).execInContainer("touch", path).exitCode)
    }

    fun removeInContainer(image: String, path: String) {
        MysqlServers.container(image).execInContainer("rm", "-f", path)
    }

    /** `CURRENT_USER()` of the `mysql` client run inside the container: the account that restores a dump. */
    fun clientAccount(image: String): String {
        val server = MysqlServers.container(image)
        val result = server.execInContainer(
            "sh", "-c", "MYSQL_PWD='${server.password}' mysql -u${server.username} -N -B -e 'SELECT CURRENT_USER()'",
        )
        assertEquals(0, result.exitCode, result.stderr)
        return result.stdout.trim()
    }

    /** The introspected model of [database], with the database name replaced by `X` everywhere (views' text too). */
    fun model(image: String, database: String): SchemaModel {
        val target = Target("t", database, Engine.MYSQL, SafetyMetadata(readOnly = true), database = database)
        val raw = connect(image, database).use { MysqlIntrospector(JdbcDbSession(target, it)).introspect(setOf(database)) }
        val x = "X"
        return SchemaModel(
            raw.schemas.map { s ->
                s.copy(
                    name = x,
                    tables = s.tables.map { t ->
                        t.copy(schema = x, foreignKeys = t.foreignKeys.map { it.copy(refSchema = x) })
                    },
                    views = s.views.map { v ->
                        v.copy(schema = x, query = MysqlViewText.stripDatabase(v.query, database, emptySet(), false).text)
                    },
                )
            },
        )
    }

    /** `CHECKSUM TABLE ... EXTENDED` per table. */
    fun checksums(image: String, database: String, tables: List<String>): Map<String, String?> =
        connect(image, database).use { c ->
            tables.associateWith { t ->
                c.createStatement().use { st ->
                    st.executeQuery("CHECKSUM TABLE `${t.replace("`", "``")}` EXTENDED").use { rs -> rs.next(); rs.getString(2) }
                }
            }
        }

    /** `information_schema.TABLES.AUTO_INCREMENT` per base table, with the statistics cache off where it exists. */
    fun counters(image: String, database: String): Map<String, String?> =
        connect(image, database).use { c ->
            if (atLeast(image, 8, 0, 0)) c.createStatement().use { it.execute("SET SESSION information_schema_stats_expiry = 0") }
            c.createStatement().use { st ->
                st.executeQuery(
                    "SELECT TABLE_NAME, AUTO_INCREMENT FROM information_schema.TABLES " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME",
                ).use { rs ->
                    val out = LinkedHashMap<String, String?>()
                    while (rs.next()) out[rs.getString(1)] = rs.getString(2)
                    out
                }
            }
        }

    /** The text of the `INSERT` statements of [dump]: each from `INSERT INTO` up to its closing `;` at a line end. */
    fun insertStatements(dump: String): List<String> {
        val out = ArrayList<String>()
        var from = dump.indexOf("INSERT INTO ")
        while (from >= 0) {
            val end = dump.indexOf(";\n", from)
            out.add(dump.substring(from, end + 2))
            from = dump.indexOf("INSERT INTO ", end)
        }
        return out
    }

    /** Prints a line of evidence that the step report is built from. */
    fun note(line: String) {
        println("NOTE: $line")
    }
}
