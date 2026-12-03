package dev.rowcrane.plugin.ddl

import com.intellij.database.Dbms
import com.intellij.database.model.ObjectKind
import com.intellij.database.model.basic.BasicElement
import com.intellij.database.psi.DbDataSource
import com.intellij.database.psi.DbPsiFacade
import com.intellij.lang.Language
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.PlainTextLanguage
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.sql.dialects.mysql.MysqlDialect
import com.intellij.sql.dialects.postgres.PgDialect
import com.intellij.testFramework.LightVirtualFile
import dev.rowcrane.engine.core.CoalescingRunner
import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.Target
import dev.rowcrane.engine.core.model.DdlObjectKind
import dev.rowcrane.engine.core.model.SchemaModel
import dev.rowcrane.engine.mysql.MysqlIntrospector
import dev.rowcrane.engine.mysql.MysqlObjectDdl
import dev.rowcrane.engine.postgres.PostgresIntrospector
import dev.rowcrane.engine.postgres.PostgresObjectDdl
import dev.rowcrane.plugin.RowcraneBundle
import dev.rowcrane.plugin.datagrip.DataGripSessionFactory
import dev.rowcrane.plugin.datasource.DataSourceResolver
import dev.rowcrane.plugin.datasource.TargetMapping
import java.awt.BorderLayout
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import javax.swing.JPanel

private const val COMMENT_PREFIX = "-- "
private const val READ_TIMEOUT_SECONDS = 30

/**
 * What to read and render for a selected PostgreSQL or MySQL table, view or sequence. [label] is the IDE name of the kind.
 */
private class DdlRequest(
    val target: Target,
    val schema: String,
    val kind: DdlObjectKind,
    val name: String,
    val label: String,
) {
    /** The IDE database kind of the target, used to pick the editor language. */
    val dbms: Dbms get() = if (target.engine == Engine.MYSQL) Dbms.MYSQL else Dbms.POSTGRES
}

/**
 * The structure read for [request], kept so that a style change renders again without reading the database.
 */
private class LoadedModel(val request: DdlRequest, val model: SchemaModel)

/**
 * Read-only viewer of the first element selected in the Database tool window, refreshed by [SelectionPoller].
 * A PostgreSQL or MySQL table, view or sequence shows its real DDL, read off the event dispatch thread;
 * anything else shows the element summary.
 */
internal class DdlPanel(private val project: Project, toolWindow: ToolWindow) : JPanel(BorderLayout()), Disposable {
    private var editor: Editor? = null
    private val styleState = project.service<DdlStyleState>()

    // Written and read on the event dispatch thread only; a result carrying an older value is discarded.
    private var generation = 0
    private var loaded: LoadedModel? = null

    // One read at a time: a selection change while a read runs replaces the read waiting behind it.
    private val reads = CoalescingRunner(Executor { ApplicationManager.getApplication().executeOnPooledThread(it) })

    private val poller = SelectionPoller(
        project,
        toolWindow,
        this,
        onChanged = ::showElement,
        onStats = { _, _, _ -> },
    )

    init {
        styleState.addListener(this) { render() }
    }

    private fun showElement(element: BasicElement?) {
        generation++
        loaded = null
        if (element == null) {
            releaseEditor()
            return
        }
        val dataSource = DbPsiFacade.getInstance(project).dataSources.firstOrNull { it.model.contains(element) }
        val request = requestOf(element, dataSource)
        if (request == null) {
            showSummary(element, dataSource)
            return
        }
        showText(element.name, request.dbms, comment(request, RowcraneBundle.message("ddl.loading", request.name)))
        val current = generation
        reads.submit {
            val result = try {
                LoadedModel(request, DataGripSessionFactory(project, READ_TIMEOUT_SECONDS).open(request.target).use {
                    val schemas = setOf(request.schema)
                    if (request.target.engine == Engine.MYSQL) MysqlIntrospector(it).introspect(schemas)
                    else PostgresIntrospector(it).introspect(schemas)
                })
            } catch (e: CancellationException) {
                return@submit
            } catch (e: Throwable) {
                e
            }
            ApplicationManager.getApplication().invokeLater {
                if (current != generation) return@invokeLater
                if (result is LoadedModel) {
                    loaded = result
                    render()
                } else {
                    val message = (result as Throwable).let { it.message ?: it.toString() }
                    showText(request.name, request.dbms, comment(request, RowcraneBundle.message("ddl.error.read", request.name, message)))
                }
            }
        }
    }

    /**
     * Null unless [element] is a table, view or sequence directly under a schema of a PostgreSQL or MySQL data source (for MySQL the schema node is the database).
     */
    private fun requestOf(element: BasicElement, dataSource: DbDataSource?): DdlRequest? {
        if (dataSource == null) return null
        val kind = when (element.kind) {
            ObjectKind.TABLE -> DdlObjectKind.TABLE
            ObjectKind.VIEW -> DdlObjectKind.VIEW
            ObjectKind.SEQUENCE -> DdlObjectKind.SEQUENCE
            else -> return null
        }
        val schema = element.dasParent?.takeIf { it.kind == ObjectKind.SCHEMA }?.name ?: return null
        val resolved = DataSourceResolver.resolve(project, dataSource, DataSourceResolver.databaseOf(element)) ?: return null
        val target = TargetMapping.targetOf(resolved)?.takeIf { it.engine == Engine.POSTGRESQL || it.engine == Engine.MYSQL } ?: return null
        return DdlRequest(target, schema, kind, element.name, element.kind.name())
    }

    /** Shows the last model in the current style, without reading the database. */
    private fun render() {
        val current = loaded ?: return
        val request = current.request
        val text = if (request.target.engine == Engine.MYSQL) {
            MysqlObjectDdl.render(current.model, request.schema, request.kind, request.name, styleState.style)
        } else {
            PostgresObjectDdl.render(current.model, request.schema, request.kind, request.name, styleState.style)
        } ?: comment(request, RowcraneBundle.message("ddl.error.not.found", request.label, request.name))
        showText(request.name, request.dbms, text)
    }

    private fun comment(request: DdlRequest, text: String): String =
        if (request.target.engine == Engine.MYSQL) MysqlObjectDdl.comment(text) else PostgresObjectDdl.comment(text)

    private fun showSummary(element: BasicElement, dataSource: DbDataSource?) {
        val parent = element.dasParent
        val qualified = if (parent?.kind == ObjectKind.SCHEMA) "${parent.name}.${element.name}" else element.name
        val lines = buildList {
            add(RowcraneBundle.message("ddl.comment.element", element.kind.name(), qualified))
            if (dataSource != null) {
                add(RowcraneBundle.message("ddl.comment.datasource", dataSource.name, dataSource.dbms.name))
            }
            add(RowcraneBundle.message("ddl.comment.select"))
        }
        showText(element.name, dataSource?.dbms, lines.joinToString("\n") { COMMENT_PREFIX + it })
    }

    private fun showText(fileName: String, dbms: Dbms?, text: String) {
        releaseEditor()
        val file = LightVirtualFile(fileName, languageOf(dbms), text)
        val document = ReadAction.computeBlocking<Document?, RuntimeException> {
            FileDocumentManager.getInstance().getDocument(file)
        } ?: return
        val viewer = EditorFactory.getInstance().createEditor(document, project, file, true, EditorKind.MAIN_EDITOR)
        editor = viewer
        add(viewer.component, BorderLayout.CENTER)
        revalidate()
        repaint()
    }

    private fun languageOf(dbms: Dbms?): Language = when (dbms) {
        Dbms.POSTGRES -> PgDialect.INSTANCE
        Dbms.MYSQL, Dbms.MYSQL_AURORA -> MysqlDialect.INSTANCE
        else -> PlainTextLanguage.INSTANCE
    }

    private fun releaseEditor() {
        val current = editor ?: return
        editor = null
        remove(current.component)
        EditorFactory.getInstance().releaseEditor(current)
    }

    override fun dispose() {
        generation++
        poller.dispose()
        releaseEditor()
    }
}
