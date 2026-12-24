package dev.brahmkshatriya.kmpstorage.db

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class KmpDbTableNotifier {
    private val changes = MutableSharedFlow<Set<String>>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun notifyChanged(tables: Set<String>) {
        if (tables.isEmpty()) return
        val normalized = tables.mapTo(LinkedHashSet(tables.size)) { it.lowercase() }
        changes.tryEmit(normalized)
    }

    fun observeTables(tables: Set<String>): Flow<Set<String>> {
        val normalized = tables.mapTo(LinkedHashSet(tables.size)) { it.lowercase() }
        if (normalized.isEmpty()) return changes
        return changes.filter { changed -> changed.any { it in normalized } }
    }

    fun <T> observe(
        tables: Set<String>,
        readBlock: suspend () -> T,
    ): Flow<T> = observeTables(tables)
        .onStart { emit(emptySet()) }
        .conflate()
        .map { readBlock() }
}

internal class InMemoryKmpDatabase private constructor(
    override val name: String,
    override val schema: KmpDbSchema,
) : KmpDatabase {
    internal class TableData(
        val rows: LinkedHashMap<List<Any>, LinkedHashMap<String, Any?>> = LinkedHashMap(),
        var nextAutoId: Long = 1L,
    ) {
        fun deepCopy(): TableData {
            val copied = LinkedHashMap<List<Any>, LinkedHashMap<String, Any?>>(rows.size * 2)
            for (entry in rows) {
                val clonedRow = LinkedHashMap<String, Any?>(entry.value.size * 2)
                for (col in entry.value) {
                    clonedRow[col.key] = (col.value as? ByteArray)?.copyOf() ?: col.value
                }
                copied[entry.key] = clonedRow
            }
            return TableData(copied, nextAutoId)
        }
    }

    private val mutex = Mutex()
    private val notifier = KmpDbTableNotifier()
    private var tables: LinkedHashMap<String, TableData> = createEmptyStore(schema)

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
        ReadSession(tables).block()
    }

    override suspend fun <T> write(block: suspend KmpDbWriteSession.() -> T): T {
        val afterCommitCallbacks = mutableListOf<suspend () -> Unit>()
        val afterRollbackCallbacks = mutableListOf<suspend () -> Unit>()
        val changedTables = LinkedHashSet<String>()
        var committed = false

        val result = mutex.withLock {
            ensureOpen()
            val staged = cloneStore(tables)
            val session = WriteSession(staged, changedTables, afterCommitCallbacks, afterRollbackCallbacks)
            try {
                val out = session.block()
                tables = staged
                committed = true
                out
            } catch (e: CancellationException) {
                runRollbackCallbacks(afterRollbackCallbacks)
                throw e
            } catch (e: Throwable) {
                runRollbackCallbacks(afterRollbackCallbacks)
                throw e
            }
        }

        if (committed) {
            notifier.notifyChanged(changedTables)
            for (cb in afterCommitCallbacks) {
                cb()
            }
        }
        return result
    }

    override fun observeTables(tables: Set<String>): Flow<Set<String>> = notifier.observeTables(tables)

    override fun <T> observe(tables: Set<String>, query: suspend KmpDbReadSession.() -> T): Flow<T> =
        notifier.observe(tables) { read(query) }

    override suspend fun compact() {
        mutex.withLock { ensureOpen() }
    }

    override suspend fun close() {
        mutex.withLock {
            isClosed = true
            tables.clear()
        }
    }

    private fun ensureOpen() {
        if (isClosed) throw KmpDbException("Database '$name' is closed")
    }

    private open inner class ReadSession(
        protected val store: LinkedHashMap<String, TableData>,
    ) : KmpDbReadSession {
        override suspend fun get(table: String, vararg keyValues: Any): KmpDbRow? {
            val tableSchema = schema.requireTable(table)
            val key = normalizePrimaryKeyValues(tableSchema, keyValues)
            val row = store[table]?.rows?.get(key) ?: return null
            return toDbRow(row)
        }

        override suspend fun query(table: String, build: KmpDbQueryBuilder.() -> Unit): List<KmpDbRow> {
            val tableSchema = schema.requireTable(table)
            val q = KmpDbQueryBuilder().apply(build).build()
            validateQuery(tableSchema, q)
            val data = store[table] ?: return emptyList()
            val matched = data.rows.values.filter { matchesPredicate(it, q.filter) }
            val ordered = if (q.orderBy.isEmpty()) {
                matched
            } else {
                matched.sortedWith { a, b -> compareRows(a, b, q.orderBy) }
            }
            val start = (q.offset ?: 0).coerceAtLeast(0)
            if (start >= ordered.size) return emptyList()
            val end = if (q.limit != null) (start + q.limit).coerceAtMost(ordered.size) else ordered.size
            return ordered.subList(start, end).map(::toDbRow)
        }

        override suspend fun count(table: String, where: (KmpDbFilterBuilder.() -> Unit)?): Long {
            val tableSchema = schema.requireTable(table)
            val filter = where?.let { KmpDbFilterBuilder().apply(it).build() }
            if (filter != null) validatePredicate(tableSchema, filter)
            val data = store[table] ?: return 0L
            return data.rows.values.count { matchesPredicate(it, filter) }.toLong()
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
            val data = store[table] ?: return 0L
            var sum = 0L
            for (row in data.rows.values) {
                if (!matchesPredicate(row, filter)) continue
                sum += (row[column] as? Number)?.toLong() ?: 0L
            }
            return sum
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
            val data = store[table] ?: return 0.0
            var sum = 0.0
            for (row in data.rows.values) {
                if (!matchesPredicate(row, filter)) continue
                sum += (row[column] as? Number)?.toDouble() ?: 0.0
            }
            return sum
        }
    }

    private inner class WriteSession(
        store: LinkedHashMap<String, TableData>,
        private val changedTables: LinkedHashSet<String>,
        private val commitCallbacks: MutableList<suspend () -> Unit>,
        private val rollbackCallbacks: MutableList<suspend () -> Unit>,
    ) : ReadSession(store), KmpDbWriteSession {
        override suspend fun insert(table: String, values: KmpDbValuesBuilder.() -> Unit): Long {
            val tableSchema = schema.requireTable(table)
            val data = store[table] ?: throw KmpDbException("Missing table '$table'")
            val rawMap = KmpDbValuesBuilder().apply(values).build()
            val row = validateFullRow(tableSchema, rawMap, allowOmittedAutoIncrement = true)
            var assignedId = 0L
            if (tableSchema.autoIncrement) {
                val idCol = tableSchema.primaryKey[0]
                val explicit = (row[idCol] as? Number)?.toLong()
                assignedId = explicit ?: data.nextAutoId
                row[idCol] = assignedId
                if (assignedId >= data.nextAutoId) {
                    data.nextAutoId = assignedId + 1L
                }
            }
            val pk = extractPrimaryKey(tableSchema, row)
            if (pk in data.rows) {
                throw KmpDbException("UNIQUE constraint failed on primary key of '$table'")
            }
            checkUniqueIndexes(tableSchema, data, pk, row)
            data.rows[pk] = row
            changedTables.add(table)
            return assignedId
        }

        override suspend fun put(table: String, values: KmpDbValuesBuilder.() -> Unit) {
            val tableSchema = schema.requireTable(table)
            val data = store[table] ?: throw KmpDbException("Missing table '$table'")
            val rawMap = KmpDbValuesBuilder().apply(values).build()
            val row = validateFullRow(tableSchema, rawMap, allowOmittedAutoIncrement = true)
            if (tableSchema.autoIncrement) {
                val idCol = tableSchema.primaryKey[0]
                val explicit = (row[idCol] as? Number)?.toLong()
                val assigned = explicit ?: data.nextAutoId
                row[idCol] = assigned
                if (assigned >= data.nextAutoId) {
                    data.nextAutoId = assigned + 1L
                }
            }
            val pk = extractPrimaryKey(tableSchema, row)
            checkUniqueIndexes(tableSchema, data, pk, row)
            data.rows[pk] = row
            changedTables.add(table)
        }

        override suspend fun update(
            table: String,
            where: KmpDbFilterBuilder.() -> Unit,
            values: KmpDbValuesBuilder.() -> Unit,
        ): Long {
            val tableSchema = schema.requireTable(table)
            val data = store[table] ?: return 0L
            val filter = KmpDbFilterBuilder().apply(where).build()
            if (filter != null) validatePredicate(tableSchema, filter)
            val patch = validatePartialPatch(tableSchema, KmpDbValuesBuilder().apply(values).build())
            if (patch.isEmpty()) return 0L
            val matchedKeys = data.rows.entries
                .filter { matchesPredicate(it.value, filter) }
                .map { it.key }
            for (oldKey in matchedKeys) {
                applyPatchToRow(tableSchema, data, oldKey, patch)
            }
            if (matchedKeys.isNotEmpty()) changedTables.add(table)
            return matchedKeys.size.toLong()
        }

        override suspend fun updateByKey(
            table: String,
            vararg keyValues: Any,
            values: KmpDbValuesBuilder.() -> Unit,
        ): Boolean {
            val tableSchema = schema.requireTable(table)
            val data = store[table] ?: return false
            val pk = normalizePrimaryKeyValues(tableSchema, keyValues)
            if (pk !in data.rows) return false
            val patch = validatePartialPatch(tableSchema, KmpDbValuesBuilder().apply(values).build())
            if (patch.isEmpty()) return true
            applyPatchToRow(tableSchema, data, pk, patch)
            changedTables.add(table)
            return true
        }

        override suspend fun deleteByKey(table: String, vararg keyValues: Any): Boolean {
            val tableSchema = schema.requireTable(table)
            val data = store[table] ?: return false
            val pk = normalizePrimaryKeyValues(tableSchema, keyValues)
            val removed = data.rows.remove(pk) != null
            if (removed) changedTables.add(table)
            return removed
        }

        override suspend fun deleteWhere(table: String, where: KmpDbFilterBuilder.() -> Unit): Long {
            val tableSchema = schema.requireTable(table)
            val data = store[table] ?: return 0L
            val filter = KmpDbFilterBuilder().apply(where).build()
            if (filter != null) validatePredicate(tableSchema, filter)
            val toDelete = data.rows.entries
                .filter { matchesPredicate(it.value, filter) }
                .map { it.key }
            for (key in toDelete) {
                data.rows.remove(key)
            }
            if (toDelete.isNotEmpty()) changedTables.add(table)
            return toDelete.size.toLong()
        }

        override suspend fun clear(table: String): Long {
            schema.requireTable(table)
            val data = store[table] ?: return 0L
            val count = data.rows.size.toLong()
            if (count > 0L) {
                data.rows.clear()
                changedTables.add(table)
            }
            return count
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

    internal fun applyPatchToRow(
        tableSchema: KmpDbTableSchema,
        data: TableData,
        oldKey: List<Any>,
        patch: Map<String, Any?>,
    ) {
        val current = data.rows[oldKey] ?: return
        val updated = LinkedHashMap(current)
        for (entry in patch) {
            updated[entry.key] = entry.value
        }
        val newKey = extractPrimaryKey(tableSchema, updated)
        if (newKey != oldKey && newKey in data.rows) {
            throw KmpDbException("UNIQUE constraint failed on primary key of '${tableSchema.name}'")
        }
        checkUniqueIndexes(tableSchema, data, oldKey, updated)
        if (newKey != oldKey) {
            data.rows.remove(oldKey)
        }
        data.rows[newKey] = updated
    }

    internal fun extractPrimaryKey(tableSchema: KmpDbTableSchema, row: Map<String, Any?>): List<Any> =
        tableSchema.primaryKey.map { col ->
            row[col] ?: throw KmpDbException("Primary key column '$col' cannot be null")
        }

    internal fun checkUniqueIndexes(
        tableSchema: KmpDbTableSchema,
        data: TableData,
        selfKey: List<Any>,
        candidate: Map<String, Any?>,
    ) {
        for (idx in tableSchema.indexes) {
            if (!idx.unique) continue
            val candidateTuple = idx.columns.map { candidate[it] }
            if (candidateTuple.any { it == null }) continue
            for (entry in data.rows) {
                if (entry.key == selfKey) continue
                val existingTuple = idx.columns.map { entry.value[it] }
                if (existingTuple == candidateTuple) {
                    throw KmpDbException("UNIQUE constraint failed on index '${idx.name}' of '${tableSchema.name}'")
                }
            }
        }
    }

    internal fun toDbRow(raw: Map<String, Any?>): KmpDbRow = KmpDbRow(
        raw.mapValues { (_, v) -> if (v is ByteArray) v.copyOf() else v },
    )

    private fun cloneStore(source: LinkedHashMap<String, TableData>): LinkedHashMap<String, TableData> {
        val copy = LinkedHashMap<String, TableData>(source.size * 2)
        for (entry in source) {
            copy[entry.key] = entry.value.deepCopy()
        }
        return copy
    }

    private suspend fun runRollbackCallbacks(callbacks: List<suspend () -> Unit>) {
        for (cb in callbacks) {
            try {
                cb()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        internal fun open(name: String, config: KmpDbConfig): InMemoryKmpDatabase =
            InMemoryKmpDatabase(name, config.schema)

        internal fun createEmptyStore(schema: KmpDbSchema): LinkedHashMap<String, TableData> {
            val map = LinkedHashMap<String, TableData>(schema.tables.size * 2)
            for (table in schema.tables) {
                map[table.name] = TableData()
            }
            return map
        }
    }
}
