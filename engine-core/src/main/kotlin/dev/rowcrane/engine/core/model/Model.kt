package dev.rowcrane.engine.core.model

/**
 * Structure of a database as read from the catalog. All lists are in catalog order.
 */
public data class SchemaModel(
    public val schemas: List<SchemaDef>,
)

public data class SchemaDef(
    public val name: String,
    public val owner: String?,
    public val comment: String?,
    public val tables: List<TableDef>,
    public val views: List<ViewDef>,
    public val sequences: List<SequenceDef>,
) {
    init {
        require(name.isNotBlank()) { "Schema name must not be blank" }
    }
}

/**
 * @property unsupported descriptions of catalog features found on the table that the model does not represent.
 * @property engine MySQL storage engine (`InnoDB`); null for PostgreSQL.
 * @property charset MySQL table default character set; null for PostgreSQL.
 * @property collation MySQL table default collation; null for PostgreSQL.
 * @property options MySQL `TABLES.CREATE_OPTIONS` without `partitioned`; null when empty and for PostgreSQL.
 */
public data class TableDef(
    public val schema: String,
    public val name: String,
    public val owner: String?,
    public val comment: String?,
    public val unlogged: Boolean,
    public val columns: List<ColumnDef>,
    public val primaryKey: KeyConstraint?,
    public val uniques: List<KeyConstraint>,
    public val checks: List<CheckConstraint>,
    public val foreignKeys: List<ForeignKey>,
    public val indexes: List<IndexDef>,
    public val unsupported: List<String>,
    public val engine: String? = null,
    public val charset: String? = null,
    public val collation: String? = null,
    public val options: String? = null,
) {
    init {
        require(schema.isNotBlank()) { "Table schema must not be blank" }
        require(name.isNotBlank()) { "Table name must not be blank" }
    }
}

/**
 * @property collation PostgreSQL: null when it is the type's default collation. MySQL: the column collation as the
 *   server reports it for a string column; null for a non-string column.
 * @property charset MySQL column character set as the server reports it for a string column; null for a non-string column and for PostgreSQL.
 * @property autoIncrement MySQL `AUTO_INCREMENT` column.
 * @property onUpdate MySQL `ON UPDATE` expression (`CURRENT_TIMESTAMP`); null when none.
 * @property invisible MySQL 8.0.23+ `INVISIBLE` column.
 */
public data class ColumnDef(
    public val name: String,
    public val type: String,
    public val notNull: Boolean,
    public val default: String?,
    public val identity: Identity?,
    public val generated: Generated?,
    public val collation: String?,
    public val comment: String?,
    public val charset: String? = null,
    public val autoIncrement: Boolean = false,
    public val onUpdate: String? = null,
    public val invisible: Boolean = false,
) {
    init {
        require(name.isNotBlank()) { "Column name must not be blank" }
    }
}

public data class Identity(
    public val always: Boolean,
    public val sequence: SequenceOptions,
)

public data class Generated(
    public val expression: String,
    public val stored: Boolean,
)

public data class SequenceOptions(
    public val type: String,
    public val start: Long,
    public val increment: Long,
    public val min: Long,
    public val max: Long,
    public val cache: Long,
    public val cycle: Boolean,
)

/**
 * @property index MySQL: the full index of a key that a column list cannot describe (a prefix length, a `DESC`
 * part, a method other than `BTREE`, a comment); null otherwise and for PostgreSQL. [columns] always lists the key
 * columns in order.
 */
public data class KeyConstraint(
    public val name: String,
    public val columns: List<String>,
    public val deferrable: Boolean,
    public val initiallyDeferred: Boolean,
    public val index: IndexDef? = null,
) {
    init {
        require(name.isNotBlank()) { "Key constraint name must not be blank" }
    }
}

/**
 * @property expression the text inside `CHECK (...)`.
 * @property enforced MySQL 8.0.16+: false for `NOT ENFORCED`; always true for PostgreSQL in this model.
 */
public data class CheckConstraint(
    public val name: String,
    public val expression: String,
    public val enforced: Boolean = true,
) {
    init {
        require(name.isNotBlank()) { "Check constraint name must not be blank" }
    }
}

/**
 * @property onUpdate referential action as SQL words.
 * @property onDelete referential action as SQL words.
 */
public data class ForeignKey(
    public val name: String,
    public val columns: List<String>,
    public val refSchema: String,
    public val refTable: String,
    public val refColumns: List<String>,
    public val onUpdate: String = "NO ACTION",
    public val onDelete: String = "NO ACTION",
    public val deferrable: Boolean,
    public val initiallyDeferred: Boolean,
) {
    init {
        require(name.isNotBlank()) { "Foreign key name must not be blank" }
        require(refSchema.isNotBlank()) { "Foreign key referenced schema must not be blank" }
        require(refTable.isNotBlank()) { "Foreign key referenced table must not be blank" }
    }
}

/**
 * @property definition the full `CREATE INDEX` text; may be empty when [parts] is not empty.
 * @property unique MySQL unique index.
 * @property kind MySQL index kind other than a plain one (`FULLTEXT`, `SPATIAL`); null for a plain index.
 * @property method MySQL index method (`BTREE`, `HASH`); null for a `FULLTEXT` or `SPATIAL` index ([kind] carries it)
 *   and for PostgreSQL.
 * @property parts MySQL key parts in order.
 * @property visible MySQL 8.0 index visibility; false renders `INVISIBLE`.
 * @property comment MySQL index comment; null when none.
 */
public data class IndexDef(
    public val name: String,
    public val definition: String,
    public val unique: Boolean = false,
    public val kind: String? = null,
    public val method: String? = null,
    public val parts: List<IndexPart> = emptyList(),
    public val visible: Boolean = true,
    public val comment: String? = null,
) {
    init {
        require(name.isNotBlank()) { "Index name must not be blank" }
        require(definition.isNotEmpty() || parts.isNotEmpty()) { "Index must have a definition or key parts" }
    }
}

/**
 * One MySQL index key part: a column or a functional expression.
 *
 * @property column the column name; null when the part is an expression.
 * @property expression the functional key part expression; null when the part is a column.
 * @property length MySQL prefix length; null when the whole value is indexed.
 * @property descending true for `DESC`.
 */
public data class IndexPart(
    public val column: String?,
    public val expression: String?,
    public val length: Int?,
    public val descending: Boolean,
) {
    init {
        require((column == null) != (expression == null)) { "Index part needs exactly one of column and expression" }
    }
}

public data class ColumnRef(
    public val schema: String,
    public val table: String,
    public val column: String,
) {
    init {
        require(schema.isNotBlank()) { "Column reference schema must not be blank" }
        require(table.isNotBlank()) { "Column reference table must not be blank" }
        require(column.isNotBlank()) { "Column reference column must not be blank" }
    }
}

public data class SequenceDef(
    public val schema: String,
    public val name: String,
    public val owner: String?,
    public val comment: String?,
    public val options: SequenceOptions,
    public val ownedBy: ColumnRef?,
) {
    init {
        require(schema.isNotBlank()) { "Sequence schema must not be blank" }
        require(name.isNotBlank()) { "Sequence name must not be blank" }
    }
}

/**
 * @property checkOption MySQL `WITH CHECK OPTION` (`CASCADED`, `LOCAL`); null when none.
 * @property security MySQL `SQL SECURITY` (`DEFINER`, `INVOKER`); null for PostgreSQL.
 */
public data class ViewDef(
    public val schema: String,
    public val name: String,
    public val owner: String?,
    public val comment: String?,
    public val query: String,
    public val checkOption: String? = null,
    public val security: String? = null,
) {
    init {
        require(schema.isNotBlank()) { "View schema must not be blank" }
        require(name.isNotBlank()) { "View name must not be blank" }
    }
}

/**
 * An installed database extension, as a dump needs it to recreate it.
 *
 * @property name the extension name (`pg_extension.extname`).
 * @property schema the schema the extension's objects are installed in.
 */
public data class ExtensionDef(
    public val name: String,
    public val schema: String,
) {
    init {
        require(name.isNotBlank()) { "Extension name must not be blank" }
        require(schema.isNotBlank()) { "Extension schema must not be blank" }
    }
}
