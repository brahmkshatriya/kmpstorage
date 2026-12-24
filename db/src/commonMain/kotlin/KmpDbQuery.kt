package dev.brahmkshatriya.kmpstorage.db

/** Sort direction for [KmpDbOrderBy]. */
public enum class KmpDbSortOrder {
    Asc,
    Desc,
}

/** Ordering clause applied to a [KmpDbQuery]. */
public data class KmpDbOrderBy(
    public val column: String,
    public val order: KmpDbSortOrder = KmpDbSortOrder.Asc,
)

/** Composable query predicate supported consistently across OS SQLite and browser IndexedDB. */
public sealed interface KmpDbPredicate {
    public data class Eq(public val column: String, public val value: Any) : KmpDbPredicate
    public data class Neq(public val column: String, public val value: Any) : KmpDbPredicate
    public data class Lt(public val column: String, public val value: Any) : KmpDbPredicate
    public data class Lte(public val column: String, public val value: Any) : KmpDbPredicate
    public data class Gt(public val column: String, public val value: Any) : KmpDbPredicate
    public data class Gte(public val column: String, public val value: Any) : KmpDbPredicate
    public data class IsNull(public val column: String) : KmpDbPredicate
    public data class IsNotNull(public val column: String) : KmpDbPredicate
    public data class In(public val column: String, public val values: List<Any>) : KmpDbPredicate
    public data class NotIn(public val column: String, public val values: List<Any>) : KmpDbPredicate
    public data class StartsWith(
        public val column: String,
        public val prefix: String,
        public val ignoreCase: Boolean = false,
    ) : KmpDbPredicate

    public data class Contains(
        public val column: String,
        public val substring: String,
        public val ignoreCase: Boolean = false,
    ) : KmpDbPredicate

    public data class And(public val predicates: List<KmpDbPredicate>) : KmpDbPredicate
    public data class Or(public val predicates: List<KmpDbPredicate>) : KmpDbPredicate
    public data class Not(public val predicate: KmpDbPredicate) : KmpDbPredicate
}

/** Structured table query specification. */
public data class KmpDbQuery(
    public val filter: KmpDbPredicate? = null,
    public val orderBy: List<KmpDbOrderBy> = emptyList(),
    public val limit: Int? = null,
    public val offset: Int? = null,
)

/** DSL builder for [KmpDbPredicate] expressions. Multiple clauses are implicitly combined with `AND`. */
public class KmpDbFilterBuilder {
    private val clauses = mutableListOf<KmpDbPredicate>()

    public infix fun String.eq(value: Any?) {
        if (value == null) {
            clauses.add(KmpDbPredicate.IsNull(this))
        } else {
            clauses.add(KmpDbPredicate.Eq(this, normalizeFilterArg(value)))
        }
    }

    public infix fun String.neq(value: Any?) {
        if (value == null) {
            clauses.add(KmpDbPredicate.IsNotNull(this))
        } else {
            clauses.add(KmpDbPredicate.Neq(this, normalizeFilterArg(value)))
        }
    }

    public infix fun String.lt(value: Any) {
        clauses.add(KmpDbPredicate.Lt(this, normalizeFilterArg(value)))
    }

    public infix fun String.lte(value: Any) {
        clauses.add(KmpDbPredicate.Lte(this, normalizeFilterArg(value)))
    }

    public infix fun String.gt(value: Any) {
        clauses.add(KmpDbPredicate.Gt(this, normalizeFilterArg(value)))
    }

    public infix fun String.gte(value: Any) {
        clauses.add(KmpDbPredicate.Gte(this, normalizeFilterArg(value)))
    }

    public fun String.isNull() {
        clauses.add(KmpDbPredicate.IsNull(this))
    }

    public fun String.isNotNull() {
        clauses.add(KmpDbPredicate.IsNotNull(this))
    }

    public infix fun String.isIn(values: Collection<Any>) {
        clauses.add(KmpDbPredicate.In(this, values.map(::normalizeFilterArg)))
    }

    public infix fun String.notIn(values: Collection<Any>) {
        clauses.add(KmpDbPredicate.NotIn(this, values.map(::normalizeFilterArg)))
    }

    public fun String.startsWith(prefix: String, ignoreCase: Boolean = false) {
        clauses.add(KmpDbPredicate.StartsWith(this, prefix, ignoreCase))
    }

    public fun String.contains(substring: String, ignoreCase: Boolean = false) {
        clauses.add(KmpDbPredicate.Contains(this, substring, ignoreCase))
    }

    public fun and(block: KmpDbFilterBuilder.() -> Unit) {
        val nested = KmpDbFilterBuilder().apply(block).build()
        if (nested != null) clauses.add(nested)
    }

    public fun or(block: KmpDbFilterBuilder.() -> Unit) {
        val sub = KmpDbFilterBuilder().apply(block).clauses
        when (sub.size) {
            0 -> Unit
            1 -> clauses.add(sub[0])
            else -> clauses.add(KmpDbPredicate.Or(sub.toList()))
        }
    }

    public fun not(block: KmpDbFilterBuilder.() -> Unit) {
        val nested = KmpDbFilterBuilder().apply(block).build()
        if (nested != null) clauses.add(KmpDbPredicate.Not(nested))
    }

    internal fun build(): KmpDbPredicate? = when (clauses.size) {
        0 -> null
        1 -> clauses[0]
        else -> KmpDbPredicate.And(clauses.toList())
    }
}

/** DSL builder for [KmpDbQuery]. */
public class KmpDbQueryBuilder {
    private var filter: KmpDbPredicate? = null
    private val orderings = mutableListOf<KmpDbOrderBy>()
    private var limitValue: Int? = null
    private var offsetValue: Int? = null

    public fun where(block: KmpDbFilterBuilder.() -> Unit) {
        val next = KmpDbFilterBuilder().apply(block).build() ?: return
        filter = when (val prev = filter) {
            null -> next
            else -> KmpDbPredicate.And(listOf(prev, next))
        }
    }

    public fun orderBy(column: String, order: KmpDbSortOrder = KmpDbSortOrder.Asc) {
        orderings.add(KmpDbOrderBy(column, order))
    }

    public fun limit(count: Int) {
        require(count >= 0) { "limit must be >= 0, got $count" }
        limitValue = count
    }

    public fun offset(count: Int) {
        require(count >= 0) { "offset must be >= 0, got $count" }
        offsetValue = count
    }

    internal fun build(): KmpDbQuery = KmpDbQuery(
        filter = filter,
        orderBy = orderings.toList(),
        limit = limitValue,
        offset = offsetValue,
    )
}

internal fun normalizeFilterArg(value: Any): Any =
    if (value is ByteArray) value.copyOf() else value

internal fun validateQuery(table: KmpDbTableSchema, query: KmpDbQuery) {
    query.filter?.let { validatePredicate(table, it) }
    for (order in query.orderBy) {
        table.requireColumn(order.column)
    }
}

internal fun validatePredicate(table: KmpDbTableSchema, predicate: KmpDbPredicate) {
    when (predicate) {
        is KmpDbPredicate.Eq -> table.requireColumn(predicate.column)
        is KmpDbPredicate.Neq -> table.requireColumn(predicate.column)
        is KmpDbPredicate.Lt -> table.requireColumn(predicate.column)
        is KmpDbPredicate.Lte -> table.requireColumn(predicate.column)
        is KmpDbPredicate.Gt -> table.requireColumn(predicate.column)
        is KmpDbPredicate.Gte -> table.requireColumn(predicate.column)
        is KmpDbPredicate.IsNull -> table.requireColumn(predicate.column)
        is KmpDbPredicate.IsNotNull -> table.requireColumn(predicate.column)
        is KmpDbPredicate.In -> table.requireColumn(predicate.column)
        is KmpDbPredicate.NotIn -> table.requireColumn(predicate.column)
        is KmpDbPredicate.StartsWith -> table.requireColumn(predicate.column)
        is KmpDbPredicate.Contains -> table.requireColumn(predicate.column)
        is KmpDbPredicate.And -> predicate.predicates.forEach { validatePredicate(table, it) }
        is KmpDbPredicate.Or -> predicate.predicates.forEach { validatePredicate(table, it) }
        is KmpDbPredicate.Not -> validatePredicate(table, predicate.predicate)
    }
}

internal fun matchesPredicate(row: Map<String, Any?>, predicate: KmpDbPredicate?): Boolean {
    if (predicate == null) return true
    return when (predicate) {
        is KmpDbPredicate.Eq -> valuesEqual(row[predicate.column], predicate.value)
        is KmpDbPredicate.Neq -> row[predicate.column] != null && !valuesEqual(row[predicate.column], predicate.value)
        is KmpDbPredicate.Lt -> compareNonNull(row[predicate.column], predicate.value)?.let { it < 0 } ?: false
        is KmpDbPredicate.Lte -> compareNonNull(row[predicate.column], predicate.value)?.let { it <= 0 } ?: false
        is KmpDbPredicate.Gt -> compareNonNull(row[predicate.column], predicate.value)?.let { it > 0 } ?: false
        is KmpDbPredicate.Gte -> compareNonNull(row[predicate.column], predicate.value)?.let { it >= 0 } ?: false
        is KmpDbPredicate.IsNull -> row[predicate.column] == null
        is KmpDbPredicate.IsNotNull -> row[predicate.column] != null
        is KmpDbPredicate.In -> predicate.values.any { valuesEqual(row[predicate.column], it) }
        is KmpDbPredicate.NotIn -> {
            val cell = row[predicate.column]
            cell != null && predicate.values.none { valuesEqual(cell, it) }
        }
        is KmpDbPredicate.StartsWith -> {
            val text = row[predicate.column] as? String ?: return false
            text.startsWith(predicate.prefix, ignoreCase = predicate.ignoreCase)
        }
        is KmpDbPredicate.Contains -> {
            val text = row[predicate.column] as? String ?: return false
            text.contains(predicate.substring, ignoreCase = predicate.ignoreCase)
        }
        is KmpDbPredicate.And -> predicate.predicates.all { matchesPredicate(row, it) }
        is KmpDbPredicate.Or -> predicate.predicates.any { matchesPredicate(row, it) }
        is KmpDbPredicate.Not -> !matchesPredicate(row, predicate.predicate)
    }
}

internal fun compareRows(a: Map<String, Any?>, b: Map<String, Any?>, orderBy: List<KmpDbOrderBy>): Int {
    for (spec in orderBy) {
        val cmp = compareNullable(a[spec.column], b[spec.column])
        if (cmp != 0) {
            return if (spec.order == KmpDbSortOrder.Asc) cmp else -cmp
        }
    }
    return 0
}

private fun valuesEqual(a: Any?, b: Any?): Boolean {
    if (a == null || b == null) return a == null && b == null
    if (a is ByteArray && b is ByteArray) return a.contentEquals(b)
    if (a is Boolean && b is Number) return (if (a) 1L else 0L) == b.toLong()
    if (a is Number && b is Boolean) return a.toLong() == (if (b) 1L else 0L)
    if (a is Number && b is Number) {
        return if (a is Double || a is Float || b is Double || b is Float) {
            a.toDouble() == b.toDouble()
        } else {
            a.toLong() == b.toLong()
        }
    }
    return a == b
}

private fun compareNonNull(a: Any?, b: Any?): Int? {
    if (a == null || b == null) return null
    return compareNullable(a, b)
}

private fun compareNullable(a: Any?, b: Any?): Int {
    if (a == null && b == null) return 0
    if (a == null) return -1
    if (b == null) return 1
    if (a is Boolean && b is Boolean) return a.compareTo(b)
    if (a is Boolean && b is Number) return (if (a) 1L else 0L).compareTo(b.toLong())
    if (a is Number && b is Boolean) return a.toLong().compareTo(if (b) 1L else 0L)
    if (a is Number && b is Number) {
        return if (a is Double || a is Float || b is Double || b is Float) {
            a.toDouble().compareTo(b.toDouble())
        } else {
            a.toLong().compareTo(b.toLong())
        }
    }
    if (a is String && b is String) return a.compareTo(b)
    if (a is ByteArray && b is ByteArray) return compareByteArrays(a, b)
    return a.toString().compareTo(b.toString())
}

private fun compareByteArrays(a: ByteArray, b: ByteArray): Int {
    val minLen = minOf(a.size, b.size)
    for (i in 0 until minLen) {
        val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return a.size - b.size
}
