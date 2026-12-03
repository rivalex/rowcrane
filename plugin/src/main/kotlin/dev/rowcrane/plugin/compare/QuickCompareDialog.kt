package dev.rowcrane.plugin.compare

import com.intellij.database.psi.DbDataSource
import com.intellij.icons.AllIcons
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.compare.QuickCompareRules
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.SyncDialogRules
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datagrip.ConnectionNotEstablishedException
import dev.rowcrane.plugin.datasource.DataSourceColor
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.TargetMapping
import dev.rowcrane.plugin.dump.plainLabel
import dev.rowcrane.plugin.environment.FlatDotIcon
import dev.rowcrane.plugin.sync.EnvironmentTags
import dev.rowcrane.plugin.sync.SyncCatalogs
import dev.rowcrane.plugin.sync.SyncErrors
import dev.rowcrane.plugin.sync.SyncSelection
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JList

/** One side of a compare as the user chose it: the data source, its resolved [target], the [schema] and the tables read. */
internal class QuickCompareSide(
    val dataSource: DbDataSource,
    val target: Target,
    val schema: String,
    val defs: List<TableDef>,
)

/** What the user chose in the [QuickCompareDialog]: side A and side B. */
internal class QuickCompareChoice(val a: QuickCompareSide, val b: QuickCompareSide)

/** The result of reading the lists of one side. [databases] is empty unless they were reloaded. */
private class SideListing(
    val databases: List<String>,
    val database: String?,
    val schemas: List<String>,
    val schema: String?,
    val defs: List<TableDef>,
)

/** What a side shows, kept to move it to the other side without reading again. */
private class SideSnapshot(
    val dataSource: Any?,
    val databases: List<String>,
    val database: String?,
    val schemas: List<String>,
    val schema: String?,
    val defs: List<TableDef>,
)

/**
 * The Quick Compare dialog: side A and side B, each with a data source, a database (PostgreSQL) and a schema. The lists
 * are read on the DataGrip connection under a modal progress, as the sync dialog does; the checks and the notice are
 * the rules of [QuickCompareRules].
 */
internal class QuickCompareDialog(
    private val project: Project,
    private val selection: SyncSelection,
    dataSources: List<DbDataSource>,
) : DialogWrapper(project) {

    private val options: List<DbDataSource> = SyncDialogRules
        .orderTargets(dataSources.map { SyncDialogRules.TargetOption(it.uniqueId, it.name, false) })
        .map { option -> dataSources.first { it.uniqueId == option.id } }
    private var updating = false

    private val sideA = Side("dialog.compare.side.a")
    private val sideB = Side("dialog.compare.side.b")
    private val notice = JBTextArea().apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        font = UIUtil.getLabelFont()
    }

    init {
        title = RowcraneBundle.message("dialog.compare.title")
        setOKButtonText(RowcraneBundle.message("dialog.compare.ok"))
        init()
        val start = options.firstOrNull { it.uniqueId == selection.resolved.dbDataSource.uniqueId }
        updating = true
        try {
            sideA.dataSourceCombo.selectedItem = start
            sideB.dataSourceCombo.selectedItem = start
        } finally {
            updating = false
        }
        for (side in listOf(sideA, sideB)) {
            side.dataSourceCombo.addActionListener { if (!updating) onDataSourceChanged(side) }
            side.databaseCombo.addActionListener { if (!updating) onDatabaseChanged(side) }
            side.schemaCombo.addActionListener { if (!updating) onSchemaChanged(side) }
        }
        // A is filled from the selection; B is the same data source with nothing chosen.
        applyListing(sideA, read(sideA, selection.resolved.database, true, selection.schema, true, true), true)
        applyListing(sideB, read(sideB, null, true, null, false, false), true)
    }

    override fun createCenterPanel(): JComponent = panel {
        row { text(RowcraneBundle.message("dialog.compare.intro")) }
        row { comment(RowcraneBundle.message("dialog.compare.selection")) }
        sideGroup(sideA)
        sideGroup(sideB)
        row { button(RowcraneBundle.message("dialog.compare.swap")) { swap() } }
        row {
            icon(AllIcons.General.Information)
            cell(notice).align(AlignX.FILL)
        }
    }

    private fun Panel.sideGroup(side: Side) {
        group(RowcraneBundle.message(side.titleKey)) {
            row(RowcraneBundle.message("dialog.compare.data.source")) { cell(side.dataSourceCombo).align(AlignX.FILL) }
            side.databaseRow = row(RowcraneBundle.message("dialog.compare.database")) {
                cell(side.databaseCombo).align(AlignX.FILL)
            }
            row(RowcraneBundle.message("dialog.compare.schema")) { cell(side.schemaCombo).align(AlignX.FILL) }
            row { cell(side.engineLine) }
        }
    }

    private fun stringCombo(): ComboBox<String> = ComboBox<String>().apply { renderer = NameRenderer() }

    /** The widgets and the tables read of one side. */
    private inner class Side(val titleKey: String) {
        val dataSourceCombo = ComboBox(DefaultComboBoxModel(options.toTypedArray())).apply {
            renderer = DataSourceRenderer()
            selectedItem = null
        }
        val databaseCombo = stringCombo()
        val schemaCombo = stringCombo()
        val engineLine = plainLabel("")
        lateinit var databaseRow: Row
        var defs: List<TableDef> = emptyList()

        val dataSource: DbDataSource? get() = dataSourceCombo.selectedItem as? DbDataSource
        val engine: Engine? get() = dataSource?.let { TargetMapping.engineOf(it.dbms) }

        /** The database of the side; MySQL has none (a schema is a database there). */
        fun database(): String? = if (engine == Engine.MYSQL) null else databaseCombo.selectedItem as? String

        fun schema(): String? = schemaCombo.selectedItem as? String
    }

    // ---- loading (modal progress, never on the event dispatch thread) ----

    private fun targetOf(dataSource: DbDataSource, database: String?): Target =
        DataSourceResolver.resolve(project, dataSource, database)?.let { TargetMapping.targetOf(it) }
            ?: throw ConnectionNotEstablishedException(dataSource.name)

    /** Runs [action] under a modal progress; a failure is reported and gives null, a cancel gives null. */
    private fun <T> modal(dataSource: DbDataSource, action: () -> T): T? = try {
        ProgressManager.getInstance().runProcessWithProgressSynchronously(
            ThrowableComputable<T, Exception> { action() },
            RowcraneBundle.message("task.sync.load.title"),
            true,
            project,
        )
    } catch (_: ProcessCanceledException) {
        null
    } catch (_: java.util.concurrent.CancellationException) {
        null
    } catch (e: Exception) {
        RowcraneNotifier.error(project, SyncErrors.describe(e, dataSource.name, dataSource.name))
        null
    }

    /**
     * Reads the lists of the data source of [side]: the databases when [reloadDatabases] (PostgreSQL), the schemas of
     * the chosen database and, when [withTables], the tables of the chosen schema. [database] and [schema] are the
     * wanted entries, a missing one falls back as [SyncDialogRules] says. With [choose] false nothing is chosen: only
     * the first list is read.
     */
    private fun read(
        side: Side,
        database: String?,
        reloadDatabases: Boolean,
        schema: String?,
        withTables: Boolean,
        choose: Boolean,
    ): SideListing? {
        val dataSource = side.dataSource ?: return null
        val engine = side.engine ?: return null
        return modal(dataSource) {
            val postgres = engine == Engine.POSTGRESQL
            val databases = if (postgres && reloadDatabases) {
                SyncCatalogs.databases(project, targetOf(dataSource, null), false)
            } else {
                emptyList()
            }
            val chosenDatabase = when {
                !postgres || !choose -> null
                reloadDatabases -> SyncDialogRules.preset(databases, database)
                else -> database
            }
            if (!choose && postgres) return@modal SideListing(databases, null, emptyList(), null, emptyList())
            val base = targetOf(dataSource, chosenDatabase)
            val schemas = SyncCatalogs.schemas(project, base, false)
            if (!choose) return@modal SideListing(databases, null, schemas, null, emptyList())
            val chosenSchema = SyncDialogRules.presetSchema(engine, schemas, schema)
            val defs = if (withTables && chosenSchema != null) SyncCatalogs.tables(project, base, chosenSchema) else emptyList()
            SideListing(databases, chosenDatabase, schemas, chosenSchema, defs)
        }
    }

    private fun fill(combo: ComboBox<String>, items: List<String>?, selected: String?) {
        if (items != null) combo.model = DefaultComboBoxModel(items.toTypedArray())
        combo.selectedItem = selected
    }

    /** Shows [listing] on [side]; a null listing (failed or cancelled read) empties the lists. */
    private fun applyListing(side: Side, listing: SideListing?, withDatabases: Boolean) {
        updating = true
        try {
            if (withDatabases) fill(side.databaseCombo, listing?.databases.orEmpty(), listing?.database)
            fill(side.schemaCombo, listing?.schemas.orEmpty(), listing?.schema)
            side.defs = listing?.defs.orEmpty()
            side.databaseRow.visible(side.engine != Engine.MYSQL)
        } finally {
            updating = false
        }
        showEngine(side)
        updateButtons()
    }

    private fun onDataSourceChanged(side: Side) {
        applyListing(side, read(side, null, true, null, true, true), true)
    }

    private fun onDatabaseChanged(side: Side) {
        applyListing(side, read(side, side.database(), false, side.schema(), true, true), false)
    }

    private fun onSchemaChanged(side: Side) {
        val dataSource = side.dataSource
        val schema = side.schema()
        side.defs = if (dataSource == null || schema == null) {
            emptyList()
        } else {
            modal(dataSource) { SyncCatalogs.tables(project, targetOf(dataSource, side.database()), schema) }.orEmpty()
        }
        showEngine(side)
        updateButtons()
    }

    /** The engine and the number of tables of [side], once its tables are read. */
    private fun showEngine(side: Side) {
        val engine = side.engine
        side.engineLine.text = if (engine == null || side.schema() == null) {
            ""
        } else {
            RowcraneBundle.message("dialog.compare.side.engine", RowcraneBundle.message("compare.engine.${engine.name}"), side.defs.size)
        }
    }

    // ---- swap, checks and result ----

    private fun snapshotOf(side: Side) = SideSnapshot(
        side.dataSourceCombo.selectedItem,
        (0 until side.databaseCombo.itemCount).map { side.databaseCombo.getItemAt(it) },
        side.databaseCombo.selectedItem as? String,
        (0 until side.schemaCombo.itemCount).map { side.schemaCombo.getItemAt(it) },
        side.schemaCombo.selectedItem as? String,
        side.defs,
    )

    private fun restore(side: Side, snapshot: SideSnapshot) {
        updating = true
        try {
            side.dataSourceCombo.selectedItem = snapshot.dataSource
            fill(side.databaseCombo, snapshot.databases, snapshot.database)
            fill(side.schemaCombo, snapshot.schemas, snapshot.schema)
            side.defs = snapshot.defs
            side.databaseRow.visible(side.engine != Engine.MYSQL)
        } finally {
            updating = false
        }
        showEngine(side)
    }

    /** Exchanges the two sides as they are, without reading them again. */
    private fun swap() {
        val first = snapshotOf(sideA)
        val second = snapshotOf(sideB)
        restore(sideA, second)
        restore(sideB, first)
        updateButtons()
    }

    /** Shows the notice for the two engines and enables Compare as [QuickCompareRules.canCompare] says. */
    private fun updateButtons() {
        if (updating) return
        val dataSourceA = sideA.dataSource
        val dataSourceB = sideB.dataSource
        val engineA = sideA.engine
        val engineB = sideB.engine
        if (dataSourceA == null || dataSourceB == null || engineA == null || engineB == null) {
            isOKActionEnabled = false
            notice.text = ""
            return
        }
        notice.text = RowcraneBundle.message(QuickCompareRules.noticeKey(engineA, engineB))
        isOKActionEnabled = QuickCompareRules.canCompare(
            engineA, dataSourceA.uniqueId, sideA.database(), sideA.schema().orEmpty(),
            engineB, dataSourceB.uniqueId, sideB.database(), sideB.schema().orEmpty(),
        )
    }

    private fun resolved(side: Side): QuickCompareSide? {
        val dataSource = side.dataSource ?: return null
        val schema = side.schema() ?: return null
        val target = DataSourceResolver.resolve(project, dataSource, side.database())?.let { TargetMapping.targetOf(it) } ?: return null
        return QuickCompareSide(dataSource, target, schema, side.defs)
    }

    /** Call only after the dialog closed with OK; null when a data source is no longer available. */
    fun result(): QuickCompareChoice? {
        val a = resolved(sideA) ?: return null
        val b = resolved(sideB) ?: return null
        return QuickCompareChoice(a, b)
    }

    // ---- renderers ----

    /** Renders a name from the database: HTML is disabled before the text is set. */
    private class NameRenderer : SimpleListCellRenderer<String>() {
        override fun customize(list: JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
            putClientProperty("html.disable", true)
            text = value.orEmpty()
        }
    }

    /** A data source with its colour dot and its environment. */
    private inner class DataSourceRenderer : ColoredListCellRenderer<DbDataSource>() {
        override fun customizeCellRenderer(
            list: JList<out DbDataSource>,
            value: DbDataSource?,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ) {
            if (value == null) return
            icon = DataSourceColor.of(project, value)?.let { FlatDotIcon(it) }
            append(value.name)
            append("  " + RowcraneBundle.message("environment.${EnvironmentTags.get(value.uniqueId).name}"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }
}
