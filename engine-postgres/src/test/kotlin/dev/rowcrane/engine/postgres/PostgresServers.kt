package dev.rowcrane.engine.postgres

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.JdbcDbSession
import dev.rowcrane.engine.core.SafetyMetadata
import dev.rowcrane.engine.core.Target
import java.sql.DriverManager
import java.util.UUID
import org.testcontainers.images.builder.Transferable
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * PostgreSQL servers for tests. Each image starts once per JVM, on first use, and is stopped by Testcontainers.
 */
object PostgresServers {

    val images: List<String> = listOf(
        "postgres:14-alpine",
        "postgres:16-alpine",
        "postgres:17-alpine",
        "postgres:18-alpine",
    )

    private val containers = HashMap<String, PostgreSQLContainer>()

    @Synchronized
    private fun container(image: String): PostgreSQLContainer =
        containers.getOrPut(image) { PostgreSQLContainer(image).also { it.start() } }

    /** Opens a plain JDBC connection to the default database of the server of [image]. */
    fun rawConnection(image: String): java.sql.Connection {
        val server = container(image)
        return DriverManager.getConnection(server.jdbcUrl, server.username, server.password)
    }

    /**
     * Copies [script] into the container of [image] and runs it with `psql -v ON_ERROR_STOP=1 -f` on the default
     * database. Returns the exit code and the combined output.
     */
    fun runPsqlFile(image: String, script: String): Pair<Int, String> {
        val server = container(image)
        val path = "/tmp/" + UUID.randomUUID() + ".sql"
        server.copyFileToContainer(Transferable.of(script.toByteArray(Charsets.UTF_8)), path)
        val result = server.execInContainer(
            "psql", "-v", "ON_ERROR_STOP=1", "-U", server.username, "-d", server.databaseName, "-f", path,
        )
        return result.exitCode to (result.stdout + result.stderr)
    }

    /** Creates an empty database with a random name on the server of [image] and returns its name. */
    fun emptyDatabase(image: String): String {
        val server = container(image)
        val name = "t_" + UUID.randomUUID().toString().replace("-", "")
        DriverManager.getConnection(server.jdbcUrl, server.username, server.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        return name
    }

    /** Drops the database [name] of the server of [image], also when sessions are still open on it. */
    fun dropDatabase(image: String, name: String) {
        val server = container(image)
        DriverManager.getConnection(server.jdbcUrl, server.username, server.password).use { admin ->
            admin.createStatement().use { it.execute("DROP DATABASE IF EXISTS $name WITH (FORCE)") }
        }
    }

    /** Opens a plain JDBC connection to the database [database] of the server of [image]. */
    fun connect(image: String, database: String): java.sql.Connection {
        val server = container(image)
        return DriverManager.getConnection(PostgresUrls.withDatabase(server.jdbcUrl, database), server.username, server.password)
    }

    /**
     * Like [connect], with the driver option `allowEncodingChanges`, so that a test can set `client_encoding` to a
     * value other than UTF8 on the session.
     */
    fun connectAllowingEncodingChanges(image: String, database: String): java.sql.Connection {
        val server = container(image)
        val properties = java.util.Properties()
        properties.setProperty("user", server.username)
        properties.setProperty("password", server.password)
        properties.setProperty("allowEncodingChanges", "true")
        return DriverManager.getConnection(PostgresUrls.withDatabase(server.jdbcUrl, database), properties)
    }

    /** Opens a session on the database [database] of the server of [image]. */
    fun session(image: String, database: String): JdbcDbSession =
        JdbcDbSession(
            Target(
                id = "test-$database",
                displayName = "$image/$database",
                engine = Engine.POSTGRESQL,
                safety = SafetyMetadata(readOnly = false),
                database = database,
            ),
            connect(image, database),
        )

    /**
     * Copies [script] into the container of [image] and runs it with `psql -v ON_ERROR_STOP=1 -f` on [database].
     * Returns the exit code and the combined output.
     */
    fun runPsqlFileOn(image: String, database: String, script: ByteArray): Pair<Int, String> {
        val server = container(image)
        val path = "/tmp/" + UUID.randomUUID() + ".sql"
        server.copyFileToContainer(Transferable.of(script), path)
        val result = server.execInContainer(
            "psql", "-v", "ON_ERROR_STOP=1", "-U", server.username, "-d", database, "-f", path,
        )
        server.execInContainer("rm", "-f", path)
        return result.exitCode to (result.stdout + result.stderr)
    }

    /** True when [path] exists inside the container of [image]. */
    fun pathExists(image: String, path: String): Boolean = container(image).execInContainer("test", "-e", path).exitCode == 0

    /**
     * Installs a minimal extension named [name] on the server of [image]: its control file and its `1.0` script go into
     * the extension directory of the container (the `SHAREDIR` of `pg_config`). Safe to call again.
     */
    fun installExtension(image: String, name: String, control: String, script: String) {
        val server = container(image)
        val shareDir = rawConnection(image).use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT setting FROM pg_config WHERE name = 'SHAREDIR'").use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }
        server.copyFileToContainer(Transferable.of(control.toByteArray(Charsets.UTF_8)), "$shareDir/extension/$name.control")
        server.copyFileToContainer(Transferable.of(script.toByteArray(Charsets.UTF_8)), "$shareDir/extension/$name--1.0.sql")
    }

    /** Runs `pg_dump --no-owner --no-acl --format=plain` of [database] inside the container of [image]. */
    fun pgDump(image: String, database: String): String {
        val server = container(image)
        val result = server.execInContainer(
            "pg_dump", "--no-owner", "--no-acl", "--format=plain", "-U", server.username, "-d", database,
        )
        check(result.exitCode == 0) { "pg_dump failed: ${result.stderr}" }
        return result.stdout
    }

    /**
     * Creates a database with a random name on the server of [image] and returns a session on it.
     * Each classpath resource in [fixtures] is executed as a SQL script on the new database, in order.
     */
    fun freshDatabase(image: String, vararg fixtures: String): JdbcDbSession =
        freshDatabaseFromScripts(
            image,
            *fixtures.map { fixture ->
                checkNotNull(PostgresServers::class.java.getResourceAsStream(fixture)) {
                    "Fixture not found: $fixture"
                }.use { it.readBytes().toString(Charsets.UTF_8) }
            }.toTypedArray(),
        )

    /**
     * Creates a database with a random name on the server of [image] and returns a session on it.
     * Each of [scripts] is executed as SQL on the new database, in order.
     */
    fun freshDatabaseFromScripts(image: String, vararg scripts: String): JdbcDbSession {
        val server = container(image)
        val name = "t_" + UUID.randomUUID().toString().replace("-", "")
        DriverManager.getConnection(server.jdbcUrl, server.username, server.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        val url = PostgresUrls.withDatabase(server.jdbcUrl, name)
        val connection = DriverManager.getConnection(url, server.username, server.password)
        for (script in scripts) {
            connection.createStatement().use { it.execute(script) }
        }
        val target = Target(
            id = "test-$name",
            displayName = "$image/$name",
            engine = Engine.POSTGRESQL,
            safety = SafetyMetadata(readOnly = false),
            database = name,
        )
        return JdbcDbSession(target, connection)
    }
}
