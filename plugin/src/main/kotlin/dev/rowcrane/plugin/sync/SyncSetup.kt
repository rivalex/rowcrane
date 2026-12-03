package dev.rowcrane.plugin.sync

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.core.sync.Operation
import dev.rowcrane.engine.core.sync.SyncChoices
import dev.rowcrane.engine.core.sync.SyncRequest
import dev.rowcrane.engine.core.sync.SyncDialect
import dev.rowcrane.engine.core.sync.SyncTable
import dev.rowcrane.engine.core.sync.TableChoice
import dev.rowcrane.engine.core.DbSession
import dev.rowcrane.engine.mysql.MysqlIntrospector
import dev.rowcrane.engine.mysql.sync.MysqlSyncDialect
import dev.rowcrane.engine.postgres.PostgresIntrospector
import dev.rowcrane.engine.postgres.sync.PostgresSyncDialect

/** Everything a compare needs, fixed by the sync dialog. The preview keeps it to compare again. */
internal class SyncSetup(
    val source: Target,
    val sourceSchema: String,
    val target: Target,
    val targetSchema: String,
    val operations: Set<Operation>,
    val sourceTables: List<SyncTable>,
    val choices: Map<String, TableChoice>,
) {
    /** The request of a compare: the apply adds the excluded rows to it. */
    fun request(): SyncRequest = SyncRequest(
        sourceId = source.id,
        sourceDatabase = source.database.orEmpty(),
        sourceSchema = sourceSchema,
        targetId = target.id,
        targetDatabase = target.database.orEmpty(),
        targetSchema = targetSchema,
        operations = operations,
        tables = sourceTables,
        excluded = emptyMap(),
    )
}

internal object SyncEngines {
    fun dialectOf(engine: Engine): SyncDialect = when (engine) {
        Engine.POSTGRESQL -> PostgresSyncDialect
        Engine.MYSQL -> MysqlSyncDialect
    }

    /** The tables of the target schema that the sync reads, built like the source tables. */
    fun targetTables(session: DbSession, setup: SyncSetup): List<SyncTable> {
        val model = introspect(session, setup.targetSchema)
        val wanted = setup.sourceTables.map { it.name }.toSet()
        val defs = model.schemas.firstOrNull { it.name == setup.targetSchema }?.tables.orEmpty().filter { it.name in wanted }
        return SyncChoices.syncTables(dialectOf(setup.source.engine), defs, setup.choices)
    }

    fun introspect(session: DbSession, schema: String): SchemaModel = when (session.target.engine) {
        Engine.POSTGRESQL -> PostgresIntrospector(session).introspect(setOf(schema))
        Engine.MYSQL -> MysqlIntrospector(session).introspect(setOf(schema))
    }
}
