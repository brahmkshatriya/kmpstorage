package dev.brahmkshatriya.kmpstorage.db

private val VALID_IDENTIFIER = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

/** Column value type supported consistently by OS SQLite and browser IndexedDB backends. */
public enum class KmpDbColumnType {
    Text,
    Integer,
    Real,
    Boolean,
    Blob,
}

/** Definition of a single table column. */
public data class KmpDbColumn(
    public val name: String,
    public val type: KmpDbColumnType,
    public val nullable: Boolean = false,
)

/** Definition of a secondary (or unique) index on one or more columns. */
public data class KmpDbIndex(
    public val name: String,
    public val columns: List<String>,
    public val unique: Boolean = false,
)

/** Schema for a single structured table / object store. */
public data class KmpDbTableSchema(
    public val name: String,
    public val columns: List<KmpDbColumn>,
    public val primaryKey: List<String>,
    public val autoIncrement: Boolean = false,
    public val indexes: List<KmpDbIndex> = emptyList(),
) {
    internal val columnsByName: Map<String, KmpDbColumn> = columns.associateBy { it.name }

    internal fun requireColumn(columnName: String): KmpDbColumn =
        columnsByName[columnName]
            ?: throw IllegalArgumentException("Unknown column '$columnName' in table '$name'")
}

/** Collection of tables managed by a [KmpDatabase]. */
public data class KmpDbSchema(
    public val tables: List<KmpDbTableSchema>,
) {
    internal val tablesByName: Map<String, KmpDbTableSchema> = tables.associateBy { it.name }

    internal fun requireTable(tableName: String): KmpDbTableSchema =
        tablesByName[tableName]
            ?: throw IllegalArgumentException("Unknown table '$tableName'")
}

/** Policy applied when opening a database whose stored version is newer than [KmpDbConfig.version]. */
public enum class KmpDbDowngradePolicy {
    Throw,
    DestructiveRecreate,
}

/** Configuration for opening a [KmpDatabase]. */
public data class KmpDbConfig(
    public val version: Int = 1,
    public val schema: KmpDbSchema,
    public val downgradePolicy: KmpDbDowngradePolicy = KmpDbDowngradePolicy.Throw,
    public val busyTimeoutMs: Long = 5_000L,
    public val onMigrate: (suspend KmpDbWriteSession.(oldVersion: Int, newVersion: Int) -> Unit)? = null,
) {
    init {
        require(version >= 1) { "Database version must be >= 1, got $version" }
        require(busyTimeoutMs >= 0L) { "busyTimeoutMs must be >= 0, got $busyTimeoutMs" }
    }
}

/** Builder for defining a single [KmpDbTableSchema]. */
public class KmpDbTableBuilder internal constructor(
    private val tableName: String,
) {
    private val columns = mutableListOf<KmpDbColumn>()
    private val seenColumns = mutableSetOf<String>()
    private val primaryKeyCols = mutableListOf<String>()
    private var autoIncrement: Boolean = false
    private val indexes = mutableListOf<KmpDbIndex>()
    private val seenIndexes = mutableSetOf<String>()

    /** Defines a single auto-incrementing 64-bit integer primary key column. */
    public fun autoIncrementId(name: String = "id") {
        addColumn(name, KmpDbColumnType.Integer, nullable = false)
        primaryKeyCols.clear()
        primaryKeyCols.add(name)
        autoIncrement = true
    }

    public fun text(name: String, nullable: Boolean = false) {
        addColumn(name, KmpDbColumnType.Text, nullable)
    }

    public fun integer(name: String, nullable: Boolean = false) {
        addColumn(name, KmpDbColumnType.Integer, nullable)
    }

    public fun real(name: String, nullable: Boolean = false) {
        addColumn(name, KmpDbColumnType.Real, nullable)
    }

    public fun boolean(name: String, nullable: Boolean = false) {
        addColumn(name, KmpDbColumnType.Boolean, nullable)
    }

    public fun blob(name: String, nullable: Boolean = false) {
        addColumn(name, KmpDbColumnType.Blob, nullable)
    }

    /** Declares the primary key columns (single or composite). */
    public fun primaryKey(vararg columns: String) {
        require(columns.isNotEmpty()) { "Primary key must declare at least one column for '$tableName'" }
        require(!autoIncrement) { "Cannot call primaryKey(...) after autoIncrementId(...) on '$tableName'" }
        primaryKeyCols.clear()
        primaryKeyCols.addAll(columns)
    }

    /** Declares a non-unique secondary index over [columns]. */
    public fun index(name: String, vararg columns: String) {
        addIndex(name, columns.toList(), unique = false)
    }

    /** Declares a unique secondary index over [columns]. */
    public fun uniqueIndex(name: String, vararg columns: String) {
        addIndex(name, columns.toList(), unique = true)
    }

    private fun addColumn(name: String, type: KmpDbColumnType, nullable: Boolean) {
        validateIdentifier(name, "column")
        require(seenColumns.add(name)) { "Duplicate column '$name' in table '$tableName'" }
        columns.add(KmpDbColumn(name, type, nullable))
    }

    private fun addIndex(name: String, cols: List<String>, unique: Boolean) {
        validateIdentifier(name, "index")
        require(cols.isNotEmpty()) { "Index '$name' on '$tableName' must specify at least one column" }
        require(seenIndexes.add(name)) { "Duplicate index '$name' in table '$tableName'" }
        indexes.add(KmpDbIndex(name, cols, unique))
    }

    internal fun build(): KmpDbTableSchema {
        require(columns.isNotEmpty()) { "Table '$tableName' must declare at least one column" }
        require(primaryKeyCols.isNotEmpty()) { "Table '$tableName' must declare a primaryKey or autoIncrementId" }
        val colMap = columns.associateBy { it.name }
        for (pk in primaryKeyCols) {
            val col = colMap[pk]
                ?: throw IllegalArgumentException("Primary key column '$pk' not found in table '$tableName'")
            require(!col.nullable) { "Primary key column '$pk' in table '$tableName' must be non-nullable" }
            require(col.type != KmpDbColumnType.Blob) {
                "Primary key column '$pk' in table '$tableName' cannot be Blob"
            }
        }
        if (autoIncrement) {
            require(primaryKeyCols.size == 1 && colMap[primaryKeyCols[0]]?.type == KmpDbColumnType.Integer) {
                "autoIncrementId on '$tableName' requires a single Integer primary key"
            }
        }
        for (idx in indexes) {
            for (c in idx.columns) {
                require(c in colMap) { "Index '${idx.name}' references unknown column '$c' in '$tableName'" }
            }
        }
        return KmpDbTableSchema(
            name = tableName,
            columns = columns.toList(),
            primaryKey = primaryKeyCols.toList(),
            autoIncrement = autoIncrement,
            indexes = indexes.toList(),
        )
    }
}

/** Builder for constructing a [KmpDbConfig]. */
public class KmpDbConfigBuilder {
    public var version: Int = 1
    public var downgradePolicy: KmpDbDowngradePolicy = KmpDbDowngradePolicy.Throw
    public var busyTimeoutMs: Long = 5_000L

    private val tables = mutableListOf<KmpDbTableSchema>()
    private val seenTables = mutableSetOf<String>()
    private var migrateBlock: (suspend KmpDbWriteSession.(Int, Int) -> Unit)? = null

    /** Declares a table in the database schema. */
    public fun table(name: String, build: KmpDbTableBuilder.() -> Unit) {
        validateIdentifier(name, "table")
        require(seenTables.add(name)) { "Duplicate table '$name' in database schema" }
        tables.add(KmpDbTableBuilder(name).apply(build).build())
    }

    /** Registers an optional data migration callback run when upgrading `oldVersion -> newVersion`. */
    public fun onMigrate(block: suspend KmpDbWriteSession.(oldVersion: Int, newVersion: Int) -> Unit) {
        migrateBlock = block
    }

    public fun build(): KmpDbConfig = KmpDbConfig(
        version = version,
        schema = KmpDbSchema(tables.toList()),
        downgradePolicy = downgradePolicy,
        busyTimeoutMs = busyTimeoutMs,
        onMigrate = migrateBlock,
    )
}

internal fun validateIdentifier(name: String, kind: String) {
    require(VALID_IDENTIFIER.matches(name)) {
        "Invalid $kind identifier '$name': must match [A-Za-z_][A-Za-z0-9_]*"
    }
}
