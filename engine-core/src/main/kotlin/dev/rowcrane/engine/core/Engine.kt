package dev.rowcrane.engine.core

/**
 * Database engine families supported by Rowcrane.
 *
 * Sync and restore are allowed only between targets of the same family; different major versions are allowed.
 */
public enum class Engine {
    POSTGRESQL,
    MYSQL,
}
