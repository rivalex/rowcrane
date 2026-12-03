package dev.rowcrane.engine.core.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.model.TableDef

/** One side of a saved sync: the data source by its id, the database (null on MySQL) and the schema. */
public data class ProfileEndpoint(public val dataSourceId: String, public val database: String?, public val schema: String)

/**
 * A saved sync. [tables] holds the choice of every included table by name. It holds names and choices only: no rows,
 * no values, no credentials.
 */
public data class SyncProfile(
    public val name: String,
    public val engine: Engine,
    public val source: ProfileEndpoint,
    public val target: ProfileEndpoint,
    public val operations: Set<Operation>,
    public val tables: Map<String, TableChoice>,
)

/** One table choice as the store keeps it: plain strings. */
public data class RawChoice(
    public val table: String,
    public val key: List<String>,
    public val excluded: List<String>,
    public val keepTarget: List<String>,
)

/** A profile as the store keeps it: plain strings and lists, read back through [SyncProfiles.decode]. */
public data class RawProfile(
    public val name: String,
    public val engine: String,
    public val sourceId: String,
    public val sourceDatabase: String?,
    public val sourceSchema: String,
    public val targetId: String,
    public val targetDatabase: String?,
    public val targetSchema: String,
    public val operations: List<String>,
    public val tables: List<RawChoice>,
)

/** What is wrong with a profile name. */
public enum class NameProblem { BLANK, TOO_LONG }

/** What a loaded profile names that no longer exists. */
public enum class MissingKind { SOURCE_DATABASE, SOURCE_SCHEMA, TARGET, TARGET_DATABASE, TARGET_SCHEMA, TABLE, KEY }

/** @property name the database, schema, data source or table that is not found. */
public data class Missing(public val kind: MissingKind, public val name: String)

/** The rules of saved sync profiles: names, which profiles to offer, how a profile is loaded back, how it is stored. */
public object SyncProfiles {
    public const val MAX_NAME: Int = 100

    /** The problem of [name] once trimmed, or null. */
    public fun nameProblem(name: String): NameProblem? {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() -> NameProblem.BLANK
            trimmed.length > MAX_NAME -> NameProblem.TOO_LONG
            else -> null
        }
    }

    /** The name among [existing] equal to the trimmed [name] ignoring case, or null: names are unique per project. */
    public fun replaces(name: String, existing: List<String>): String? {
        val trimmed = name.trim()
        return existing.firstOrNull { it.equals(trimmed, ignoreCase = true) }
    }

    /** The profiles of [engine] whose source is the data source [sourceId], sorted by name ignoring case. */
    public fun forSource(profiles: List<SyncProfile>, engine: Engine, sourceId: String): List<SyncProfile> =
        profiles.filter { it.engine == engine && it.source.dataSourceId == sourceId }.sortedBy { it.name.lowercase() }

    /**
     * The [saved] value when [offered] holds it, else null with a [Missing] of [kind] added to [missing]. A null [saved]
     * value is no miss.
     */
    public fun pick(saved: String?, offered: List<String>, kind: MissingKind, missing: MutableList<Missing>): String? {
        if (saved == null) return null
        if (saved in offered) return saved
        missing += Missing(kind, saved)
        return null
    }

    /**
     * The choices of the [saved] tables found among [defs]. A saved choice whose key is still offered and whose columns
     * pass [SyncChoices.check] is kept; another gets [SyncChoices.defaultChoice] and a [MissingKind.KEY] miss; a table
     * with no usable key is left out with a [MissingKind.KEY] miss. A saved table with no def is a [MissingKind.TABLE]
     * miss.
     */
    public fun tableChoices(saved: Map<String, TableChoice>, defs: List<TableDef>, missing: MutableList<Missing>): Map<String, TableChoice> {
        val byName = defs.associateBy { it.name }
        val result = LinkedHashMap<String, TableChoice>()
        for ((name, choice) in saved) {
            val def = byName[name]
            if (def == null) {
                missing += Missing(MissingKind.TABLE, name)
                continue
            }
            val keys = SyncChoices.matchKeys(def)
            if (keys.isEmpty()) {
                missing += Missing(MissingKind.KEY, name)
                continue
            }
            if (choice.key in keys && SyncChoices.check(def, choice.key, choice.excluded, choice.keepTarget) == null) {
                result[name] = choice
            } else {
                missing += Missing(MissingKind.KEY, name)
                result[name] = SyncChoices.defaultChoice(def)
            }
        }
        return result
    }

    /** The profile [raw] stands for, or null when it does not decode : an unknown engine or operation, a blank id or schema, a repeated or blank table, an invalid choice. */
    public fun decode(raw: RawProfile): SyncProfile? {
        if (nameProblem(raw.name) != null) return null
        val engine = Engine.entries.firstOrNull { it.name == raw.engine } ?: return null
        if (raw.sourceId.isBlank() || raw.sourceSchema.isBlank() || raw.targetId.isBlank() || raw.targetSchema.isBlank()) return null
        val operations = raw.operations.map { op -> Operation.entries.firstOrNull { it.name == op } ?: return null }.toSet()
        val tables = LinkedHashMap<String, TableChoice>()
        for (choice in raw.tables) {
            if (choice.table.isBlank() || choice.table in tables) return null
            tables[choice.table] = runCatching {
                TableChoice(choice.key, choice.excluded.toSet(), choice.keepTarget.toSet())
            }.getOrNull() ?: return null
        }
        return SyncProfile(
            raw.name.trim(), engine,
            ProfileEndpoint(raw.sourceId, raw.sourceDatabase, raw.sourceSchema),
            ProfileEndpoint(raw.targetId, raw.targetDatabase, raw.targetSchema),
            operations, tables,
        )
    }

    /** The stored form of [profile]; [decode] gives it back. */
    public fun encode(profile: SyncProfile): RawProfile = RawProfile(
        profile.name, profile.engine.name,
        profile.source.dataSourceId, profile.source.database, profile.source.schema,
        profile.target.dataSourceId, profile.target.database, profile.target.schema,
        Operation.entries.filter { it in profile.operations }.map { it.name },
        profile.tables.map { (table, c) -> RawChoice(table, c.key, c.excluded.toList(), c.keepTarget.toList()) },
    )
}
