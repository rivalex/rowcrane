package dev.rowcrane.plugin.sync

import com.intellij.database.psi.DbDataSource
import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.InputValidatorEx
import com.intellij.openapi.ui.Messages
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.dsl.builder.AlignX
import dev.rowcrane.engine.core.sync.Missing
import dev.rowcrane.engine.core.sync.MissingKind
import dev.rowcrane.engine.core.sync.NameProblem
import dev.rowcrane.engine.core.sync.ProfileEndpoint
import dev.rowcrane.engine.core.sync.SyncProfile
import dev.rowcrane.engine.core.sync.SyncProfiles
import dev.rowcrane.engine.core.sync.SyncStep
import dev.rowcrane.engine.core.sync.SyncWizard
import dev.rowcrane.plugin.dump.plainLabel
import dev.rowcrane.plugin.dump.stepHeader
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.CardLayout
import java.awt.event.ActionEvent
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.RowFilter
import javax.swing.event.DocumentEvent
import javax.swing.table.TableRowSorter
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.ChoiceProblem
import dev.rowcrane.engine.core.sync.Operation
import dev.rowcrane.engine.core.sync.SyncChoices
import dev.rowcrane.engine.core.sync.SyncDialogRules
import dev.rowcrane.engine.core.sync.SyncDialogRules.Blocked
import dev.rowcrane.engine.core.sync.SyncDialogRules.Endpoint
import dev.rowcrane.engine.core.sync.TableChoice
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.RowcraneNotifier
import dev.rowcrane.plugin.datagrip.ConnectionNotEstablishedException
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.TargetMapping
import java.awt.Dimension
import javax.swing.DefaultCellEditor
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellEditor

/** What the user chose in the [SyncDialog]. [sourceDefs] are the checked source tables, each with a usable match key. */
internal class SyncDialogResult(
    val sourceDatabase: String?,
    val sourceSchema: String,
    val sourceDefs: List<TableDef>,
    val targetDataSource: DbDataSource,
    val targetDatabase: String?,
    val targetSchema: String,
    val operations: Set<Operation>,
    val choices: Map<String, TableChoice>,
)

/** A data source offered as target, with whether it is read-only. */
private class TargetItem(val dataSource: DbDataSource, val readOnly: Boolean)

/** The result of reading the lists of one data source. [databases] is empty unless they were reloaded. */
private class Listing(
    val databases: List<String>,
    val database: String?,
    val schemas: List<String>,
    val schema: String?,
    val defs: List<TableDef>,
)

/** The entry of the profile combo that loads nothing. */
private object NoProfile

/**
 * The sync wizard: Source, Target, Tables and Options, with Back and Next, Compare on the last step. The
 * lists are read on the DataGrip connection under a modal progress; the rules of the steps are in [SyncWizard] and
 * [SyncDialogRules], the rules of saved profiles in [SyncProfiles].
 */
internal class SyncDialog(
    private val project: Project,
    private val selection: SyncSelection,
    targets: List<DbDataSource>,
) : DialogWrapper(project) {

    private val engine = selection.target.engine
    private val sourceDataSource: DbDataSource = selection.resolved.dbDataSource
    private var updating = false
    private var step = SyncStep.SOURCE
    private val store = SyncProfileStore.getInstance(project)

    private val cards = CardLayout()
    private val cardPanel = JPanel(cards)
    private val backAction = object : DialogWrapperAction(RowcraneBundle.message("dialog.dump.back")) {
        override fun doAction(e: ActionEvent) {
            table.cellEditor?.stopCellEditing()
            SyncWizard.previous(step)?.let { showStep(it) }
        }
    }

    private val profileCombo = ComboBox<Any>().apply { renderer = ProfileRenderer() }
    private val deleteProfileButton = JButton(RowcraneBundle.message("dialog.sync.profile.delete"))
    private val missingText = textArea()
    private val showAllBox = JBCheckBox(RowcraneBundle.message("dialog.sync.show.all.databases"), false)
    private val sourceDatabaseCombo = stringCombo()
    private val sourceSchemaCombo = stringCombo()
    private val targetItems = SyncDialogRules.orderTargets(targets.map { SyncDialogRules.TargetOption(it.uniqueId, it.name, readOnlyOf(it)) })
        .map { option -> TargetItem(targets.first { it.uniqueId == option.id }, option.readOnly) }
    private val targetCombo = ComboBox(DefaultComboBoxModel(targetItems.toTypedArray())).apply {
        renderer = TargetRenderer()
        selectedItem = null
    }
    private val targetDatabaseCombo = stringCombo()
    private val targetSchemaCombo = stringCombo()
    private val targetEnvironment = plainLabel("")
    private val insertBox = JBCheckBox(RowcraneBundle.message("dialog.sync.operation.insert"), true)
    private val updateBox = JBCheckBox(RowcraneBundle.message("dialog.sync.operation.update"), true)
    private val deleteBox = JBCheckBox(RowcraneBundle.message("dialog.sync.operation.delete"), false)
    private val tableModel = TablesModel()
    private val table = KeyTable(tableModel)
    private val filterField = SearchTextField(false)
    private val summary = plainLabel("")
    private val recap = textArea()
    private val reasons = SyncStep.entries.associateWith { reasonLabel() }

    init {
        title = RowcraneBundle.message("dialog.sync.title")
        setOKButtonText(RowcraneBundle.message("dialog.dump.next"))
        init()
        sourceDatabaseCombo.addActionListener { if (!updating) onSourceDatabaseChanged() }
        sourceSchemaCombo.addActionListener { if (!updating) onSourceSchemaChanged() }
        targetCombo.addActionListener { if (!updating) onTargetDataSourceChanged() }
        targetDatabaseCombo.addActionListener { if (!updating) onTargetDatabaseChanged() }
        targetSchemaCombo.addActionListener { if (!updating) updateButtons() }
        showAllBox.addActionListener { if (!updating) onShowAllChanged() }
        for (box in listOf(insertBox, updateBox, deleteBox)) box.addActionListener { updateButtons() }
        tableModel.addTableModelListener { updateButtons() }
        filterField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = applyFilter()
        })
        profileCombo.addActionListener { if (!updating) onProfileChosen() }
        deleteProfileButton.addActionListener { deleteProfile() }
        fillProfiles(null)
        loadSource()
        showStep(SyncStep.SOURCE)
    }

    private fun readOnlyOf(dataSource: DbDataSource): Boolean =
        DataSourceResolver.resolve(project, dataSource, null)?.local?.isReadOnly == true

    private fun serverOf(dataSource: DbDataSource): String? =
        SyncDialogRules.serverKey(engine, DataSourceResolver.resolve(project, dataSource, null)?.local?.url)

    private fun stringCombo(): ComboBox<String> = ComboBox<String>().apply { renderer = NameRenderer() }

    /** Plain text that wraps at the width of the step; never read as HTML. */
    private fun textArea(): JBTextArea = JBTextArea().apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        font = UIUtil.getLabelFont()
    }

    private fun reasonLabel(): JBLabel = plainLabel("").apply { icon = AllIcons.General.Warning; isVisible = false }

    private fun schemaLabelKey(prefix: String): String =
        if (engine == Engine.MYSQL) "dialog.sync.$prefix.database" else "dialog.sync.$prefix.schema"

    override fun createActions(): Array<Action> = arrayOf(backAction, okAction, cancelAction)

    override fun createCenterPanel(): JComponent {
        table.preferredScrollableViewportSize = Dimension(760, 260)
        val source = panel {
            stepHeader("dialog.sync.step.source")
            row(RowcraneBundle.message("dialog.sync.profile")) {
                cell(profileCombo).align(AlignX.FILL).resizableColumn()
                cell(deleteProfileButton)
            }
            row { cell(missingText).align(AlignX.FILL) }
            row { cell(showAllBox) }
            row(RowcraneBundle.message("dialog.sync.source.data.source")) { cell(plainLabel(selection.target.displayName)) }
            if (engine != Engine.MYSQL) {
                row(RowcraneBundle.message("dialog.sync.source.database")) { cell(sourceDatabaseCombo).align(AlignX.FILL) }
            }
            row(RowcraneBundle.message(schemaLabelKey("source"))) { cell(sourceSchemaCombo).align(AlignX.FILL) }
            row { cell(reasons.getValue(SyncStep.SOURCE)) }
        }
        val target = panel {
            stepHeader("dialog.sync.step.target")
            row(RowcraneBundle.message("dialog.sync.target.data.source")) { cell(targetCombo).align(AlignX.FILL) }
            if (engine != Engine.MYSQL) {
                row(RowcraneBundle.message("dialog.sync.target.database")) { cell(targetDatabaseCombo).align(AlignX.FILL) }
            }
            row(RowcraneBundle.message(schemaLabelKey("target"))) { cell(targetSchemaCombo).align(AlignX.FILL) }
            row { cell(targetEnvironment) }
            row { cell(reasons.getValue(SyncStep.TARGET)) }
        }
        val tables = panel {
            stepHeader("dialog.sync.step.tables")
            row(RowcraneBundle.message("dialog.sync.tables.filter")) {
                cell(filterField).align(AlignX.FILL).resizableColumn()
                button(RowcraneBundle.message("dialog.sync.tables.select.all")) { checkShown(true) }
                button(RowcraneBundle.message("dialog.sync.tables.select.none")) { checkShown(false) }
            }
            row { comment(RowcraneBundle.message("dialog.sync.tables.hint")) }
            row { cell(JBScrollPane(table)).align(Align.FILL) }.resizableRow()
            row { cell(summary) }
            row { cell(reasons.getValue(SyncStep.TABLES)) }
        }
        val options = panel {
            stepHeader("dialog.sync.step.options")
            row { cell(insertBox) }
            row { comment(RowcraneBundle.message("dialog.sync.operation.insert.hint")) }
            row { cell(updateBox) }
            row { comment(RowcraneBundle.message("dialog.sync.operation.update.hint")) }
            row { cell(deleteBox) }
            row { comment(RowcraneBundle.message("dialog.sync.operation.delete.hint")) }
            separator()
            row { cell(recap).align(AlignX.FILL) }
            row { button(RowcraneBundle.message("dialog.sync.profile.save")) { saveProfile() } }
            row { cell(reasons.getValue(SyncStep.OPTIONS)) }
        }
        cardPanel.add(source, SyncStep.SOURCE.name)
        cardPanel.add(target, SyncStep.TARGET.name)
        cardPanel.add(tables, SyncStep.TABLES.name)
        cardPanel.add(options, SyncStep.OPTIONS.name)
        return cardPanel
    }

    /** Shows the card of [to] and sets the buttons for it. */
    private fun showStep(to: SyncStep) {
        step = to
        cards.show(cardPanel, to.name)
        setOKButtonText(RowcraneBundle.message(if (SyncWizard.isLast(to)) "dialog.sync.ok" else "dialog.dump.next"))
        backAction.isEnabled = SyncWizard.previous(to) != null
        if (to == SyncStep.OPTIONS) recap.text = recapText()
        updateButtons()
    }

    override fun doOKAction() {
        table.cellEditor?.stopCellEditing()
        updateButtons()
        if (!isOKActionEnabled) return
        val next = SyncWizard.next(step)
        if (next != null) {
            showStep(next)
            return
        }
        super.doOKAction()
    }

    // ---- loading (modal progress, never on the event dispatch thread) ----

    private fun targetOf(dataSource: DbDataSource, database: String?): Target =
        DataSourceResolver.resolve(project, dataSource, if (engine == Engine.MYSQL) null else database)
            ?.let { TargetMapping.targetOf(it) }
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
     * Reads the lists of [dataSource]: the databases when [reloadDatabases] (PostgreSQL), the schemas of the chosen
     * database and, when [withTables], the tables of the chosen schema. [database] and [schema] are the wanted
     * entries; a missing one falls back as [SyncDialogRules.preset] says. For the target ([isTarget]) the database of its
     * URL is preferred, see [SyncDialogRules.presetTargetDatabase].
     */
    private fun list(
        dataSource: DbDataSource,
        database: String?,
        reloadDatabases: Boolean,
        schema: String?,
        withTables: Boolean,
        isTarget: Boolean = false,
    ): Listing? {
        val showAll = showAllBox.isSelected
        return modal(dataSource) {
            val postgres = engine == Engine.POSTGRESQL
            val databases = if (postgres && reloadDatabases) SyncCatalogs.databases(project, targetOf(dataSource, null), showAll) else emptyList()
            val urlDatabase = if (isTarget) SyncCatalogs.urlDatabaseOf(project, dataSource) else null
            val chosenDatabase = when {
                !postgres -> null
                reloadDatabases && isTarget -> SyncDialogRules.presetTargetDatabase(databases, urlDatabase, database)
                reloadDatabases -> SyncDialogRules.preset(databases, database)
                else -> database
            }
            val base = targetOf(dataSource, chosenDatabase)
            val schemas = SyncCatalogs.schemas(project, base, showAll)
            val chosenSchema = if (isTarget) {
                SyncDialogRules.presetTargetSchema(engine, schemas, urlDatabase, schema)
            } else {
                SyncDialogRules.presetSchema(engine, schemas, schema)
            }
            val defs = if (withTables && chosenSchema != null) SyncCatalogs.tables(project, base, chosenSchema) else emptyList()
            Listing(databases, chosenDatabase, schemas, chosenSchema, defs)
        }
    }

    private fun fill(combo: ComboBox<String>, items: List<String>?, selected: String?) {
        if (items != null) combo.model = DefaultComboBoxModel(items.toTypedArray())
        combo.selectedItem = selected
    }

    private fun applyTables(database: String?, schema: String?, defs: List<TableDef>) {
        val onSelectedScope = database == selection.resolved.database && schema == selection.schema
        tableModel.load(defs, SyncDialogRules.preselected(defs.map { it.name }, selection.tables, onSelectedScope))
        applyFilter()
    }

    private fun loadSource() {
        val listing = list(sourceDataSource, selection.resolved.database, true, selection.schema, true)
        updating = true
        try {
            fill(sourceDatabaseCombo, listing?.databases.orEmpty(), listing?.database)
            fill(sourceSchemaCombo, listing?.schemas.orEmpty(), listing?.schema)
            applyTables(listing?.database, listing?.schema, listing?.defs.orEmpty())
        } finally {
            updating = false
        }
    }

    /** The lists change with the toggle: both sides are read again from their defaults (the tables are checked again). */
    private fun onShowAllChanged() {
        loadSource()
        if (targetCombo.selectedItem != null) onTargetDataSourceChanged()
    }

    private fun onSourceDatabaseChanged() {
        val database = sourceDatabaseCombo.selectedItem as? String
        val listing = list(sourceDataSource, database, false, sourceSchemaCombo.selectedItem as? String, true)
        updating = true
        try {
            fill(sourceSchemaCombo, listing?.schemas.orEmpty(), listing?.schema)
            applyTables(database, listing?.schema, listing?.defs.orEmpty())
        } finally {
            updating = false
        }
    }

    private fun onSourceSchemaChanged() {
        val schema = sourceSchemaCombo.selectedItem as? String
        val database = sourceDatabase()
        val defs = if (schema == null) emptyList() else modal(sourceDataSource) {
            SyncCatalogs.tables(project, targetOf(sourceDataSource, database), schema)
        }.orEmpty()
        applyTables(database, schema, defs)
    }

    private fun onTargetDataSourceChanged() {
        val item = targetCombo.selectedItem as? TargetItem ?: return
        val listing = list(item.dataSource, sourceDatabase(), true, sourceSchemaCombo.selectedItem as? String, false, isTarget = true)
        updating = true
        try {
            fill(targetDatabaseCombo, listing?.databases.orEmpty(), listing?.database)
            fill(targetSchemaCombo, listing?.schemas.orEmpty(), listing?.schema)
        } finally {
            updating = false
        }
        showTargetEnvironment()
        updateButtons()
    }

    private fun onTargetDatabaseChanged() {
        val item = targetCombo.selectedItem as? TargetItem ?: return
        val listing = list(item.dataSource, targetDatabaseCombo.selectedItem as? String, false, targetSchemaCombo.selectedItem as? String, false, isTarget = true)
        updating = true
        try {
            fill(targetSchemaCombo, listing?.schemas.orEmpty(), listing?.schema)
        } finally {
            updating = false
        }
        showTargetEnvironment()
        updateButtons()
    }

    // ---- validation and result ----

    private fun sourceEndpoint(): Endpoint =
        Endpoint(sourceDataSource.uniqueId, sourceDatabase(), sourceSchemaCombo.selectedItem as? String, serverOf(sourceDataSource))

    /** Every reason the wizard cannot reach Compare, in the order of [SyncDialogRules.blockedAll]. */
    private fun blockedAll(): List<Blocked> {
        val targetItem = targetCombo.selectedItem as? TargetItem
        return SyncDialogRules.blockedAll(
            engine = engine,
            source = sourceEndpoint(),
            target = targetItem?.let {
                Endpoint(it.dataSource.uniqueId, targetDatabase(), targetSchemaCombo.selectedItem as? String, serverOf(it.dataSource))
            },
            targetName = targetItem?.dataSource?.name,
            targetReadOnly = targetItem?.readOnly == true,
            checked = tableModel.checkedRows().map { it.def },
            operationCount = operations().size,
        )
    }

    /** The text of the first choice error of an included row, or null. */
    private fun choiceError(): String? {
        for (row in tableModel.checkedRows()) {
            if (row.keys.isEmpty()) continue
            val error = SyncChoices.check(row.def, row.key(), row.excludedSet(), row.keptSet()) ?: continue
            val key = when (error.problem) {
                ChoiceProblem.UNKNOWN_COLUMN -> "dialog.sync.error.unknown.column"
                ChoiceProblem.KEPT_NOT_EXCLUDED -> "dialog.sync.error.kept.not.excluded"
                ChoiceProblem.KEPT_IS_KEY -> "dialog.sync.error.kept.key"
            }
            return RowcraneBundle.message(key, row.def.name, error.column)
        }
        return null
    }

    /** Shows the reason of the current step and enables Next or Compare as [SyncWizard.canAdvance] says. */
    private fun updateButtons() {
        if (updating) return
        val blocked = blockedAll()
        val choiceError = choiceError()
        val reason = SyncWizard.blockedOn(step, blocked)?.let { text(it) }
            ?: choiceError?.takeIf { step == SyncStep.TABLES }
        reasons.forEach { (s, label) ->
            label.text = if (s == step) reason.orEmpty() else ""
            label.isVisible = s == step && reason != null
        }
        isOKActionEnabled = SyncWizard.canAdvance(step, blocked, choiceError != null)
        val checked = tableModel.checkedRows().size
        summary.text = RowcraneBundle.message("dialog.sync.tables.summary", checked, tableModel.rowCount)
        deleteProfileButton.isEnabled = profileCombo.selectedItem is SyncProfile
    }

    /** The message of a [Blocked]; shown as plain text, so names need no escaping. */
    private fun text(blocked: Blocked): String {
        val key = SyncDialogRules.messageKey(blocked.problem)
        return blocked.detail?.let { RowcraneBundle.message(key, it) } ?: RowcraneBundle.message(key)
    }

    private fun showTargetEnvironment() {
        val item = targetCombo.selectedItem as? TargetItem
        val environment = item?.let { environmentOf(it.dataSource) }
        targetEnvironment.text = environment?.let { RowcraneBundle.message("dialog.sync.target.environment", it) }.orEmpty()
    }

    private fun environmentOf(dataSource: DbDataSource): String {
        val environment = DataSourceResolver.resolve(project, dataSource, null)?.let { TargetMapping.targetOf(it) }?.safety?.environment
        return RowcraneBundle.message("environment.${environment?.name ?: "UNKNOWN"}")
    }

    private fun recapText(): String {
        val item = targetCombo.selectedItem as? TargetItem
        val sourcePlace = listOfNotNull(sourceDatabase(), sourceSchemaCombo.selectedItem as? String).joinToString(".")
        val targetPlace = listOfNotNull(targetDatabase(), targetSchemaCombo.selectedItem as? String).joinToString(".")
        val ops = operations().map { RowcraneBundle.message("dialog.sync.operation.${it.name.lowercase()}") }
        return listOf(
            RowcraneBundle.message("dialog.sync.recap.source", selection.target.displayName, sourcePlace),
            RowcraneBundle.message(
                "dialog.sync.recap.target", item?.dataSource?.name.orEmpty(), targetPlace,
                item?.let { environmentOf(it.dataSource) }.orEmpty(),
            ),
            RowcraneBundle.message("dialog.sync.recap.tables", tableModel.checkedRows().size),
            RowcraneBundle.message("dialog.sync.recap.operations", ops.joinToString(", ")),
        ).joinToString("\n")
    }

    // ---- table filter ----

    private fun applyFilter() {
        val shown = SyncWizard.filter(tableModel.rows.map { it.def.name }, filterField.text).toSet()
        table.rowSorter = TableRowSorter(tableModel).apply {
            rowFilter = object : RowFilter<TablesModel, Int>() {
                override fun include(entry: Entry<out TablesModel, out Int>): Boolean =
                    tableModel.rows[entry.identifier].def.name in shown
            }
        }
        updateButtons()
    }

    /** Select all or none, on the rows the filter shows; Select all checks only tables with a usable key. */
    private fun checkShown(checked: Boolean) {
        val shown = SyncWizard.filter(tableModel.rows.map { it.def.name }, filterField.text).toSet()
        val names = if (checked) SyncDialogRules.checkable(tableModel.defs()).filterTo(HashSet()) { it in shown } else shown
        tableModel.setChecked(names, checked)
    }

    // ---- profiles ----

    private fun fillProfiles(selected: String?) {
        updating = true
        try {
            val profiles = SyncProfiles.forSource(store.all(), engine, sourceDataSource.uniqueId)
            profileCombo.model = DefaultComboBoxModel((listOf<Any>(NoProfile) + profiles).toTypedArray())
            profileCombo.selectedItem = profiles.firstOrNull { it.name == selected } ?: NoProfile
        } finally {
            updating = false
        }
        deleteProfileButton.isEnabled = profileCombo.selectedItem is SyncProfile
    }

    private fun items(combo: ComboBox<String>): List<String> = (0 until combo.itemCount).map { combo.getItemAt(it) }

    /** Fills every step from the chosen profile; what no longer exists is left out and listed. Never compares. */
    private fun onProfileChosen() {
        val profile = profileCombo.selectedItem as? SyncProfile
        if (profile == null) {
            updateButtons()
            return
        }
        val missing = mutableListOf<Missing>()
        // Source: database (PostgreSQL), schema, tables.
        if (engine != Engine.MYSQL) {
            val database = SyncProfiles.pick(profile.source.database, items(sourceDatabaseCombo), MissingKind.SOURCE_DATABASE, missing)
            if (database != null && database != sourceDatabaseCombo.selectedItem) {
                val listing = list(sourceDataSource, database, false, null, false)
                updating = true
                try {
                    fill(sourceDatabaseCombo, null, database)
                    fill(sourceSchemaCombo, listing?.schemas.orEmpty(), listing?.schema)
                } finally {
                    updating = false
                }
            }
        }
        val schema = SyncProfiles.pick(profile.source.schema, items(sourceSchemaCombo), MissingKind.SOURCE_SCHEMA, missing)
        if (schema != null) {
            updating = true
            try {
                fill(sourceSchemaCombo, null, schema)
            } finally {
                updating = false
            }
            onSourceSchemaChanged()
            val choices = SyncProfiles.tableChoices(profile.tables, tableModel.defs(), missing)
            tableModel.applyChoices(choices)
        }
        // Target: data source, database (PostgreSQL), schema.
        val targetItem = targetItems.firstOrNull { it.dataSource.uniqueId == profile.target.dataSourceId }
        if (targetItem == null) {
            missing += Missing(MissingKind.TARGET, profile.target.dataSourceId)
        } else {
            updating = true
            try {
                targetCombo.selectedItem = targetItem
            } finally {
                updating = false
            }
            var listing = list(targetItem.dataSource, profile.target.database, true, profile.target.schema, false, isTarget = true)
            if (engine != Engine.MYSQL && listing != null) {
                val database = SyncProfiles.pick(profile.target.database, listing.databases, MissingKind.TARGET_DATABASE, missing)
                if (database != null && database != listing.database) {
                    listing = list(targetItem.dataSource, database, false, profile.target.schema, false, isTarget = true)
                        ?.let { Listing(listing!!.databases, database, it.schemas, it.schema, emptyList()) }
                }
            }
            updating = true
            try {
                fill(targetDatabaseCombo, listing?.databases.orEmpty(), listing?.database)
                fill(targetSchemaCombo, listing?.schemas.orEmpty(), null)
                val targetSchema = SyncProfiles.pick(profile.target.schema, listing?.schemas.orEmpty(), MissingKind.TARGET_SCHEMA, missing)
                targetSchemaCombo.selectedItem = targetSchema
            } finally {
                updating = false
            }
            showTargetEnvironment()
        }
        insertBox.isSelected = Operation.INSERT in profile.operations
        updateBox.isSelected = Operation.UPDATE in profile.operations
        deleteBox.isSelected = Operation.DELETE in profile.operations
        missingText.text = if (missing.isEmpty()) "" else RowcraneBundle.message(
            "dialog.sync.profile.missing",
            missing.joinToString(", ") { RowcraneBundle.message("dialog.sync.profile.missing.${it.kind.name.lowercase()}", it.name) },
        )
        updateButtons()
    }

    private fun currentProfile(name: String): SyncProfile {
        val target = (targetCombo.selectedItem as TargetItem).dataSource
        return SyncProfile(
            name.trim(), engine,
            ProfileEndpoint(sourceDataSource.uniqueId, sourceDatabase(), sourceSchemaCombo.selectedItem as String),
            ProfileEndpoint(target.uniqueId, targetDatabase(), targetSchemaCombo.selectedItem as String),
            operations(),
            tableModel.checkedRows().associate { it.def.name to TableChoice(it.key(), it.excludedSet(), it.keptSet()) },
        )
    }

    private fun saveProfile() {
        table.cellEditor?.stopCellEditing()
        if (!SyncWizard.canAdvance(SyncStep.OPTIONS, blockedAll(), choiceError() != null)) {
            Messages.showWarningDialog(
                contentPanel, RowcraneBundle.message("dialog.sync.profile.incomplete"), RowcraneBundle.message("dialog.sync.profile.save.title"),
            )
            return
        }
        val validator = object : InputValidatorEx {
            override fun getErrorText(inputString: String): String? = when (SyncProfiles.nameProblem(inputString)) {
                NameProblem.BLANK -> RowcraneBundle.message("dialog.sync.profile.name.blank")
                NameProblem.TOO_LONG -> RowcraneBundle.message("dialog.sync.profile.name.too.long", SyncProfiles.MAX_NAME)
                null -> null
            }
        }
        val initial = (profileCombo.selectedItem as? SyncProfile)?.name.orEmpty()
        val name = Messages.showInputDialog(
            contentPanel, RowcraneBundle.message("dialog.sync.profile.save.prompt"), RowcraneBundle.message("dialog.sync.profile.save.title"),
            null, initial, validator,
        ) ?: return
        val replaced = SyncProfiles.replaces(name, store.all().map { it.name })
        if (replaced != null && Messages.showYesNoDialog(
                contentPanel, RowcraneBundle.message("dialog.sync.profile.replace.confirm", replaced),
                RowcraneBundle.message("dialog.sync.profile.save.title"), null,
            ) != Messages.YES
        ) {
            return
        }
        val profile = currentProfile(name)
        store.save(profile)
        fillProfiles(profile.name)
        // RowcraneNotifier escapes the text: escaping the name here too showed "-->" as "--&gt;".
        RowcraneNotifier.info(project, RowcraneBundle.message("notification.sync.profile.saved", profile.name))
    }

    private fun deleteProfile() {
        val profile = profileCombo.selectedItem as? SyncProfile ?: return
        if (Messages.showYesNoDialog(
                contentPanel, RowcraneBundle.message("dialog.sync.profile.delete.confirm", profile.name),
                RowcraneBundle.message("dialog.sync.profile.delete"), null,
            ) != Messages.YES
        ) {
            return
        }
        store.delete(profile.name)
        missingText.text = ""
        fillProfiles(null)
    }

    private fun operations(): Set<Operation> = buildSet {
        if (insertBox.isSelected) add(Operation.INSERT)
        if (updateBox.isSelected) add(Operation.UPDATE)
        if (deleteBox.isSelected) add(Operation.DELETE)
    }

    private fun sourceDatabase(): String? = if (engine == Engine.MYSQL) null else sourceDatabaseCombo.selectedItem as? String

    private fun targetDatabase(): String? = if (engine == Engine.MYSQL) null else targetDatabaseCombo.selectedItem as? String

    /** Call only after the dialog closed with OK. */
    fun result(): SyncDialogResult {
        val checked = tableModel.checkedRows()
        return SyncDialogResult(
            sourceDatabase = sourceDatabase(),
            sourceSchema = sourceSchemaCombo.selectedItem as String,
            sourceDefs = checked.map { it.def },
            targetDataSource = (targetCombo.selectedItem as TargetItem).dataSource,
            targetDatabase = targetDatabase(),
            targetSchema = targetSchemaCombo.selectedItem as String,
            operations = operations(),
            choices = checked.associate { it.def.name to TableChoice(it.key(), it.excludedSet(), it.keptSet()) },
        )
    }

    // ---- renderers and table ----

    /** Renders a name from the database: HTML is disabled before the text is set. */
    private class NameRenderer : SimpleListCellRenderer<String>() {
        override fun customize(list: JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
            putClientProperty("html.disable", true)
            text = value.orEmpty()
        }
    }

    private class ProfileRenderer : SimpleListCellRenderer<Any>() {
        override fun customize(list: JList<out Any>, value: Any?, index: Int, selected: Boolean, hasFocus: Boolean) {
            putClientProperty("html.disable", true)
            text = (value as? SyncProfile)?.name ?: RowcraneBundle.message("dialog.sync.profile.none")
        }
    }

    private class TargetRenderer : SimpleListCellRenderer<TargetItem>() {
        override fun customize(list: JList<out TargetItem>, value: TargetItem?, index: Int, selected: Boolean, hasFocus: Boolean) {
            putClientProperty("html.disable", true)
            val name = value?.dataSource?.name.orEmpty()
            text = if (value?.readOnly == true) RowcraneBundle.message("dialog.sync.target.read.only", name) else name
        }
    }

    /** One row of the table: a source table, whether it is checked and what the user chose for it. */
    private class ChoiceRow(val def: TableDef, var checked: Boolean) {
        val keys: List<List<String>> = SyncChoices.matchKeys(def)
        private val initial = if (keys.isEmpty()) null else SyncChoices.defaultChoice(def)
        var keyIndex = if (initial == null) -1 else keys.indexOf(initial.key)
        var excluded: String = initial?.excluded?.joinToString(", ").orEmpty()
        var kept: String = ""

        fun key(): List<String> = keys[keyIndex]
        fun excludedSet(): Set<String> = SyncChoices.parseColumns(excluded)
        fun keptSet(): Set<String> = SyncChoices.parseColumns(kept)
        fun keyLabel(index: Int = keyIndex): String = if (index < 0) "" else keys[index].joinToString(", ")
        fun editable(): Boolean = checked && keys.isNotEmpty()
    }

    private class TablesModel : AbstractTableModel() {
        var rows: List<ChoiceRow> = emptyList()
            private set
        private val names = listOf(
            RowcraneBundle.message("dialog.sync.column.include"),
            RowcraneBundle.message("dialog.sync.column.table"),
            RowcraneBundle.message("dialog.sync.column.key"),
            RowcraneBundle.message("dialog.sync.column.excluded"),
            RowcraneBundle.message("dialog.sync.column.keep"),
        )

        fun defs(): List<TableDef> = rows.map { it.def }
        fun checkedRows(): List<ChoiceRow> = rows.filter { it.checked }

        fun load(defs: List<TableDef>, checked: Set<String>) {
            rows = defs.map { ChoiceRow(it, it.name in checked) }
            fireTableDataChanged()
        }

        fun setChecked(names: Set<String>, checked: Boolean) {
            rows.forEach { if (it.def.name in names) it.checked = checked }
            fireTableDataChanged()
        }

        /** Checks exactly the tables of [choices] and gives each its saved key and columns. */
        fun applyChoices(choices: Map<String, TableChoice>) {
            for (row in rows) {
                val choice = choices[row.def.name]
                row.checked = choice != null
                if (choice != null) {
                    row.keyIndex = row.keys.indexOf(choice.key)
                    row.excluded = choice.excluded.joinToString(", ")
                    row.kept = choice.keepTarget.joinToString(", ")
                }
            }
            fireTableDataChanged()
        }

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = names.size
        override fun getColumnName(column: Int): String = names[column]
        override fun getColumnClass(column: Int): Class<*> = if (column == 0) Boolean::class.javaObjectType else String::class.java
        override fun isCellEditable(row: Int, column: Int): Boolean = column == 0 || rows[row].editable()

        override fun getValueAt(row: Int, column: Int): Any = when (column) {
            0 -> rows[row].checked
            1 -> rows[row].def.name
            2 -> rows[row].keyLabel()
            3 -> rows[row].excluded
            else -> rows[row].kept
        }

        override fun setValueAt(value: Any?, row: Int, column: Int) {
            val choice = rows[row]
            if (column == 0) {
                choice.checked = value == true
                fireTableRowsUpdated(row, row)
                return
            }
            val text = value?.toString().orEmpty()
            when (column) {
                2 -> choice.keys.indices.firstOrNull { choice.keyLabel(it) == text }?.let { choice.keyIndex = it }
                3 -> choice.excluded = text
                4 -> choice.kept = text
            }
            fireTableCellUpdated(row, column)
        }
    }

    private class KeyTable(private val tableModel: TablesModel) : JBTable(tableModel) {
        init {
            // Table and column names come from the database: never let Swing read them as HTML.
            for (type in listOf(Any::class.java, String::class.java)) {
                (getDefaultRenderer(type) as? JComponent)?.putClientProperty("html.disable", true)
            }
        }

        override fun getCellEditor(row: Int, column: Int): TableCellEditor {
            if (convertColumnIndexToModel(column) != 2) return super.getCellEditor(row, column)
            val choice = tableModel.rows[convertRowIndexToModel(row)]
            val combo = ComboBox(DefaultComboBoxModel(choice.keys.indices.map { choice.keyLabel(it) }.toTypedArray()))
            combo.renderer = NameRenderer()
            return DefaultCellEditor(combo)
        }
    }
}
