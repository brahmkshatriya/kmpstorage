package dev.brahmkshatriya.kmpstorage.db

import dev.brahmkshatriya.kmpstorage.InMemoryKmpStorage
import dev.brahmkshatriya.kmpstorage.KmpStorage
import dev.brahmkshatriya.kmpstorage.KmpStorageArea
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

/** Read-only query session for a [KmpDatabase]. */
public interface KmpDbReadSession {
    /** Direct primary-key lookup (single or composite key in schema primaryKey order). */
    public suspend fun get(table: String, vararg keyValues: Any): KmpDbRow?

    /** Queries matching rows from [table] with optional filter, ordering, limit, and offset. */
    public suspend fun query(
        table: String,
        build: KmpDbQueryBuilder.() -> Unit = {},
    ): List<KmpDbRow>

    /** Queries the first matching row from [table], or `null` if none match. */
    public suspend fun queryFirstOrNull(
        table: String,
        build: KmpDbQueryBuilder.() -> Unit = {},
    ): KmpDbRow? = query(table) {
        build()
        limit(1)
    }.firstOrNull()

    /** Counts rows in [table] matching [where] (or all rows when `where == null`). */
    public suspend fun count(
        table: String,
        where: (KmpDbFilterBuilder.() -> Unit)? = null,
    ): Long

    /** Sums an integer [column] across rows in [table] matching [where] (returns `0L` if empty). */
    public suspend fun sumLong(
        table: String,
        column: String,
        where: (KmpDbFilterBuilder.() -> Unit)? = null,
    ): Long

    /** Sums a real/numeric [column] across rows in [table] matching [where] (returns `0.0` if empty). */
    public suspend fun sumDouble(
        table: String,
        column: String,
        where: (KmpDbFilterBuilder.() -> Unit)? = null,
    ): Double
}

/**
 * Atomic read/write session for a [KmpDatabase].
 *
 * All mutations inside [KmpDatabase.write] commit atomically or roll back together on exception or
 * cancellation. Reactive observers fire only after the enclosing transaction commits.
 */
public interface KmpDbWriteSession : KmpDbReadSession {
    /**
     * Inserts a new row into [table]. For auto-increment tables, omit the ID column to generate a
     * new monotonically increasing ID, which is returned by this method.
     */
    public suspend fun insert(
        table: String,
        values: KmpDbValuesBuilder.() -> Unit,
    ): Long

    /** Upserts a full row into [table] by primary key. */
    public suspend fun put(
        table: String,
        values: KmpDbValuesBuilder.() -> Unit,
    )

    /** Batch-upserts every element of [items] into [table]. */
    public suspend fun <T> putAll(
        table: String,
        items: Iterable<T>,
        values: KmpDbValuesBuilder.(T) -> Unit,
    ) {
        for (item in items) {
            put(table) { values(item) }
        }
    }

    /** Partially updates columns specified in [values] for rows matching [where]. Returns updated count. */
    public suspend fun update(
        table: String,
        where: KmpDbFilterBuilder.() -> Unit,
        values: KmpDbValuesBuilder.() -> Unit,
    ): Long

    /** Partially updates columns specified in [values] for the row with [keyValues]. Returns `true` if updated. */
    public suspend fun updateByKey(
        table: String,
        vararg keyValues: Any,
        values: KmpDbValuesBuilder.() -> Unit,
    ): Boolean

    /** Deletes the row with primary key [keyValues]. Returns `true` if a row was removed. */
    public suspend fun deleteByKey(
        table: String,
        vararg keyValues: Any,
    ): Boolean

    /** Deletes all rows matching [where]. Returns the number of deleted rows. */
    public suspend fun deleteWhere(
        table: String,
        where: KmpDbFilterBuilder.() -> Unit,
    ): Long

    /** Deletes every row from [table]. Returns the number of deleted rows. */
    public suspend fun clear(table: String): Long

    /** Registers [action] to run once the enclosing write transaction commits. */
    public fun afterCommit(action: suspend () -> Unit)

    /** Registers [action] to run if the enclosing write transaction rolls back. */
    public fun afterRollback(action: suspend () -> Unit)

    /** Explicitly flags [tables] as changed so reactive observers re-emit on commit. */
    public fun markTableChanged(vararg tables: String)
}

/**
 * Zero-bundle, coroutine-safe structured database backed by the platform's native database engine:
 * - Android: built-in `android.database.sqlite.SQLiteDatabase`
 * - Apple (iOS/macOS): OS `libsqlite3`
 * - Linux / Windows / JVM: OS `libsqlite3` / `winsqlite3.dll`
 * - Web (JS / WasmJS): browser `IndexedDB`
 */
public interface KmpDatabase : KmpDbReadSession {
    public val name: String
    public val schema: KmpDbSchema
    public val isClosed: Boolean

    /** Executes a consistent read block. */
    public suspend fun <T> read(block: suspend KmpDbReadSession.() -> T): T

    /** Executes an atomic read/write transaction across one or more tables. */
    public suspend fun <T> write(block: suspend KmpDbWriteSession.() -> T): T

    public suspend fun insert(
        table: String,
        values: KmpDbValuesBuilder.() -> Unit,
    ): Long = write { insert(table, values) }

    public suspend fun put(
        table: String,
        values: KmpDbValuesBuilder.() -> Unit,
    ): Unit = write { put(table, values) }

    public suspend fun <T> putAll(
        table: String,
        items: Iterable<T>,
        values: KmpDbValuesBuilder.(T) -> Unit,
    ): Unit = write { putAll(table, items, values) }

    public suspend fun update(
        table: String,
        where: KmpDbFilterBuilder.() -> Unit,
        values: KmpDbValuesBuilder.() -> Unit,
    ): Long = write { update(table, where, values) }

    public suspend fun updateByKey(
        table: String,
        vararg keyValues: Any,
        values: KmpDbValuesBuilder.() -> Unit,
    ): Boolean = write { updateByKey(table, *keyValues, values = values) }

    public suspend fun deleteByKey(
        table: String,
        vararg keyValues: Any,
    ): Boolean = write { deleteByKey(table, *keyValues) }

    public suspend fun deleteWhere(
        table: String,
        where: KmpDbFilterBuilder.() -> Unit,
    ): Long = write { deleteWhere(table, where) }

    public suspend fun clear(table: String): Long = write { clear(table) }

    /** Emits committed table change sets intersecting [tables] (empty set observes all tables). */
    public fun observeTables(tables: Set<String> = emptySet()): Flow<Set<String>>

    /** Emits committed table change sets intersecting [tables]. */
    public fun observeTables(vararg tables: String): Flow<Set<String>> =
        observeTables(tables.toSet())

    /** Runs [query] immediately and again whenever any table in [tables] commits a change. */
    public fun <T> observe(
        tables: Set<String>,
        query: suspend KmpDbReadSession.() -> T,
    ): Flow<T>

    /** Runs [query] immediately and again whenever any table in [tables] commits a change. */
    public fun <T> observe(
        vararg tables: String,
        query: suspend KmpDbReadSession.() -> T,
    ): Flow<T> = observe(tables.toSet(), query)

    /** Reactive query [Flow] watching [table] with [distinctUntilChanged]. */
    public fun observeQuery(
        table: String,
        build: KmpDbQueryBuilder.() -> Unit = {},
    ): Flow<List<KmpDbRow>> = observe(setOf(table)) { query(table, build) }.distinctUntilChanged()

    /** Reactive row count [Flow] watching [table] with [distinctUntilChanged]. */
    public fun observeCount(
        table: String,
        where: (KmpDbFilterBuilder.() -> Unit)? = null,
    ): Flow<Long> = observe(setOf(table)) { count(table, where) }.distinctUntilChanged()

    /** Reclaims unused storage space where supported (`VACUUM` on SQLite, no-op on IndexedDB). */
    public suspend fun compact()

    /** Closes underlying connections/resources. Safe to invoke multiple times. */
    public suspend fun close()
}

/** Executes [block] with this database and guarantees [KmpDatabase.close] runs afterward. */
public suspend inline fun <T> KmpDatabase.use(block: (KmpDatabase) -> T): T {
    try {
        return block(this)
    } finally {
        withContext(NonCancellable) {
            close()
        }
    }
}

/**
 * Opens a zero-bundle [KmpDatabase] named [name] under this [KmpStorage]'s [area].
 *
 * When called on an [InMemoryKmpStorage], opens a pure in-memory database automatically so unit
 * tests work identically across all platforms without touching disk or browser storage.
 */
public suspend fun KmpStorage.openDatabase(
    name: String,
    area: KmpStorageArea = KmpStorageArea.Persistent,
    config: KmpDbConfig,
): KmpDatabase {
    val cleanName = sanitizeDbName(name)
    if (this is InMemoryKmpStorage || dirs.dirFor(area).startsWith("mem://")) {
        return openInMemoryDatabase(cleanName, config)
    }
    return openPlatformDatabase(this, area, cleanName, config)
}

/** Opens a zero-bundle [KmpDatabase] using the schema/config builder DSL. */
public suspend fun KmpStorage.openDatabase(
    name: String,
    area: KmpStorageArea = KmpStorageArea.Persistent,
    configure: KmpDbConfigBuilder.() -> Unit,
): KmpDatabase = openDatabase(name, area, KmpDbConfigBuilder().apply(configure).build())

/** Opens a standalone in-memory [KmpDatabase] (useful for tests or ephemeral caches). */
public suspend fun openInMemoryDatabase(
    name: String = "memory",
    config: KmpDbConfig,
): KmpDatabase = InMemoryKmpDatabase.open(name, config)

/** Opens a standalone in-memory [KmpDatabase] using the builder DSL. */
public suspend fun openInMemoryDatabase(
    name: String = "memory",
    configure: KmpDbConfigBuilder.() -> Unit,
): KmpDatabase = openInMemoryDatabase(name, KmpDbConfigBuilder().apply(configure).build())

/** Deletes the underlying database files or IndexedDB database previously created via [openDatabase]. */
public suspend fun KmpStorage.deleteDatabase(
    name: String,
    area: KmpStorageArea = KmpStorageArea.Persistent,
): Boolean {
    val cleanName = sanitizeDbName(name)
    if (this is InMemoryKmpStorage || dirs.dirFor(area).startsWith("mem://")) {
        return false
    }
    return deletePlatformDatabase(this, area, cleanName)
}

internal fun sanitizeDbName(rawName: String): String {
    val trimmed = rawName.trim()
    require(trimmed.isNotEmpty()) { "Database name must not be blank" }
    require('\u0000' !in trimmed) { "Database name must not contain NUL bytes" }
    require('/' !in trimmed && '\\' !in trimmed) { "Database name must not contain path separators: '$rawName'" }
    require(trimmed != "." && trimmed != "..") { "Database name must not be '.' or '..'" }
    return trimmed
}

internal expect suspend fun openPlatformDatabase(
    storage: KmpStorage,
    area: KmpStorageArea,
    name: String,
    config: KmpDbConfig,
): KmpDatabase

internal expect suspend fun deletePlatformDatabase(
    storage: KmpStorage,
    area: KmpStorageArea,
    name: String,
): Boolean
