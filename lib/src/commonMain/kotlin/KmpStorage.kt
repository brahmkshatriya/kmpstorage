package dev.brahmkshatriya.kmpstorage

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Storage lifecycle bucket for [KmpFileStorage] and [KmpAppDirs]. */
public enum class KmpStorageArea {
    Persistent,
    Cache,
    Temporary,
}

/** Platform standard directory roots (or relative OPFS prefixes on web targets). */
public data class KmpAppDirs(
    public val dataDir: String,
    public val cacheDir: String,
    public val tempDir: String,
    public val configDir: String,
) {
    /** Returns the directory path associated with [area]. */
    public fun dirFor(area: KmpStorageArea): String = when (area) {
        KmpStorageArea.Persistent -> dataDir
        KmpStorageArea.Cache -> cacheDir
        KmpStorageArea.Temporary -> tempDir
    }
}

/** Sandboxed area-based file storage. */
public interface KmpFileStorage {
    public suspend fun readBytes(area: KmpStorageArea, path: String): ByteArray?

    public suspend fun writeBytes(area: KmpStorageArea, path: String, bytes: ByteArray)

    public suspend fun delete(area: KmpStorageArea, path: String): Boolean

    public suspend fun exists(area: KmpStorageArea, path: String): Boolean

    public suspend fun list(area: KmpStorageArea, dir: String = ""): List<String>

    public suspend fun clear(area: KmpStorageArea)

    public suspend fun readText(area: KmpStorageArea, path: String): String? =
        readBytes(area, path)?.decodeToString()

    public suspend fun writeText(area: KmpStorageArea, path: String, text: String): Unit =
        writeBytes(area, path, text.encodeToByteArray())
}

/** Observable, namespaced key-value store. */
public interface KmpKeyValueStore {
    public suspend fun getString(key: String): String?

    public suspend fun putString(key: String, value: String)

    public suspend fun getAll(): Map<String, String>

    public suspend fun remove(key: String): Boolean

    public suspend fun clear()

    public fun observeAll(): Flow<Map<String, String>>

    public fun observeString(key: String): Flow<String?> =
        observeAll().map { it[key] }.distinctUntilChanged()

    public suspend fun getBoolean(key: String): Boolean? =
        getString(key)?.toBooleanStrictOrNull()

    public suspend fun putBoolean(key: String, value: Boolean): Unit =
        putString(key, value.toString())

    public suspend fun getInt(key: String): Int? =
        getString(key)?.toIntOrNull()

    public suspend fun putInt(key: String, value: Int): Unit =
        putString(key, value.toString())

    public suspend fun getLong(key: String): Long? =
        getString(key)?.toLongOrNull()

    public suspend fun putLong(key: String, value: Long): Unit =
        putString(key, value.toString())

    public suspend fun getDouble(key: String): Double? =
        getString(key)?.toDoubleOrNull()

    public suspend fun putDouble(key: String, value: Double): Unit =
        putString(key, value.toString())
}

/** Scoped, encrypted-at-rest credential store. */
public interface KmpSecureVault {
    public suspend fun get(scope: String, key: String): String?

    public suspend fun put(scope: String, key: String, value: String)

    public suspend fun remove(scope: String, key: String): Boolean

    public suspend fun clearScope(scope: String)
}

/** Unified handle for app directories, file storage, key-value stores, and secret vault. */
public interface KmpStorage {
    public val appId: String
    public val dirs: KmpAppDirs
    public val files: KmpFileStorage
    public val vault: KmpSecureVault

    public fun scopedFiles(namespace: String): KmpFileStorage

    public fun keyValue(namespace: String): KmpKeyValueStore
}

/** Creates the default platform-backed [KmpStorage] for [appId]. */
public expect fun createPlatformKmpStorage(appId: String): KmpStorage
