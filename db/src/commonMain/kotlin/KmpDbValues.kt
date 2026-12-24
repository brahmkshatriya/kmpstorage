package dev.brahmkshatriya.kmpstorage.db

/** Exception raised on database schema, constraint, or storage backend errors. */
public class KmpDbException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Immutable, typed read view of a single database row. */
public class KmpDbRow internal constructor(
    private val values: Map<String, Any?>,
) {
    public fun isNull(column: String): Boolean = values[column] == null

    public fun getString(column: String): String =
        getStringOrNull(column) ?: throw KmpDbException("Column '$column' is null or not a String")

    public fun getStringOrNull(column: String): String? = values[column] as? String

    public fun getLong(column: String): Long =
        getLongOrNull(column) ?: throw KmpDbException("Column '$column' is null or not an Integer")

    public fun getLongOrNull(column: String): Long? = when (val v = values[column]) {
        null -> null
        is Long -> v
        is Int -> v.toLong()
        is Short -> v.toLong()
        is Byte -> v.toLong()
        is Number -> v.toLong()
        is Boolean -> if (v) 1L else 0L
        else -> null
    }

    public fun getInt(column: String): Int = getLong(column).toInt()

    public fun getIntOrNull(column: String): Int? = getLongOrNull(column)?.toInt()

    public fun getDouble(column: String): Double =
        getDoubleOrNull(column) ?: throw KmpDbException("Column '$column' is null or not a Double")

    public fun getDoubleOrNull(column: String): Double? = when (val v = values[column]) {
        null -> null
        is Double -> v
        is Float -> v.toDouble()
        is Number -> v.toDouble()
        else -> null
    }

    public fun getBoolean(column: String): Boolean =
        getBooleanOrNull(column) ?: throw KmpDbException("Column '$column' is null or not a Boolean")

    public fun getBooleanOrNull(column: String): Boolean? = when (val v = values[column]) {
        null -> null
        is Boolean -> v
        is Number -> v.toLong() != 0L
        else -> null
    }

    public fun getBlob(column: String): ByteArray =
        getBlobOrNull(column) ?: throw KmpDbException("Column '$column' is null or not a Blob")

    public fun getBlobOrNull(column: String): ByteArray? = (values[column] as? ByteArray)?.copyOf()

    public fun asMap(): Map<String, Any?> = values.mapValues { (_, v) ->
        if (v is ByteArray) v.copyOf() else v
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KmpDbRow) return false
        if (values.size != other.values.size) return false
        for (entry in values) {
            val a = entry.value
            val b = other.values[entry.key]
            val same = if (a is ByteArray && b is ByteArray) a.contentEquals(b) else a == b
            if (!same) return false
        }
        return true
    }

    override fun hashCode(): Int {
        var acc = 1
        for (entry in values) {
            val v = entry.value
            val vh = if (v is ByteArray) v.contentHashCode() else (v?.hashCode() ?: 0)
            acc = 31 * acc + (entry.key.hashCode() xor vh)
        }
        return acc
    }

    override fun toString(): String = "KmpDbRow($values)"
}

/** Mutable builder used to populate column values for `insert`, `put`, and `update` calls. */
public class KmpDbValuesBuilder {
    private val map = LinkedHashMap<String, Any?>()

    public infix fun String.to(value: Any?) {
        map[this] = if (value is ByteArray) value.copyOf() else value
    }

    public fun putNull(column: String) {
        map[column] = null
    }

    public fun put(column: String, value: Any?) {
        column to value
    }

    internal fun build(): Map<String, Any?> = LinkedHashMap(map)
}

internal fun normalizeColumnValue(column: KmpDbColumn, raw: Any?): Any? {
    if (raw == null) {
        if (!column.nullable) {
            throw KmpDbException("Column '${column.name}' cannot be null")
        }
        return null
    }
    return when (column.type) {
        KmpDbColumnType.Text -> raw as? String
            ?: throw KmpDbException("Column '${column.name}' expects Text, got ${raw::class.simpleName}")
        KmpDbColumnType.Integer -> when (raw) {
            is Number -> raw.toLong()
            else -> throw KmpDbException("Column '${column.name}' expects Integer, got ${raw::class.simpleName}")
        }
        KmpDbColumnType.Real -> when (raw) {
            is Number -> raw.toDouble()
            else -> throw KmpDbException("Column '${column.name}' expects Real, got ${raw::class.simpleName}")
        }
        KmpDbColumnType.Boolean -> when (raw) {
            is Boolean -> raw
            is Number -> raw.toLong() != 0L
            else -> throw KmpDbException("Column '${column.name}' expects Boolean, got ${raw::class.simpleName}")
        }
        KmpDbColumnType.Blob -> when (raw) {
            is ByteArray -> raw.copyOf()
            else -> throw KmpDbException("Column '${column.name}' expects Blob, got ${raw::class.simpleName}")
        }
    }
}

internal fun normalizePrimaryKeyValues(table: KmpDbTableSchema, keyValues: Array<out Any>): List<Any> {
    if (keyValues.size != table.primaryKey.size) {
        throw KmpDbException(
            "Table '${table.name}' expects ${table.primaryKey.size} primary key value(s) " +
                "(${table.primaryKey.joinToString()}), got ${keyValues.size}",
        )
    }
    return table.primaryKey.indices.map { i ->
        val col = table.requireColumn(table.primaryKey[i])
        normalizeColumnValue(col, keyValues[i])
            ?: throw KmpDbException("Primary key column '${col.name}' cannot be null")
    }
}

internal fun validateFullRow(
    table: KmpDbTableSchema,
    provided: Map<String, Any?>,
    allowOmittedAutoIncrement: Boolean,
): LinkedHashMap<String, Any?> {
    for (colName in provided.keys) {
        table.requireColumn(colName)
    }
    val out = LinkedHashMap<String, Any?>(table.columns.size * 2)
    val autoCol = if (table.autoIncrement) table.primaryKey[0] else null
    for (col in table.columns) {
        val hasKey = col.name in provided
        if (!hasKey) {
            if (allowOmittedAutoIncrement && col.name == autoCol) {
                continue
            }
            if (col.nullable) {
                out[col.name] = null
                continue
            }
            throw KmpDbException("Missing required column '${col.name}' for table '${table.name}'")
        }
        val raw = provided[col.name]
        if (allowOmittedAutoIncrement && col.name == autoCol && raw == null) {
            continue
        }
        out[col.name] = normalizeColumnValue(col, raw)
    }
    return out
}

internal fun validatePartialPatch(
    table: KmpDbTableSchema,
    patch: Map<String, Any?>,
): LinkedHashMap<String, Any?> {
    val out = LinkedHashMap<String, Any?>(patch.size * 2)
    for (entry in patch) {
        val col = table.requireColumn(entry.key)
        out[entry.key] = normalizeColumnValue(col, entry.value)
    }
    return out
}
