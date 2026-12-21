package dev.brahmkshatriya.kmpstorage

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class StorageMutationEvent(
    val area: KmpStorageArea,
    val path: String? = null,
    val clearedPrefix: String? = null,
)

internal fun StorageMutationEvent.toDirectoryChangeOrNull(
    targetArea: KmpStorageArea,
    cleanDir: String,
): KmpDirectoryChange? {
    if (area != targetArea) return null
    val dirPrefix = if (cleanDir.isEmpty()) "" else "$cleanDir/"
    val changedPath = path
    if (changedPath != null) {
        if (changedPath == cleanDir) return KmpDirectoryChange(directory = cleanDir, entryName = null)
        if (!changedPath.startsWith(dirPrefix)) return null
        val relative = changedPath.removePrefix(dirPrefix)
        val entry = relative.substringBefore('/').takeIf { it.isNotEmpty() }
        return KmpDirectoryChange(directory = cleanDir, entryName = entry)
    }
    val cleared = clearedPrefix ?: return null
    val overlaps = cleared.isEmpty() || dirPrefix.startsWith(cleared) || cleared.startsWith(dirPrefix)
    return if (overlaps) KmpDirectoryChange(directory = cleanDir, entryName = null) else null
}

/** In-memory [KmpFileStorage] implementation intended for tests and ephemeral hosts. */
public class InMemoryKmpFileStorage private constructor(
    private val prefix: String,
    private val lock: Mutex,
    private val entries: MutableMap<Pair<KmpStorageArea, String>, ByteArray>,
    private val mutations: MutableSharedFlow<StorageMutationEvent>,
) : KmpFileStorage {
    public constructor() : this(
        prefix = "",
        lock = Mutex(),
        entries = linkedMapOf(),
        mutations = MutableSharedFlow(
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        ),
    )

    internal fun scoped(namespace: String): InMemoryKmpFileStorage = InMemoryKmpFileStorage(
        prefix = KmpStoragePaths.joinRelative(prefix, KmpStoragePaths.sanitizeNamespace(namespace), allowEmpty = false),
        lock = lock,
        entries = entries,
        mutations = mutations,
    )

    override suspend fun readBytes(area: KmpStorageArea, path: String): ByteArray? {
        val key = area to KmpStoragePaths.joinRelative(prefix, path)
        return lock.withLock { entries[key]?.copyOf() }
    }

    override suspend fun writeBytes(area: KmpStorageArea, path: String, bytes: ByteArray) {
        val clean = KmpStoragePaths.joinRelative(prefix, path)
        val key = area to clean
        lock.withLock { entries[key] = bytes.copyOf() }
        mutations.tryEmit(StorageMutationEvent(area = area, path = clean))
    }

    override suspend fun delete(area: KmpStorageArea, path: String): Boolean {
        val clean = KmpStoragePaths.joinRelative(prefix, path)
        val removed = lock.withLock {
            if (entries.remove(area to clean) != null) {
                return@withLock true
            }
            val dirPrefix = "$clean/"
            val toRemove = entries.keys.filter { it.first == area && it.second.startsWith(dirPrefix) }
            toRemove.forEach { entries.remove(it) }
            toRemove.isNotEmpty()
        }
        if (removed) {
            mutations.tryEmit(StorageMutationEvent(area = area, path = clean))
        }
        return removed
    }

    override suspend fun exists(area: KmpStorageArea, path: String): Boolean {
        val clean = KmpStoragePaths.joinRelative(prefix, path)
        return lock.withLock {
            if ((area to clean) in entries) return@withLock true
            val dirPrefix = "$clean/"
            entries.keys.any { it.first == area && it.second.startsWith(dirPrefix) }
        }
    }

    override suspend fun list(area: KmpStorageArea, dir: String): List<String> {
        val cleanDir = KmpStoragePaths.joinRelative(prefix, dir, allowEmpty = true)
        val dirPrefix = if (cleanDir.isEmpty()) "" else "$cleanDir/"
        return lock.withLock {
            entries.keys
                .asSequence()
                .filter { it.first == area && it.second.startsWith(dirPrefix) }
                .map { it.second.removePrefix(dirPrefix).substringBefore('/') }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .toList()
        }
    }

    override suspend fun clear(area: KmpStorageArea) {
        val dirPrefix = if (prefix.isEmpty()) "" else "$prefix/"
        val removedAny = lock.withLock {
            val toRemove = entries.keys.filter {
                it.first == area && (dirPrefix.isEmpty() || it.second.startsWith(dirPrefix))
            }
            toRemove.forEach { entries.remove(it) }
            toRemove.isNotEmpty()
        }
        if (removedAny) {
            mutations.tryEmit(StorageMutationEvent(area = area, clearedPrefix = dirPrefix))
        }
    }

    override fun observeChanges(area: KmpStorageArea, dir: String): Flow<KmpDirectoryChange> {
        val cleanDir = KmpStoragePaths.joinRelative(prefix, dir, allowEmpty = true)
        return mutations.mapNotNull { it.toDirectoryChangeOrNull(area, cleanDir) }
    }
}

/** In-memory [KmpKeyValueStore] implementation with [Flow] observation. */
public class InMemoryKmpKeyValueStore : KmpKeyValueStore {
    private val lock = Mutex()
    private val state = MutableStateFlow<Map<String, String>>(emptyMap())

    override suspend fun getString(key: String): String? = lock.withLock { state.value[key] }

    override suspend fun putString(key: String, value: String) {
        lock.withLock {
            if (state.value[key] == value) return
            val updated = state.value.toMutableMap()
            updated[key] = value
            state.value = updated
        }
    }

    override suspend fun getAll(): Map<String, String> = lock.withLock { state.value }

    override suspend fun remove(key: String): Boolean = lock.withLock {
        if (key !in state.value) return false
        val updated = state.value.toMutableMap()
        updated.remove(key)
        state.value = updated
        true
    }

    override suspend fun clear() {
        lock.withLock {
            state.value = emptyMap()
        }
    }

    override fun observeAll(): Flow<Map<String, String>> = state.asStateFlow()
}

/** In-memory [KmpSecureVault] implementation intended for tests and ephemeral hosts. */
public class InMemoryKmpSecureVault : KmpSecureVault {
    private val lock = Mutex()
    private val scopes = linkedMapOf<String, MutableMap<String, String>>()

    override suspend fun get(scope: String, key: String): String? = lock.withLock {
        scopes[scope]?.get(key)
    }

    override suspend fun put(scope: String, key: String, value: String) {
        lock.withLock {
            scopes.getOrPut(scope) { linkedMapOf() }[key] = value
        }
    }

    override suspend fun remove(scope: String, key: String): Boolean = lock.withLock {
        val map = scopes[scope] ?: return false
        val removed = map.remove(key) != null
        if (map.isEmpty()) {
            scopes.remove(scope)
        }
        removed
    }

    override suspend fun clearScope(scope: String) {
        lock.withLock {
            scopes.remove(scope)
        }
    }
}

/** Complete in-memory [KmpStorage] implementation for unit tests and previews. */
@OptIn(ExperimentalAtomicApi::class)
public class InMemoryKmpStorage(
    appId: String = "in-memory",
) : KmpStorage {
    override val appId: String = KmpStoragePaths.sanitizeAppId(appId)
    override val dirs: KmpAppDirs = KmpAppDirs(
        dataDir = "mem://$appId/data",
        cacheDir = "mem://$appId/cache",
        tempDir = "mem://$appId/tmp",
        configDir = "mem://$appId/config",
    )
    private val rootFiles = InMemoryKmpFileStorage()
    override val files: KmpFileStorage = rootFiles.scoped("files")
    override val vault: KmpSecureVault = InMemoryKmpSecureVault()

    private val kvStores = AtomicReference<Map<String, InMemoryKmpKeyValueStore>>(emptyMap())

    override fun scopedFiles(namespace: String): KmpFileStorage =
        rootFiles.scoped("files/${KmpStoragePaths.sanitizeNamespace(namespace)}")

    override fun keyValue(namespace: String): KmpKeyValueStore {
        val clean = KmpStoragePaths.sanitizeNamespace(namespace)
        return kvStores.getOrCreateStore(clean) { InMemoryKmpKeyValueStore() }
    }
}
