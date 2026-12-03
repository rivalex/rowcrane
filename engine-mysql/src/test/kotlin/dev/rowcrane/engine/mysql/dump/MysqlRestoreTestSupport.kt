package dev.rowcrane.engine.mysql.dump

import dev.rowcrane.engine.core.dump.BlockerKind
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.RestoreBlocker
import dev.rowcrane.engine.mysql.MysqlServers
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals

/** Helpers shared by the restore check and plan tests: inventories built from generated dump files, accounts and databases. */
internal object MysqlRestoreTestSupport {

    private var counter = 0

    /** The inventory of the dump file generated from [text] in [dir]. */
    @Synchronized
    fun inventory(dir: Path, text: String): MysqlDumpInventory =
        MysqlDumpReader.inventory(MysqlDumpFixtures.write(dir, "restore-${counter++}.sql.gz", text))

    /** The inventory of a dump of [content] with [data] and [views]. */
    fun inventory(
        dir: Path,
        content: DumpContent,
        data: List<MysqlDumpFixtures.Data>,
        views: List<String> = emptyList(),
    ): MysqlDumpInventory = inventory(dir, MysqlDumpFixtures.text(content, data, views))

    /** A connection to the server of [image] with auto-commit on, the way the engine receives it. */
    fun server(image: String): Connection = MysqlServers.rawConnection(image)

    fun execute(connection: Connection, vararg statements: String) {
        for (sql in statements) connection.createStatement().use { it.execute(sql) }
    }

    /** A database with a random name on [image]; [scripts] run on it. [block] gets the name; the database is dropped afterwards. */
    fun <T> withDatabase(image: String, scripts: List<String> = emptyList(), block: (String) -> T): T {
        val name = MysqlDumpSupport.database(image) { scripts }
        try {
            return block(name)
        } finally {
            MysqlDumpSupport.drop(image, name)
        }
    }

    /** An account with the [grants] (each a `GRANT ... TO {user}` tail is added), as a connection; the account is dropped afterwards. */
    fun <T> withAccount(image: String, grants: (String) -> List<String>, block: (Connection) -> T): T {
        val user = "rc_" + UUID.randomUUID().toString().replace("-", "").take(12)
        MysqlServers.rawConnection(image).use { admin ->
            execute(admin, "CREATE USER '$user'@'%' IDENTIFIED BY 'pw'")
            for (grant in grants(user)) execute(admin, grant)
        }
        try {
            val server = MysqlServers.container(image)
            val url = "jdbc:mysql://${server.host}:${server.firstMappedPort}/?allowPublicKeyRetrieval=true&useSSL=false"
            return DriverManager.getConnection(url, user, "pw").use(block)
        } finally {
            MysqlServers.rawConnection(image).use { execute(it, "DROP USER IF EXISTS '$user'@'%'") }
        }
    }

    fun kinds(blockers: List<RestoreBlocker>): List<BlockerKind> = blockers.map { it.kind }

    fun named(blockers: List<RestoreBlocker>, kind: BlockerKind): List<String> =
        blockers.filter { it.kind == kind }.flatMap { it.names }

    /** Asserts that [blockers] hold exactly the kinds of [expected], each once. */
    fun assertKinds(blockers: List<RestoreBlocker>, vararg expected: BlockerKind) {
        assertEquals(expected.toSet(), kinds(blockers).toSet(), blockers.toString())
        assertEquals(expected.size, blockers.size, "each blocker once: $blockers")
    }

    fun isMysql57(image: String): Boolean = !MysqlDumpSupport.atLeast(image, 8, 0, 0)
}
