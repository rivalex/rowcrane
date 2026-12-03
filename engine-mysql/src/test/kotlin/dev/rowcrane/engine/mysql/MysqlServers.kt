package dev.rowcrane.engine.mysql

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import org.testcontainers.mysql.MySQLContainer

/**
 * MySQL servers for tests. Each image starts once per JVM, on first use, and is stopped by Testcontainers.
 * The 5.7 image has no arm64 build and runs emulated: it is slow to start.
 */
object MysqlServers {

    val images: List<String> = listOf(
        "mysql:5.7",
        "mysql:8.0",
        "mysql:8.4",
    )

    private val containers = HashMap<String, MySQLContainer>()

    @Synchronized
    fun container(image: String): MySQLContainer =
        containers.getOrPut(image) {
            MySQLContainer(image)
                .withUsername("root")
                .also { if (image == "mysql:5.7") it.withCreateContainerCmdModifier { cmd -> cmd.withPlatform("linux/amd64") } }
                .also { it.start() }
        }

    /** Root password of the server of [image]. */
    fun rootPassword(image: String): String = container(image).password

    /** Copies `ca.pem` from the data directory of the server of [image] to a new temporary file and returns it. */
    fun copyCa(image: String): java.nio.file.Path {
        val target = java.nio.file.Files.createTempFile("rowcrane-mysql-ca", ".pem")
        container(image).copyFileFromContainer("/var/lib/mysql/ca.pem", target.toString())
        return target
    }

    /**
     * Opens a plain JDBC connection to the container's default database (`test`) on the server of [image]. The caller closes it.
     */
    fun rawConnection(image: String): Connection {
        val server = container(image)
        return DriverManager.getConnection(server.jdbcUrl, server.username, server.password)
    }

    /**
     * Creates a database with a random name on the server of [image] and returns a session on it.
     * Each classpath resource in [fixtures] is executed as a SQL script on the new database, in order.
     */
    fun freshDatabase(image: String, vararg fixtures: String): JdbcDbSession =
        freshDatabaseFromScripts(
            image,
            *fixtures.map { fixture ->
                checkNotNull(MysqlServers::class.java.getResourceAsStream(fixture)) {
                    "Fixture not found: $fixture"
                }.use { it.readBytes().toString(Charsets.UTF_8) }
            }.toTypedArray(),
        )

    /**
     * Creates a database with a random name on the server of [image] and returns a session on it.
     * The database default is character set `utf8mb4` and collation `utf8mb4_unicode_ci`.
     * Each of [scripts] is executed as SQL on the new database, in order; a script may hold several statements.
     */
    fun freshDatabaseFromScripts(image: String, vararg scripts: String): JdbcDbSession =
        freshDatabaseFrom(image) { scripts.toList() }

    /**
     * Like [freshDatabaseFromScripts], but the scripts are built from the random name of the new database, for a
     * script that has to name the database it runs on.
     */
    fun freshDatabaseFrom(image: String, scripts: (database: String) -> List<String>): JdbcDbSession {
        val server = container(image)
        val name = "t_" + UUID.randomUUID().toString().replace("-", "")
        DriverManager.getConnection(server.jdbcUrl, server.username, server.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci") }
        }
        val url = "jdbc:mysql://${server.host}:${server.firstMappedPort}/$name?allowMultiQueries=true"
        val connection = DriverManager.getConnection(url, server.username, server.password)
        for (script in scripts(name)) {
            connection.createStatement().use { it.execute(script) }
        }
        val target = Target(
            id = "test-$name",
            displayName = "$image/$name",
            engine = Engine.MYSQL,
            safety = SafetyMetadata(readOnly = false),
            database = name,
        )
        return JdbcDbSession(target, connection)
    }
}
