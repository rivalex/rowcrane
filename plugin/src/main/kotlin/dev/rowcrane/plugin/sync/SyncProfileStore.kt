package dev.rowcrane.plugin.sync

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project
import dev.rowcrane.engine.core.sync.RawChoice
import dev.rowcrane.engine.core.sync.RawProfile
import dev.rowcrane.engine.core.sync.SyncProfile
import dev.rowcrane.engine.core.sync.SyncProfiles

/**
 * The saved sync profiles of a project, kept in the workspace file: local to this machine, never shared through VCS. It
 * only stores; every rule (names, decoding, which profile a name replaces) is in [SyncProfiles].
 */
@Service(Service.Level.PROJECT)
@State(name = "RowcraneSyncProfiles", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class SyncProfileStore : PersistentStateComponent<SyncProfileStore.ProfilesState> {

    class ChoiceBean {
        var table: String = ""
        var key: MutableList<String> = ArrayList()
        var excluded: MutableList<String> = ArrayList()
        var keepTarget: MutableList<String> = ArrayList()
    }

    class ProfileBean {
        var name: String = ""
        var engine: String = ""
        var sourceId: String = ""
        var sourceDatabase: String? = null
        var sourceSchema: String = ""
        var targetId: String = ""
        var targetDatabase: String? = null
        var targetSchema: String = ""
        var operations: MutableList<String> = ArrayList()
        var tables: MutableList<ChoiceBean> = ArrayList()
    }

    class ProfilesState {
        var profiles: MutableList<ProfileBean> = ArrayList()
    }

    private var current = ProfilesState()

    override fun getState(): ProfilesState = current

    override fun loadState(state: ProfilesState) {
        current = state
    }

    /** The stored profiles that decode; the others are skipped. */
    fun all(): List<SyncProfile> = current.profiles.mapNotNull { SyncProfiles.decode(raw(it)) }

    /** Stores [profile], replacing the profile whose name [SyncProfiles.replaces] finds. */
    fun save(profile: SyncProfile) {
        val replaced = SyncProfiles.replaces(profile.name, current.profiles.map { it.name })
        current.profiles.removeAll { it.name == replaced }
        current.profiles.add(bean(SyncProfiles.encode(profile)))
    }

    /** Removes the profile named [name]. */
    fun delete(name: String) {
        current.profiles.removeAll { it.name == name }
    }

    private fun raw(bean: ProfileBean) = RawProfile(
        bean.name, bean.engine, bean.sourceId, bean.sourceDatabase, bean.sourceSchema,
        bean.targetId, bean.targetDatabase, bean.targetSchema, bean.operations.toList(),
        bean.tables.map { RawChoice(it.table, it.key.toList(), it.excluded.toList(), it.keepTarget.toList()) },
    )

    private fun bean(raw: RawProfile) = ProfileBean().apply {
        name = raw.name
        engine = raw.engine
        sourceId = raw.sourceId
        sourceDatabase = raw.sourceDatabase
        sourceSchema = raw.sourceSchema
        targetId = raw.targetId
        targetDatabase = raw.targetDatabase
        targetSchema = raw.targetSchema
        operations = raw.operations.toMutableList()
        tables = raw.tables.mapTo(ArrayList()) { c ->
            ChoiceBean().apply {
                table = c.table
                key = c.key.toMutableList()
                excluded = c.excluded.toMutableList()
                keepTarget = c.keepTarget.toMutableList()
            }
        }
    }

    companion object {
        fun getInstance(project: Project): SyncProfileStore = project.getService(SyncProfileStore::class.java)
    }
}
