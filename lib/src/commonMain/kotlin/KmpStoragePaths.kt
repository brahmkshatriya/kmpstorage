package dev.brahmkshatriya.kmpstorage

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal object KmpStoragePaths {
    fun sanitizeAppId(appId: String): String {
        val trimmed = appId.trim()
        require(trimmed.isNotEmpty()) { "appId must not be blank" }
        require('\u0000' !in trimmed) { "appId must not contain NUL bytes" }
        require('/' !in trimmed && '\\' !in trimmed) { "appId must not contain path separators" }
        require(trimmed != "." && trimmed != "..") { "appId must not be '.' or '..'" }
        return trimmed
    }

    fun sanitizeNamespace(namespace: String): String {
        val trimmed = namespace.trim()
        require(trimmed.isNotEmpty()) { "namespace must not be blank" }
        require('\u0000' !in trimmed) { "namespace must not contain NUL bytes" }
        val normalized = trimmed.replace('\\', '/')
        require(!normalized.startsWith('/')) { "namespace must be relative" }
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        require(segments.isNotEmpty()) { "namespace must contain at least one path segment" }
        require(segments.none { it == ".." }) { "namespace must not contain '..'" }
        return segments.joinToString("/")
    }

    fun sanitizeRelativePath(path: String): String {
        val segments = normalizeRelativeSegments(path, allowEmpty = false)
        return segments.joinToString("/")
    }

    fun sanitizeDirPath(dir: String): String {
        if (dir.isBlank()) return ""
        return normalizeRelativeSegments(dir, allowEmpty = true).joinToString("/")
    }

    fun joinRelative(prefix: String, path: String, allowEmpty: Boolean = false): String {
        val cleanPrefix = if (prefix.isBlank()) "" else sanitizeNamespace(prefix)
        val cleanPath = if (allowEmpty) sanitizeDirPath(path) else sanitizeRelativePath(path)
        return when {
            cleanPrefix.isEmpty() -> cleanPath
            cleanPath.isEmpty() -> cleanPrefix
            else -> "$cleanPrefix/$cleanPath"
        }
    }

    private fun normalizeRelativeSegments(raw: String, allowEmpty: Boolean): List<String> {
        require('\u0000' !in raw) { "storage path must not contain NUL bytes" }
        val normalized = raw.replace('\\', '/')
        require(!normalized.startsWith('/')) { "storage path must be relative: '$raw'" }
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        require(segments.none { it == ".." }) { "storage path must not escape root: '$raw'" }
        if (!allowEmpty) {
            require(segments.isNotEmpty()) { "storage path must not be blank" }
        }
        return segments
    }
}

@OptIn(ExperimentalAtomicApi::class)
internal fun <V> AtomicReference<Map<String, V>>.getOrCreateStore(
    key: String,
    factory: () -> V,
): V {
    load()[key]?.let { return it }
    val created = factory()
    while (true) {
        val current = load()
        current[key]?.let { return it }
        val next = LinkedHashMap(current)
        next[key] = created
        if (compareAndSet(current, next)) {
            return created
        }
    }
}
