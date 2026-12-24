package dev.brahmkshatriya.kmpstorage.db

import dev.brahmkshatriya.kmpstorage.KmpStorage
import dev.brahmkshatriya.kmpstorage.KmpStorageArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

internal data class SysExecResult(
    val changes: Long,
    val lastInsertRowId: Long,
)

internal interface SysSqliteConn {
    val dispatcher: CoroutineDispatcher
    fun exec(sql: String)
    fun execute(sql: String, args: List<Any?>): SysExecResult
    fun query(sql: String, args: List<Any?>, columns: List<KmpDbColumn>): List<KmpDbRow>
    fun queryLong(sql: String, args: List<Any?>): Long?
    fun queryDouble(sql: String, args: List<Any?>): Double?
    fun queryStrings(sql: String, args: List<Any?>): List<String>
    fun beginTransaction()
    fun commitTransaction()
    fun rollbackTransaction()
    fun close()
}

internal expect fun sqliteIoDispatcher(): CoroutineDispatcher

internal expect fun openSysSqliteConnection(path: String, busyTimeoutMs: Long): SysSqliteConn

internal actual suspend fun openPlatformDatabase(
    storage: KmpStorage,
    area: KmpStorageArea,
    name: String,
    config: KmpDbConfig,
): KmpDatabase {
    val path = resolveSqliteFilePath(storage, area, name)
    return SqliteKmpDatabase.open(name = name, path = path, config = config)
}

internal actual suspend fun deletePlatformDatabase(
    storage: KmpStorage,
    area: KmpStorageArea,
    name: String,
): Boolean = withContext(sqliteIoDispatcher()) {
    val path = resolveSqliteFilePath(storage, area, name)
    var deleted = false
    for (suffix in listOf("", "-wal", "-shm", "-journal")) {
        val candidate = Path(path + suffix)
        if (SystemFileSystem.exists(candidate)) {
            SystemFileSystem.delete(candidate, mustExist = false)
            deleted = true
        }
    }
    deleted
}

internal fun resolveSqliteFilePath(storage: KmpStorage, area: KmpStorageArea, name: String): String {
    val base = storage.dirs.dirFor(area).trimEnd('/', '\\')
    val dir = "$base/db"
    SystemFileSystem.createDirectories(Path(dir), mustCreate = false)
    val fileName = if (name.lowercase().endsWith(".db") || name.lowercase().endsWith(".sqlite")) {
        name
    } else {
        "$name.db"
    }
    return "$dir/$fileName"
}

internal class SqliteKmpDatabase private constructor(
    override val name: String,
    override val schema: KmpDbSchema,
    private val conn: SysSqliteConn,
    private val dispatcher: CoroutineDispatcher,
) : KmpDatabase {
    private val mutex = Mutex()
    private val notifier = KmpDbTableNotifier()

    override var isClosed: Boolean = false
        private set

    override suspend fun get(table: String, vararg keyValues: Any): KmpDbRow? = read {
        get(table, *keyValues)
    }

    override suspend fun query(table: String, build: KmpDbQueryBuilder.() -> Unit): List<KmpDbRow> = read {
        query(table, build)
    }

    override suspend fun count(table: String, where: (KmpDbFilterBuilder.() -> Unit)?): Long = read {
        count(table, where)
    }

    override suspend fun sumLong(table: String, column: String, where: (KmpDbFilterBuilder.() -> Unit)?): Long = read {
        sumLong(table, column, where)
    }

    override suspend fun sumDouble(table: String, column: String, where: (KmpDbFilterBuilder.() -> Unit)?): Double = read {
        sumDouble(table, column, where)
    }

    override suspend fun <T> read(block: suspend KmpDbReadSession.() -> T): T = mutex.withLock {
        ensureOpen()
        ReadSession().block()
    }

    override suspend fun <T> write(block: suspend KmpDbWriteSession.() -> T): T {
        val commitCallbacks = mutableListOf<suspend () -> Unit>()
        val rollbackCallbacks = mutableListOf<suspend () -> Unit>()
        val changedTables = LinkedHashSet<String>()
        var committed = false

        val result = mutex.withLock {
            ensureOpen()
            withContext(dispatcher) { conn.beginTransaction() }
            val session = WriteSession(changedTables, commitCallbacks, rollbackCallbacks)
            try {
                val out = session.block()
                withContext(NonCancellable + dispatcher) { conn.commitTransaction() }
                committed = true
                out
            } catch (e: CancellationException) {
                withContext(NonCancellable + dispatcher) { safeRollback() }
                runCallbacks(rollbackCallbacks)
                throw e
            } catch (e: Throwable) {
                withContext(NonCancellable + dispatcher) { safeRollback() }
                runCallbacks(rollbackCallbacks)
                throw e
            }
        }

        if (committed) {
            notifier.notifyChanged(changedTables)
            for (cb in commitCallbacks) {
                cb()
            }
        }
        return result
    }

    override fun observeTables(tables: Set<String>): Flow<Set<String>> = notifier.observeTables(tables)

    override fun <T> observe(tables: Set<String>, query: suspend KmpDbReadSession.() -> T): Flow<T> =
        notifier.observe(tables) { read(query) }

    override suspend fun compact() {
        mutex.withLock {
            ensureOpen()
            withContext(dispatcher) { conn.exec("VACUUM") }
        }
    }

    override suspend fun close() {
        mutex.withLock {
            if (isClosed) return
            isClosed = true
            withContext(NonCancellable + dispatcher) {
                try {
                    conn.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun ensureOpen() {
        if (isClosed) throw KmpDbException("Database '$name' is closed")
    }

    private fun safeRollback() {
        try {
            conn.rollbackTransaction()
        } catch (_: Throwable) {
        }
    }

    private suspend fun runCallbacks(callbacks: List<suspend () -> Unit>) {
        for (cb in callbacks) {
            try {
                cb()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    private open inner class ReadSession : KmpDbReadSession {
        override suspend fun get(table: String, vararg keyValues: Any): KmpDbRow? {
            val tableSchema = schema.requireTable(table)
            val keys = normalizePrimaryKeyValues(tableSchema, keyValues)
            val colSql = tableSchema.columns.joinToString(", ") { quoteIdent(it.name) }
            val whereSql = tableSchema.primaryKey.joinToString(" AND ") { "${quoteIdent(it)} = ?" }
            val sql = "SELECT $colSql FROM ${quoteIdent(table)} WHERE $whereSql LIMIT 1"
            val rows = withContext(dispatcher) {
                conn.query(sql, keys.map(::toSqlArg), tableSchema.columns)
            }
            return rows.firstOrNull()
        }

        override suspend fun query(table: String, build: KmpDbQueryBuilder.() -> Unit): List<KmpDbRow> {
            val tableSchema = schema.requireTable(table)
            val q = KmpDbQueryBuilder().apply(build).build()
            validateQuery(tableSchema, q)
            val colSql = tableSchema.columns.joinToString(", ") { quoteIdent(it.name) }
            val args = mutableListOf<Any?>()
            val sb = StringBuilder("SELECT ").append(colSql).append(" FROM ").append(quoteIdent(table))
            if (q.filter != null) {
                sb.append(" WHERE ")
                appendPredicateSql(sb, args, q.filter)
            }
            if (q.orderBy.isNotEmpty()) {
                sb.append(" ORDER BY ")
                q.orderBy.forEachIndexed { idx, order ->
                    if (idx > 0) sb.append(", ")
                    sb.append(quoteIdent(order.column))
                    sb.append(if (order.order == KmpDbSortOrder.Asc) " ASC" else " DESC")
                }
            }
            if (q.limit != null) {
                sb.append(" LIMIT ?")
                args.add(q.limit.toLong())
                if (q.offset != null && q.offset > 0) {
                    sb.append(" OFFSET ?")
                    args.add(q.offset.toLong())
                }
            } else if (q.offset != null && q.offset > 0) {
                sb.append(" LIMIT -1 OFFSET ?")
                args.add(q.offset.toLong())
            }
            return withContext(dispatcher) {
                conn.query(sb.toString(), args, tableSchema.columns)
            }
        }

        override suspend fun count(table: String, where: (KmpDbFilterBuilder.() -> Unit)?): Long {
            val tableSchema = schema.requireTable(table)
            val filter = where?.let { KmpDbFilterBuilder().apply(it).build() }
            if (filter != null) validatePredicate(tableSchema, filter)
            val args = mutableListOf<Any?>()
            val sb = StringBuilder("SELECT COUNT(*) FROM ").append(quoteIdent(table))
            if (filter != null) {
                sb.append(" WHERE ")
                appendPredicateSql(sb, args, filter)
            }
            return withContext(dispatcher) { conn.queryLong(sb.toString(), args) ?: 0L }
        }

        override suspend fun sumLong(
            table: String,
            column: String,
            where: (KmpDbFilterBuilder.() -> Unit)?,
        ): Long {
            val tableSchema = schema.requireTable(table)
            tableSchema.requireColumn(column)
            val filter = where?.let { KmpDbFilterBuilder().apply(it).build() }
            if (filter != null) validatePredicate(tableSchema, filter)
            val args = mutableListOf<Any?>()
            val sb = StringBuilder("SELECT COALESCE(SUM(").append(quoteIdent(column))
                .append("), 0) FROM ").append(quoteIdent(table))
            if (filter != null) {
                sb.append(" WHERE ")
                appendPredicateSql(sb, args, filter)
            }
            return withContext(dispatcher) { conn.queryLong(sb.toString(), args) ?: 0L }
        }

        override suspend fun sumDouble(
            table: String,
            column: String,
            where: (KmpDbFilterBuilder.() -> Unit)?,
        ): Double {
            val tableSchema = schema.requireTable(table)
            tableSchema.requireColumn(column)
            val filter = where?.let { KmpDbFilterBuilder().apply(it).build() }
            if (filter != null) validatePredicate(tableSchema, filter)
            val args = mutableListOf<Any?>()
            val sb = StringBuilder("SELECT COALESCE(SUM(").append(quoteIdent(column))
                .append("), 0.0) FROM ").append(quoteIdent(table))
            if (filter != null) {
                sb.append(" WHERE ")
                appendPredicateSql(sb, args, filter)
            }
            return withContext(dispatcher) { conn.queryDouble(sb.toString(), args) ?: 0.0 }
        }
    }

    private inner class WriteSession(
        private val changedTables: LinkedHashSet<String>,
        private val commitCallbacks: MutableList<suspend () -> Unit>,
        private val rollbackCallbacks: MutableList<suspend () -> Unit>,
    ) : ReadSession(), KmpDbWriteSession {
        override suspend fun insert(table: String, values: KmpDbValuesBuilder.() -> Unit): Long {
            val tableSchema = schema.requireTable(table)
            val row = validateFullRow(
                table = tableSchema,
                provided = KmpDbValuesBuilder().apply(values).build(),
                allowOmittedAutoIncrement = true,
            )
            val entries = row.entries.toList()
            val cols = entries.joinToString(", ") { quoteIdent(it.key) }
            val placeholders = entries.joinToString(", ") { "?" }
            val args = entries.map { toSqlArg(it.value) }
            val sql = "INSERT INTO ${quoteIdent(table)} ($cols) VALUES ($placeholders)"
            val res = withContext(dispatcher) { conn.execute(sql, args) }
            changedTables.add(table)
            return res.lastInsertRowId
        }

        override suspend fun put(table: String, values: KmpDbValuesBuilder.() -> Unit) {
            val tableSchema = schema.requireTable(table)
            val row = validateFullRow(
                table = tableSchema,
                provided = KmpDbValuesBuilder().apply(values).build(),
                allowOmittedAutoIncrement = true,
            )
            val entries = row.entries.toList()
            val cols = entries.joinToString(", ") { quoteIdent(it.key) }
            val placeholders = entries.joinToString(", ") { "?" }
            val args = entries.map { toSqlArg(it.value) }
            val sql = "INSERT OR REPLACE INTO ${quoteIdent(table)} ($cols) VALUES ($placeholders)"
            withContext(dispatcher) { conn.execute(sql, args) }
            changedTables.add(table)
        }

        override suspend fun update(
            table: String,
            where: KmpDbFilterBuilder.() -> Unit,
            values: KmpDbValuesBuilder.() -> Unit,
        ): Long {
            val tableSchema = schema.requireTable(table)
            val filter = KmpDbFilterBuilder().apply(where).build()
            if (filter != null) validatePredicate(tableSchema, filter)
            val patch = validatePartialPatch(tableSchema, KmpDbValuesBuilder().apply(values).build())
            if (patch.isEmpty()) return 0L
            val args = mutableListOf<Any?>()
            val sb = StringBuilder("UPDATE ").append(quoteIdent(table)).append(" SET ")
            patch.entries.forEachIndexed { idx, entry ->
                if (idx > 0) sb.append(", ")
                sb.append(quoteIdent(entry.key)).append(" = ?")
                args.add(toSqlArg(entry.value))
            }
            if (filter != null) {
                sb.append(" WHERE ")
                appendPredicateSql(sb, args, filter)
            }
            val res = withContext(dispatcher) { conn.execute(sb.toString(), args) }
            if (res.changes > 0L) changedTables.add(table)
            return res.changes
        }

        override suspend fun updateByKey(
            table: String,
            vararg keyValues: Any,
            values: KmpDbValuesBuilder.() -> Unit,
        ): Boolean {
            val tableSchema = schema.requireTable(table)
            val keys = normalizePrimaryKeyValues(tableSchema, keyValues)
            val patch = validatePartialPatch(tableSchema, KmpDbValuesBuilder().apply(values).build())
            if (patch.isEmpty()) return get(table, *keyValues) != null
            val args = mutableListOf<Any?>()
            val sb = StringBuilder("UPDATE ").append(quoteIdent(table)).append(" SET ")
            patch.entries.forEachIndexed { idx, entry ->
                if (idx > 0) sb.append(", ")
                sb.append(quoteIdent(entry.key)).append(" = ?")
                args.add(toSqlArg(entry.value))
            }
            sb.append(" WHERE ")
            tableSchema.primaryKey.forEachIndexed { idx, pkCol ->
                if (idx > 0) sb.append(" AND ")
                sb.append(quoteIdent(pkCol)).append(" = ?")
                args.add(toSqlArg(keys[idx]))
            }
            val res = withContext(dispatcher) { conn.execute(sb.toString(), args) }
            if (res.changes > 0L) changedTables.add(table)
            return res.changes > 0L
        }

        override suspend fun deleteByKey(table: String, vararg keyValues: Any): Boolean {
            val tableSchema = schema.requireTable(table)
            val keys = normalizePrimaryKeyValues(tableSchema, keyValues)
            val whereSql = tableSchema.primaryKey.joinToString(" AND ") { "${quoteIdent(it)} = ?" }
            val sql = "DELETE FROM ${quoteIdent(table)} WHERE $whereSql"
            val res = withContext(dispatcher) { conn.execute(sql, keys.map(::toSqlArg)) }
            if (res.changes > 0L) changedTables.add(table)
            return res.changes > 0L
        }

        override suspend fun deleteWhere(table: String, where: KmpDbFilterBuilder.() -> Unit): Long {
            val tableSchema = schema.requireTable(table)
            val filter = KmpDbFilterBuilder().apply(where).build()
            if (filter != null) validatePredicate(tableSchema, filter)
            val args = mutableListOf<Any?>()
            val sb = StringBuilder("DELETE FROM ").append(quoteIdent(table))
            if (filter != null) {
                sb.append(" WHERE ")
                appendPredicateSql(sb, args, filter)
            }
            val res = withContext(dispatcher) { conn.execute(sb.toString(), args) }
            if (res.changes > 0L) changedTables.add(table)
            return res.changes
        }

        override suspend fun clear(table: String): Long {
            schema.requireTable(table)
            val res = withContext(dispatcher) { conn.execute("DELETE FROM ${quoteIdent(table)}", emptyList()) }
            if (res.changes > 0L) changedTables.add(table)
            return res.changes
        }

        override fun afterCommit(action: suspend () -> Unit) {
            commitCallbacks.add(action)
        }

        override fun afterRollback(action: suspend () -> Unit) {
            rollbackCallbacks.add(action)
        }

        override fun markTableChanged(vararg tables: String) {
            for (t in tables) {
                changedTables.add(t)
            }
        }
    }

    companion object {
        suspend fun open(name: String, path: String, config: KmpDbConfig): SqliteKmpDatabase {
            val conn = withContext(sqliteIoDispatcher()) {
                openSysSqliteConnection(path, config.busyTimeoutMs)
            }
            val db = SqliteKmpDatabase(name, config.schema, conn, conn.dispatcher)
            try {
                db.initializeSchema(config)
            } catch (e: Throwable) {
                db.close()
                throw e
            }
            return db
        }
    }

    private suspend fun initializeSchema(config: KmpDbConfig) {
        val currentVersion = withContext(dispatcher) {
            (conn.queryLong("PRAGMA user_version", emptyList()) ?: 0L).toInt()
        }
        if (currentVersion > config.version) {
            if (config.downgradePolicy == KmpDbDowngradePolicy.Throw) {
                throw KmpDbException(
                    "Cannot downgrade database '$name' from version $currentVersion to ${config.version}",
                )
            }
            write {
                withContext(dispatcher) { dropAllUserTables(conn) }
                withContext(dispatcher) { createSchemaTablesAndIndexes(conn, config.schema, isUpgrade = false) }
                withContext(dispatcher) { conn.exec("PRAGMA user_version = ${config.version}") }
            }
            return
        }
        if (currentVersion == config.version) {
            withContext(dispatcher) { createSchemaTablesAndIndexes(conn, config.schema, isUpgrade = false) }
            return
        }
        write {
            val isUpgrade = currentVersion > 0
            withContext(dispatcher) { createSchemaTablesAndIndexes(conn, config.schema, isUpgrade = isUpgrade) }
            if (isUpgrade) {
                config.onMigrate?.invoke(this, currentVersion, config.version)
            }
            withContext(dispatcher) { conn.exec("PRAGMA user_version = ${config.version}") }
        }
    }
}

internal fun dropAllUserTables(conn: SysSqliteConn) {
    val tables = conn.queryStrings(
        "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'",
        emptyList(),
    )
    for (t in tables) {
        conn.exec("DROP TABLE IF EXISTS ${quoteIdent(t)}")
    }
}

internal fun createSchemaTablesAndIndexes(
    conn: SysSqliteConn,
    schema: KmpDbSchema,
    isUpgrade: Boolean,
) {
    for (table in schema.tables) {
        conn.exec(buildCreateTableSql(table))
        if (isUpgrade) {
            addMissingColumns(conn, table)
        }
        for (idx in table.indexes) {
            val uniqueSql = if (idx.unique) "UNIQUE " else ""
            val colsSql = idx.columns.joinToString(", ") { quoteIdent(it) }
            conn.exec(
                "CREATE ${uniqueSql}INDEX IF NOT EXISTS ${quoteIdent(idx.name)} " +
                    "ON ${quoteIdent(table.name)} ($colsSql)",
            )
        }
    }
}

private fun addMissingColumns(conn: SysSqliteConn, table: KmpDbTableSchema) {
    val existing = conn.queryStrings("SELECT name FROM pragma_table_info(${quoteLiteral(table.name)})", emptyList())
        .ifEmpty {
            // Fallback for SQLite < 3.16 (e.g. Android API 24-25 SQLite 3.9) where table-valued pragma is absent.
            conn.queryTableInfoColumnNames(table.name)
        }
        .toSet()
    if (existing.isEmpty()) return
    for (col in table.columns) {
        if (col.name in existing) continue
        val typeSql = sqlColumnType(col.type)
        val defaultSql = if (col.nullable) "" else " NOT NULL DEFAULT ${defaultLiteral(col.type)}"
        conn.exec("ALTER TABLE ${quoteIdent(table.name)} ADD COLUMN ${quoteIdent(col.name)} $typeSql$defaultSql")
    }
}

private fun SysSqliteConn.queryTableInfoColumnNames(tableName: String): List<String> {
    val pragmaCols = listOf(
        KmpDbColumn("cid", KmpDbColumnType.Integer),
        KmpDbColumn("name", KmpDbColumnType.Text),
    )
    return try {
        query("PRAGMA table_info(${quoteIdent(tableName)})", emptyList(), pragmaCols)
            .mapNotNull { it.getStringOrNull("name") }
    } catch (_: Throwable) {
        emptyList()
    }
}

private fun buildCreateTableSql(table: KmpDbTableSchema): String {
    val defs = mutableListOf<String>()
    for (col in table.columns) {
        val sb = StringBuilder(quoteIdent(col.name)).append(' ').append(sqlColumnType(col.type))
        if (table.autoIncrement && table.primaryKey.size == 1 && col.name == table.primaryKey[0]) {
            sb.append(" PRIMARY KEY AUTOINCREMENT")
        } else if (!col.nullable) {
            sb.append(" NOT NULL")
        }
        defs.add(sb.toString())
    }
    if (!table.autoIncrement) {
        val pkCols = table.primaryKey.joinToString(", ") { quoteIdent(it) }
        defs.add("PRIMARY KEY ($pkCols)")
    }
    return "CREATE TABLE IF NOT EXISTS ${quoteIdent(table.name)} (${defs.joinToString(", ")})"
}

private fun sqlColumnType(type: KmpDbColumnType): String = when (type) {
    KmpDbColumnType.Text -> "TEXT"
    KmpDbColumnType.Integer -> "INTEGER"
    KmpDbColumnType.Real -> "REAL"
    KmpDbColumnType.Boolean -> "INTEGER"
    KmpDbColumnType.Blob -> "BLOB"
}

private fun defaultLiteral(type: KmpDbColumnType): String = when (type) {
    KmpDbColumnType.Text -> "''"
    KmpDbColumnType.Integer -> "0"
    KmpDbColumnType.Real -> "0.0"
    KmpDbColumnType.Boolean -> "0"
    KmpDbColumnType.Blob -> "X''"
}

internal fun quoteIdent(ident: String): String = "\"${ident.replace("\"", "\"\"")}\""

private fun quoteLiteral(value: String): String = "'${value.replace("'", "''")}'"

internal fun toSqlArg(value: Any?): Any? = when (value) {
    null -> null
    is Boolean -> if (value) 1L else 0L
    is Int -> value.toLong()
    is Short -> value.toLong()
    is Byte -> value.toLong()
    is Float -> value.toDouble()
    else -> value
}

internal fun appendPredicateSql(
    sb: StringBuilder,
    args: MutableList<Any?>,
    predicate: KmpDbPredicate,
) {
    when (predicate) {
        is KmpDbPredicate.Eq -> {
            sb.append(quoteIdent(predicate.column)).append(" = ?")
            args.add(toSqlArg(predicate.value))
        }
        is KmpDbPredicate.Neq -> {
            sb.append(quoteIdent(predicate.column)).append(" != ?")
            args.add(toSqlArg(predicate.value))
        }
        is KmpDbPredicate.Lt -> {
            sb.append(quoteIdent(predicate.column)).append(" < ?")
            args.add(toSqlArg(predicate.value))
        }
        is KmpDbPredicate.Lte -> {
            sb.append(quoteIdent(predicate.column)).append(" <= ?")
            args.add(toSqlArg(predicate.value))
        }
        is KmpDbPredicate.Gt -> {
            sb.append(quoteIdent(predicate.column)).append(" > ?")
            args.add(toSqlArg(predicate.value))
        }
        is KmpDbPredicate.Gte -> {
            sb.append(quoteIdent(predicate.column)).append(" >= ?")
            args.add(toSqlArg(predicate.value))
        }
        is KmpDbPredicate.IsNull -> {
            sb.append(quoteIdent(predicate.column)).append(" IS NULL")
        }
        is KmpDbPredicate.IsNotNull -> {
            sb.append(quoteIdent(predicate.column)).append(" IS NOT NULL")
        }
        is KmpDbPredicate.In -> appendInSql(sb, args, predicate.column, predicate.values, negated = false)
        is KmpDbPredicate.NotIn -> appendInSql(sb, args, predicate.column, predicate.values, negated = true)
        is KmpDbPredicate.StartsWith -> {
            if (predicate.ignoreCase) {
                sb.append("INSTR(LOWER(").append(quoteIdent(predicate.column)).append("), ?) = 1")
                args.add(predicate.prefix.lowercase())
            } else {
                sb.append("INSTR(").append(quoteIdent(predicate.column)).append(", ?) = 1")
                args.add(predicate.prefix)
            }
        }
        is KmpDbPredicate.Contains -> {
            if (predicate.ignoreCase) {
                sb.append("INSTR(LOWER(").append(quoteIdent(predicate.column)).append("), ?) > 0")
                args.add(predicate.substring.lowercase())
            } else {
                sb.append("INSTR(").append(quoteIdent(predicate.column)).append(", ?) > 0")
                args.add(predicate.substring)
            }
        }
        is KmpDbPredicate.And -> appendCompoundSql(sb, args, predicate.predicates, " AND ", emptySql = "1 = 1")
        is KmpDbPredicate.Or -> appendCompoundSql(sb, args, predicate.predicates, " OR ", emptySql = "0 = 1")
        is KmpDbPredicate.Not -> {
            sb.append("NOT (")
            appendPredicateSql(sb, args, predicate.predicate)
            sb.append(')')
        }
    }
}

private fun appendInSql(
    sb: StringBuilder,
    args: MutableList<Any?>,
    column: String,
    values: List<Any>,
    negated: Boolean,
) {
    if (values.isEmpty()) {
        sb.append(if (negated) "${quoteIdent(column)} IS NOT NULL" else "0 = 1")
        return
    }
    sb.append(quoteIdent(column)).append(if (negated) " NOT IN (" else " IN (")
    values.forEachIndexed { idx, value ->
        if (idx > 0) sb.append(", ")
        sb.append('?')
        args.add(toSqlArg(value))
    }
    sb.append(')')
}

private fun appendCompoundSql(
    sb: StringBuilder,
    args: MutableList<Any?>,
    predicates: List<KmpDbPredicate>,
    operator: String,
    emptySql: String,
) {
    if (predicates.isEmpty()) {
        sb.append(emptySql)
        return
    }
    sb.append('(')
    predicates.forEachIndexed { idx, child ->
        if (idx > 0) sb.append(operator)
        appendPredicateSql(sb, args, child)
    }
    sb.append(')')
}
