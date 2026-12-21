package dev.brahmkshatriya.kmpstorage

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

internal const val KMP_STORAGE_TEMP_FILE_PREFIX: String = ".kmpstorage.tmp."

internal fun normalizeWatchDirectoryPath(path: String): String? {
    val trimmed = path.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed == "/") return "/"
    if (trimmed.length == 3 && trimmed[1] == ':' && (trimmed[2] == '\\' || trimmed[2] == '/')) {
        return trimmed
    }
    val stripped = trimmed.trimEnd('/', '\\')
    return stripped.ifEmpty { "/" }
}

internal fun isExistingDirectory(path: String): Boolean {
    val fsPath = try {
        Path(path)
    } catch (_: Throwable) {
        return false
    }
    return SystemFileSystem.metadataOrNull(fsPath)?.isDirectory == true
}

internal fun nearestExistingDirectory(path: String): String? {
    var current = normalizeWatchDirectoryPath(path) ?: return null
    while (true) {
        if (isExistingDirectory(current)) return current
        if (current == "/") return null
        if (current.length == 3 && current[1] == ':' && (current[2] == '\\' || current[2] == '/')) {
            return null
        }
        val lastSlash = maxOf(current.lastIndexOf('/'), current.lastIndexOf('\\'))
        if (lastSlash < 0) return null
        if (lastSlash == 0) return if (isExistingDirectory("/")) "/" else null
        if (lastSlash == 2 && current[1] == ':') {
            val root = current.substring(0, 3)
            return if (isExistingDirectory(root)) root else null
        }
        current = current.substring(0, lastSlash)
    }
}

internal class FileSystemKmpFileStorage(
    private val dirs: KmpAppDirs,
    private val prefix: String = "",
    private val lock: Mutex = Mutex(),
) : KmpFileStorage {
    private fun resolveBasePath(area: KmpStorageArea, relative: String): Path {
        val root = dirs.dirFor(area)
        return if (relative.isEmpty()) Path(root) else Path(root, relative)
    }

    private fun resolvePath(area: KmpStorageArea, path: String, allowEmpty: Boolean = false): Path {
        val clean = KmpStoragePaths.joinRelative(prefix, path, allowEmpty = allowEmpty)
        return resolveBasePath(area, clean)
    }

    override suspend fun readBytes(area: KmpStorageArea, path: String): ByteArray? = lock.withLock {
        val target = resolvePath(area, path)
        if (!SystemFileSystem.exists(target)) return@withLock null
        val metadata = SystemFileSystem.metadataOrNull(target) ?: return@withLock null
        if (!metadata.isRegularFile) return@withLock null
        SystemFileSystem.source(target).buffered().use { it.readByteArray() }
    }

    override suspend fun writeBytes(area: KmpStorageArea, path: String, bytes: ByteArray) {
        lock.withLock {
            val target = resolvePath(area, path)
            val parent = target.parent ?: Path(dirs.dirFor(area))
            SystemFileSystem.createDirectories(parent, mustCreate = false)
            val tmp = Path(parent, "$KMP_STORAGE_TEMP_FILE_PREFIX${target.name}")
            try {
                SystemFileSystem.sink(tmp, append = false).buffered().use { it.write(bytes) }
                SystemFileSystem.atomicMove(tmp, target)
            } catch (error: Throwable) {
                try {
                    SystemFileSystem.delete(tmp, mustExist = false)
                } catch (_: Throwable) {
                }
                throw error
            }
        }
    }

    override suspend fun delete(area: KmpStorageArea, path: String): Boolean = lock.withLock {
        val target = resolvePath(area, path)
        deleteRecursively(target)
    }

    override suspend fun exists(area: KmpStorageArea, path: String): Boolean = lock.withLock {
        SystemFileSystem.exists(resolvePath(area, path))
    }

    override suspend fun list(area: KmpStorageArea, dir: String): List<String> = lock.withLock {
        val targetDir = resolvePath(area, dir, allowEmpty = true)
        if (!SystemFileSystem.exists(targetDir)) return@withLock emptyList()
        val metadata = SystemFileSystem.metadataOrNull(targetDir) ?: return@withLock emptyList()
        if (!metadata.isDirectory) return@withLock emptyList()
        SystemFileSystem.list(targetDir)
            .map { it.name }
            .filter { !it.startsWith(KMP_STORAGE_TEMP_FILE_PREFIX) }
            .sorted()
    }

    override suspend fun clear(area: KmpStorageArea) {
        lock.withLock {
            val base = if (prefix.isEmpty()) Path(dirs.dirFor(area)) else resolveBasePath(area, prefix)
            if (!SystemFileSystem.exists(base)) return@withLock
            val metadata = SystemFileSystem.metadataOrNull(base) ?: return@withLock
            if (metadata.isDirectory) {
                for (child in SystemFileSystem.list(base)) {
                    deleteRecursively(child)
                }
            } else {
                SystemFileSystem.delete(base, mustExist = false)
            }
        }
    }

    override fun observeChanges(area: KmpStorageArea, dir: String): Flow<KmpDirectoryChange> {
        val targetDir = resolvePath(area, dir, allowEmpty = true)
        return observeDirectoryChanges(targetDir.toString())
    }

    private fun deleteRecursively(path: Path): Boolean {
        if (!SystemFileSystem.exists(path)) return false
        val metadata = SystemFileSystem.metadataOrNull(path)
        if (metadata?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) {
                deleteRecursively(child)
            }
        }
        SystemFileSystem.delete(path, mustExist = false)
        return true
    }
}

@OptIn(ExperimentalAtomicApi::class)
internal class FileSystemKmpStorage(
    override val appId: String,
    override val dirs: KmpAppDirs,
    override val vault: KmpSecureVault,
) : KmpStorage {
    private val sharedLock = Mutex()
    override val files: KmpFileStorage = FileSystemKmpFileStorage(dirs = dirs, prefix = "files", lock = sharedLock)
    private val kvStorage = FileSystemKmpFileStorage(dirs = dirs, prefix = "kv", lock = sharedLock)
    private val kvStores = AtomicReference<Map<String, FileBackedKmpKeyValueStore>>(emptyMap())

    override fun scopedFiles(namespace: String): KmpFileStorage {
        val clean = KmpStoragePaths.sanitizeNamespace(namespace)
        return FileSystemKmpFileStorage(dirs = dirs, prefix = "files/$clean", lock = sharedLock)
    }

    override fun keyValue(namespace: String): KmpKeyValueStore {
        val clean = KmpStoragePaths.sanitizeNamespace(namespace).replace('/', '_')
        return kvStores.getOrCreateStore(clean) {
            FileBackedKmpKeyValueStore(kvStorage, "$clean.json")
        }
    }
}

internal expect fun createDirectorySecureVault(
    appId: String,
    vaultFiles: KmpFileStorage,
    vaultDirPath: String,
): KmpSecureVault

/**
 * Creates a [KmpStorage] instance rooted at [rootDir], intended for tests, portable installations,
 * and custom storage directories across file-system targets (JVM, Android, Linux, Windows, Apple).
 */
public fun createDirectoryKmpStorage(appId: String, rootDir: String): KmpStorage {
    val cleanId = KmpStoragePaths.sanitizeAppId(appId)
    val base = rootDir.trimEnd('/', '\\').ifEmpty { "." }
    val dirs = KmpAppDirs(
        dataDir = "$base/data",
        cacheDir = "$base/cache",
        tempDir = "$base/tmp",
        configDir = "$base/config",
    )
    val vaultFiles = FileSystemKmpFileStorage(dirs = dirs, prefix = "vault")
    val vault = createDirectorySecureVault(cleanId, vaultFiles, "${dirs.dataDir}/vault")
    return FileSystemKmpStorage(cleanId, dirs, vault)
}

internal fun createFileSystemKmpStorage(
    appId: String,
    dirs: KmpAppDirs,
    vaultFactory: (vaultFiles: KmpFileStorage, vaultDirPath: String) -> KmpSecureVault,
): KmpStorage {
    val cleanId = KmpStoragePaths.sanitizeAppId(appId)
    val vaultFiles = FileSystemKmpFileStorage(dirs = dirs, prefix = "vault")
    val vault = vaultFactory(vaultFiles, "${dirs.dataDir}/vault")
    return FileSystemKmpStorage(cleanId, dirs, vault)
}

internal object VaultBinaryEnvelope {
    private val MAGIC = byteArrayOf('K'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte(), 0)
    const val IV_SIZE = 12

    class Unpacked(
        val iv: ByteArray,
        val payload: ByteArray,
    )

    fun pack(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        require(iv.size == IV_SIZE) { "Expected $IV_SIZE-byte GCM IV" }
        return MAGIC + iv + ciphertext
    }

    fun unpack(blob: ByteArray): Unpacked {
        require(blob.size > MAGIC.size + IV_SIZE) { "Encrypted vault payload is truncated" }
        for (i in MAGIC.indices) {
            require(blob[i] == MAGIC[i]) { "Unsupported kmpstorage vault format header" }
        }
        val iv = blob.copyOfRange(MAGIC.size, MAGIC.size + IV_SIZE)
        val ciphertext = blob.copyOfRange(MAGIC.size + IV_SIZE, blob.size)
        return Unpacked(iv, ciphertext)
    }
}
