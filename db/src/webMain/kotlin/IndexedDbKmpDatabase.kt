package dev.brahmkshatriya.kmpstorage.db

import dev.brahmkshatriya.kmpstorage.KmpStorage
import dev.brahmkshatriya.kmpstorage.KmpStorageArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val JS_MAX_SAFE_INT: Long = 9_007_199_254_740_991L
private const val INT64_PREFIX: String = "__i64__:"

private val WebDbJson: Json = Json { ignoreUnknownKeys = true }

internal actual suspend fun openPlatformDatabase(
    storage: KmpStorage,
    area: KmpStorageArea,
    name: String,
    config: KmpDbConfig,
): KmpDatabase {
    if (!WebDbBridge.isIndexedDbAvailable()) {
        return openInMemoryDatabase(name, config)
    }
    val idbName = buildIndexedDbName(storage, area, name)
    return IndexedDbKmpDatabase.open(name = name, idbName = idbName, config = config)
}

internal actual suspend fun deletePlatformDatabase(
    storage: KmpStorage,
    area: KmpStorageArea,
    name: String,
): Boolean {
    if (!WebDbBridge.isIndexedDbAvailable()) return false
    return WebDbBridge.deleteDb(buildIndexedDbName(storage, area, name))
}

private fun buildIndexedDbName(storage: KmpStorage, area: KmpStorageArea, name: String): String =
    "kmpstorage_db:${storage.appId}:${area.name.lowercase()}:$name"

internal class IndexedDbKmpDatabase private constructor(
    override val name: String,
    override val schema: KmpDbSchema,
    private val handleId: String,
    private val autoIdCounters: MutableMap<String, Long>,
) : KmpDatabase {
    private class StagedTable {
        var cleared: Boolean = false
        val upserts: LinkedHashMap<List<Any>, LinkedHashMap<String, Any?>> = LinkedHashMap()
        val deletes: LinkedHashSet<List<Any>> = LinkedHashSet()
    }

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
        ReadSession(staged = null).block()
    }

    override suspend fun <T> write(block: suspend KmpDbWriteSession.() -> T): T {
        val commitCallbacks = mutableListOf<suspend () -> Unit>()
        val rollbackCallbacks = mutableListOf<suspend () -> Unit>()
        val changedTables = LinkedHashSet<String>()
        var committed = false

        val result = mutex.withLock {
            ensureOpen()
            val staged = LinkedHashMap<String, StagedTable>()
            val savedAutoIds = HashMap(autoIdCounters)
            val session = WriteSession(staged, changedTables, commitCallbacks, rollbackCallbacks)
            try {
                val out = session.block()
                flushStagedBatch(staged)
                committed = true
                out
            } catch (e: CancellationException) {
                autoIdCounters.clear()
                autoIdCounters.putAll(savedAutoIds)
                runCallbacks(rollbackCallbacks)
                throw e
            } catch (e: Throwable) {
                autoIdCounters.clear()
                autoIdCounters.putAll(savedAutoIds)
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
        mutex.withLock { ensureOpen() }
    }

    override suspend fun close() {
        mutex.withLock {
            if (isClosed) return
            isClosed = true
            try {
                WebDbBridge.close(handleId)
            } catch (_: Throwable) {
            }
        }
    }

    private fun ensureOpen() {
        if (isClosed) throw KmpDbException("Database '$name' is closed")
    }

    private suspend fun flushStagedBatch(staged: Map<String, StagedTable>) {
        if (staged.isEmpty()) return
        val ops = buildJsonArray {
            for (entry in staged) {
                val tableName = entry.key
                val tableSchema = schema.requireTable(tableName)
                val delta = entry.value
                if (delta.cleared) {
                    add(buildJsonObject {
                        put("op", JsonPrimitive("clear"))
                        put("table", JsonPrimitive(tableName))
                    })
                }
                for (delKey in delta.deletes) {
                    add(buildJsonObject {
                        put("op", JsonPrimitive("delete"))
                        put("table", JsonPrimitive(tableName))
                        put("key", encodeKeyElement(tableSchema, delKey))
                    })
                }
                for (row in delta.upserts.values) {
                    add(buildJsonObject {
                        put("op", JsonPrimitive("put"))
                        put("table", JsonPrimitive(tableName))
                        put("row", encodeRowObject(tableSchema, row))
                    })
                }
            }
        }
        if (ops.isEmpty()) return
        WebDbBridge.commitBatch(handleId, ops.toString())
    }

    private suspend fun loadMergedRows(
        tableSchema: KmpDbTableSchema,
        staged: Map<String, StagedTable>?,
    ): LinkedHashMap<List<Any>, LinkedHashMap<String, Any?>> {
        val delta = staged?.get(tableSchema.name)
        val rows = LinkedHashMap<List<Any>, LinkedHashMap<String, Any?>>()
        if (delta == null || !delta.cleared) {
            val rawJson = WebDbBridge.getAllRows(handleId, tableSchema.name)
            val arr = WebDbJson.parseToJsonElement(rawJson).jsonArray
            for (el in arr) {
                val decoded = decodeRowObject(tableSchema, el.jsonObject)
                val pk = extractPk(tableSchema, decoded)
                rows[pk] = decoded
            }
        }
        if (delta != null) {
            for (delKey in delta.deletes) {
                rows.remove(delKey)
            }
            for (entry in delta.upserts) {
                rows[entry.key] = LinkedHashMap(entry.value)
            }
        }
        return rows
    }

    private open inner class ReadSession(
        protected val staged: MutableMap<String, StagedTable>?,
    ) : KmpDbReadSession {
        override suspend fun get(table: String, vararg keyValues: Any): KmpDbRow? {
            val tableSchema = schema.requireTable(table)
            val pk = normalizePrimaryKeyValues(tableSchema, keyValues)
            val delta = staged?.get(table)
            if (delta != null) {
                delta.upserts[pk]?.let { return toDbRow(it) }
                if (delta.cleared || pk in delta.deletes) return null
            }
            val keyJson = encodeKeyElement(tableSchema, pk).toString()
            val raw = WebDbBridge.getRow(handleId, table, keyJson) ?: return null
            val decoded = decodeRowObject(tableSchema, WebDbJson.parseToJsonElement(raw).jsonObject)
            return toDbRow(decoded)
        }

        override suspend fun query(table: String, build: KmpDbQueryBuilder.() -> Unit): List<KmpDbRow> {
            val tableSchema = schema.requireTable(table)
            val q = KmpDbQueryBuilder().apply(build).build()
            validateQuery(tableSchema, q)
            val allRows = loadMergedRows(tableSchema, staged).values
            val matched = allRows.filter { matchesPredicate(it, q.filter) }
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
            val allRows = loadMergedRows(tableSchema, staged).values
            return allRows.count { matchesPredicate(it, filter) }.toLong()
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
            var sum = 0L
            for (row in loadMergedRows(tableSchema, staged).values) {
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
            var sum = 0.0
            for (row in loadMergedRows(tableSchema, staged).values) {
                if (!matchesPredicate(row, filter)) continue
                sum += (row[column] as? Number)?.toDouble() ?: 0.0
            }
            return sum
        }
    }

    private inner class WriteSession(
        private val stagedMap: MutableMap<String, StagedTable>,
        private val changedTables: LinkedHashSet<String>,
        private val commitCallbacks: MutableList<suspend () -> Unit>,
        private val rollbackCallbacks: MutableList<suspend () -> Unit>,
    ) : ReadSession(stagedMap), KmpDbWriteSession {
        private fun deltaFor(table: String): StagedTable =
            stagedMap.getOrPut(table) { StagedTable() }

        override suspend fun insert(table: String, values: KmpDbValuesBuilder.() -> Unit): Long {
            val tableSchema = schema.requireTable(table)
            val row = validateFullRow(tableSchema, KmpDbValuesBuilder().apply(values).build(), allowOmittedAutoIncrement = true)
            val assignedId = assignAutoIdIfNeeded(tableSchema, row)
            val pk = extractPk(tableSchema, row)
            if (get(table, *pk.toTypedArray()) != null) {
                throw KmpDbException("UNIQUE constraint failed on primary key of '$table'")
            }
            verifyUniqueIndexes(tableSchema, pk, row)
            val delta = deltaFor(table)
            delta.deletes.remove(pk)
            delta.upserts[pk] = row
            changedTables.add(table)
            return assignedId
        }

        override suspend fun put(table: String, values: KmpDbValuesBuilder.() -> Unit) {
            val tableSchema = schema.requireTable(table)
            val row = validateFullRow(tableSchema, KmpDbValuesBuilder().apply(values).build(), allowOmittedAutoIncrement = true)
            assignAutoIdIfNeeded(tableSchema, row)
            val pk = extractPk(tableSchema, row)
            verifyUniqueIndexes(tableSchema, pk, row)
            val delta = deltaFor(table)
            delta.deletes.remove(pk)
            delta.upserts[pk] = row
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
            val allRows = loadMergedRows(tableSchema, stagedMap)
            val matched = allRows.entries.filter { matchesPredicate(it.value, filter) }
            val delta = deltaFor(table)
            for (entry in matched) {
                applyPatch(tableSchema, allRows, delta, entry.key, entry.value, patch)
            }
            if (matched.isNotEmpty()) changedTables.add(table)
            return matched.size.toLong()
        }

        override suspend fun updateByKey(
            table: String,
            vararg keyValues: Any,
            values: KmpDbValuesBuilder.() -> Unit,
        ): Boolean {
            val tableSchema = schema.requireTable(table)
            val pk = normalizePrimaryKeyValues(tableSchema, keyValues)
            val existing = get(table, *keyValues) ?: return false
            val patch = validatePartialPatch(tableSchema, KmpDbValuesBuilder().apply(values).build())
            if (patch.isEmpty()) return true
            val updated = LinkedHashMap(existing.asMap())
            for (entry in patch) {
                updated[entry.key] = entry.value
            }
            val newPk = extractPk(tableSchema, updated)
            if (newPk != pk && get(table, *newPk.toTypedArray()) != null) {
                throw KmpDbException("UNIQUE constraint failed on primary key of '$table'")
            }
            verifyUniqueIndexes(tableSchema, pk, updated)
            val delta = deltaFor(table)
            if (newPk != pk) {
                delta.upserts.remove(pk)
                delta.deletes.add(pk)
            }
            delta.deletes.remove(newPk)
            delta.upserts[newPk] = updated
            changedTables.add(table)
            return true
        }

        override suspend fun deleteByKey(table: String, vararg keyValues: Any): Boolean {
            val tableSchema = schema.requireTable(table)
            val pk = normalizePrimaryKeyValues(tableSchema, keyValues)
            if (get(table, *keyValues) == null) return false
            val delta = deltaFor(table)
            delta.upserts.remove(pk)
            delta.deletes.add(pk)
            changedTables.add(table)
            return true
        }

        override suspend fun deleteWhere(table: String, where: KmpDbFilterBuilder.() -> Unit): Long {
            val tableSchema = schema.requireTable(table)
            val filter = KmpDbFilterBuilder().apply(where).build()
            if (filter != null) validatePredicate(tableSchema, filter)
            val allRows = loadMergedRows(tableSchema, stagedMap)
            val toDelete = allRows.entries.filter { matchesPredicate(it.value, filter) }.map { it.key }
            val delta = deltaFor(table)
            for (pk in toDelete) {
                delta.upserts.remove(pk)
                delta.deletes.add(pk)
            }
            if (toDelete.isNotEmpty()) changedTables.add(table)
            return toDelete.size.toLong()
        }

        override suspend fun clear(table: String): Long {
            val tableSchema = schema.requireTable(table)
            val count = loadMergedRows(tableSchema, stagedMap).size.toLong()
            val delta = deltaFor(table)
            delta.cleared = true
            delta.upserts.clear()
            delta.deletes.clear()
            if (count > 0L) changedTables.add(table)
            return count
        }

        override fun afterCommit(action: suspend () -> Unit) {
            commitCallbacks.add(action)
        }

        override fun afterRollback(action: suspend () -> Unit) {
            rollbackCallbacks.add(action)
        }

        override fun markTableChanged(vararg tables: String) {
            for (t in tables) changedTables.add(t)
        }

        private fun assignAutoIdIfNeeded(tableSchema: KmpDbTableSchema, row: LinkedHashMap<String, Any?>): Long {
            if (!tableSchema.autoIncrement) return 0L
            val idCol = tableSchema.primaryKey[0]
            val explicit = (row[idCol] as? Number)?.toLong()
            val next = autoIdCounters[tableSchema.name] ?: 1L
            val assigned = explicit ?: next
            row[idCol] = assigned
            if (assigned >= next) {
                autoIdCounters[tableSchema.name] = assigned + 1L
            }
            return assigned
        }

        private suspend fun verifyUniqueIndexes(
            tableSchema: KmpDbTableSchema,
            selfKey: List<Any>,
            candidate: Map<String, Any?>,
        ) {
            val uniqueIndexes = tableSchema.indexes.filter { it.unique }
            if (uniqueIndexes.isEmpty()) return
            val allRows = loadMergedRows(tableSchema, stagedMap)
            for (idx in uniqueIndexes) {
                val candTuple = idx.columns.map { candidate[it] }
                if (candTuple.any { it == null }) continue
                for (entry in allRows) {
                    if (entry.key == selfKey) continue
                    val existingTuple = idx.columns.map { entry.value[it] }
                    if (existingTuple == candTuple) {
                        throw KmpDbException("UNIQUE constraint failed on index '${idx.name}' of '${tableSchema.name}'")
                    }
                }
            }
        }

        private fun applyPatch(
            tableSchema: KmpDbTableSchema,
            allRows: MutableMap<List<Any>, LinkedHashMap<String, Any?>>,
            delta: StagedTable,
            oldKey: List<Any>,
            currentRow: Map<String, Any?>,
            patch: Map<String, Any?>,
        ) {
            val updated = LinkedHashMap(currentRow)
            for (entry in patch) {
                updated[entry.key] = entry.value
            }
            val newKey = extractPk(tableSchema, updated)
            if (newKey != oldKey && newKey in allRows) {
                throw KmpDbException("UNIQUE constraint failed on primary key of '${tableSchema.name}'")
            }
            if (newKey != oldKey) {
                allRows.remove(oldKey)
                delta.upserts.remove(oldKey)
                delta.deletes.add(oldKey)
            }
            allRows[newKey] = updated
            delta.deletes.remove(newKey)
            delta.upserts[newKey] = updated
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

    companion object {
        suspend fun open(name: String, idbName: String, config: KmpDbConfig): IndexedDbKmpDatabase {
            val schemaJson = encodeSchemaJson(config.schema)
            val destructive = config.downgradePolicy == KmpDbDowngradePolicy.DestructiveRecreate
            val metaJson = WebDbBridge.open(idbName, schemaJson, config.version, destructive)
            val meta = WebDbJson.parseToJsonElement(metaJson).jsonObject
            val handleId = meta["handleId"]?.jsonPrimitive?.contentOrNull
                ?: throw KmpDbException("IndexedDB open returned invalid handle")
            val oldVersion = meta["oldVersion"]?.jsonPrimitive?.intOrNull ?: 0
            val counters = mutableMapOf<String, Long>()
            val nextIdsObj = meta["nextIds"]?.jsonObject
            if (nextIdsObj != null) {
                for (entry in nextIdsObj) {
                    counters[entry.key] = entry.value.jsonPrimitive.longOrNull ?: 1L
                }
            }
            val db = IndexedDbKmpDatabase(name, config.schema, handleId, counters)
            if (oldVersion in 1 until config.version && config.onMigrate != null) {
                try {
                    db.write { config.onMigrate.invoke(this, oldVersion, config.version) }
                } catch (e: Throwable) {
                    db.close()
                    throw e
                }
            }
            return db
        }
    }
}

private fun encodeSchemaJson(schema: KmpDbSchema): String = buildJsonArray {
    for (table in schema.tables) {
        add(buildJsonObject {
            put("name", JsonPrimitive(table.name))
            put("autoIncrement", JsonPrimitive(table.autoIncrement))
            put("primaryKey", buildJsonArray { table.primaryKey.forEach { add(JsonPrimitive(it)) } })
            put("indexes", buildJsonArray {
                for (idx in table.indexes) {
                    add(buildJsonObject {
                        put("name", JsonPrimitive(idx.name))
                        put("unique", JsonPrimitive(idx.unique))
                        put("columns", buildJsonArray { idx.columns.forEach { add(JsonPrimitive(it)) } })
                    })
                }
            })
        })
    }
}.toString()

private fun extractPk(table: KmpDbTableSchema, row: Map<String, Any?>): List<Any> =
    table.primaryKey.map { col ->
        row[col] ?: throw KmpDbException("Primary key column '$col' cannot be null")
    }

private fun toDbRow(raw: Map<String, Any?>): KmpDbRow = KmpDbRow(
    raw.mapValues { entry -> (entry.value as? ByteArray)?.copyOf() ?: entry.value },
)

private fun encodeKeyElement(table: KmpDbTableSchema, keyValues: List<Any>): JsonElement {
    if (keyValues.size == 1) {
        return encodeColumnElement(table.requireColumn(table.primaryKey[0]), keyValues[0])
    }
    return buildJsonArray {
        table.primaryKey.indices.forEach { i ->
            add(encodeColumnElement(table.requireColumn(table.primaryKey[i]), keyValues[i]))
        }
    }
}

private fun encodeRowObject(table: KmpDbTableSchema, row: Map<String, Any?>): JsonObject = buildJsonObject {
    for (col in table.columns) {
        put(col.name, encodeColumnElement(col, row[col.name]))
    }
}

@OptIn(ExperimentalEncodingApi::class)
private fun encodeColumnElement(col: KmpDbColumn, value: Any?): JsonElement {
    if (value == null) return JsonNull
    return when (col.type) {
        KmpDbColumnType.Text -> JsonPrimitive(value as String)
        KmpDbColumnType.Integer -> {
            val l = (value as Number).toLong()
            if (l in -JS_MAX_SAFE_INT..JS_MAX_SAFE_INT) JsonPrimitive(l) else JsonPrimitive("$INT64_PREFIX$l")
        }
        KmpDbColumnType.Real -> JsonPrimitive((value as Number).toDouble())
        KmpDbColumnType.Boolean -> JsonPrimitive(if (value as Boolean) 1 else 0)
        KmpDbColumnType.Blob -> JsonPrimitive(Base64.encode(value as ByteArray))
    }
}

@OptIn(ExperimentalEncodingApi::class)
private fun decodeRowObject(table: KmpDbTableSchema, obj: JsonObject): LinkedHashMap<String, Any?> {
    val out = LinkedHashMap<String, Any?>(table.columns.size * 2)
    for (col in table.columns) {
        val el = obj[col.name]
        if (el == null || el is JsonNull) {
            out[col.name] = null
            continue
        }
        val prim = el.jsonPrimitive
        out[col.name] = when (col.type) {
            KmpDbColumnType.Text -> prim.content
            KmpDbColumnType.Integer -> {
                val raw = prim.content
                if (raw.startsWith(INT64_PREFIX)) {
                    raw.removePrefix(INT64_PREFIX).toLong()
                } else {
                    prim.longOrNull ?: prim.doubleOrNull?.toLong() ?: raw.toLong()
                }
            }
            KmpDbColumnType.Real -> prim.doubleOrNull ?: prim.content.toDouble()
            KmpDbColumnType.Boolean -> (prim.longOrNull ?: if (prim.content == "true") 1L else 0L) != 0L
            KmpDbColumnType.Blob -> Base64.decode(prim.content)
        }
    }
    return out
}
