package dev.rowcrane.plugin.direct

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import dev.rowcrane.engine.core.Engine
import java.sql.Driver
import java.sql.DriverManager

/**
 * The JDBC drivers bundled in the plugin. They are created directly, never looked up through
 * [DriverManager], and released when the plugin is unloaded.
 */
@Service(Service.Level.APP)
class DirectDrivers : Disposable {
    private val postgres = lazy { org.postgresql.Driver() }
    private val mysql = lazy { com.mysql.cj.jdbc.Driver() }

    /** The driver of [engine], created on first use. */
    fun driverFor(engine: Engine): Driver = when (engine) {
        Engine.POSTGRESQL -> postgres.value
        Engine.MYSQL -> mysql.value
    }

    override fun dispose() {
        // Each step is independent: a failure is logged by exception class only (no value or credential) and the
        // next step still runs.
        val ownLoader = DirectDrivers::class.java.classLoader
        val own = try {
            DriverManager.getDrivers().toList().filter { it.javaClass.classLoader === ownLoader }
        } catch (e: Exception) {
            LOG.warn("Cannot list the registered JDBC drivers: ${e.javaClass.name}")
            emptyList()
        }
        for (driver in own) {
            try {
                DriverManager.deregisterDriver(driver)
            } catch (e: Exception) {
                LOG.warn("Cannot deregister JDBC driver ${driver.javaClass.name}: ${e.javaClass.name}")
            }
        }
        if (mysql.isInitialized()) {
            try {
                com.mysql.cj.jdbc.AbandonedConnectionCleanupThread.checkedShutdown()
            } catch (e: Exception) {
                LOG.warn("Cannot stop the MySQL cleanup thread: ${e.javaClass.name}")
            }
        }
    }

    private companion object {
        val LOG = Logger.getInstance(DirectDrivers::class.java)
    }
}
