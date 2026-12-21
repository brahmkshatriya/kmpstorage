@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmpstorage

import dev.brahmkshatriya.kmpstorage.linux.interop.kmpstorage_libsecret_clear_scope
import dev.brahmkshatriya.kmpstorage.linux.interop.kmpstorage_libsecret_free_string
import dev.brahmkshatriya.kmpstorage.linux.interop.kmpstorage_libsecret_get
import dev.brahmkshatriya.kmpstorage.linux.interop.kmpstorage_libsecret_is_available
import dev.brahmkshatriya.kmpstorage.linux.interop.kmpstorage_libsecret_put
import dev.brahmkshatriya.kmpstorage.linux.interop.kmpstorage_libsecret_remove
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import platform.posix.chmod
import platform.posix.getenv

private fun envOrNull(name: String): String? =
    getenv(name)?.toKString()?.takeIf { it.isNotBlank() }

private fun resolveLinuxAppDirs(appId: String): KmpAppDirs {
    val cleanId = KmpStoragePaths.sanitizeAppId(appId)
    val home = envOrNull("HOME") ?: "."
    val dataHome = (envOrNull("XDG_DATA_HOME") ?: "$home/.local/share").trimEnd('/')
    val cacheHome = (envOrNull("XDG_CACHE_HOME") ?: "$home/.cache").trimEnd('/')
    val configHome = (envOrNull("XDG_CONFIG_HOME") ?: "$home/.config").trimEnd('/')
    val tempHome = (envOrNull("TMPDIR") ?: "/tmp").trimEnd('/')
    return KmpAppDirs(
        dataDir = "$dataHome/$cleanId",
        cacheDir = "$cacheHome/$cleanId",
        tempDir = "$tempHome/$cleanId",
        configDir = "$configHome/$cleanId",
    )
}

internal fun isLinuxLibSecretAvailable(): Boolean = kmpstorage_libsecret_is_available() == 1

internal class LibSecretKmpSecureVault(
    private val appId: String,
) : KmpSecureVault {
    private val lock = Mutex()

    private fun readAndFreeError(errVar: CPointerVar<ByteVar>): String {
        val ptr = errVar.value
        val msg = ptr?.toKString() ?: "libsecret operation failed"
        if (ptr != null) {
            kmpstorage_libsecret_free_string(ptr)
            errVar.value = null
        }
        return msg
    }

    override suspend fun get(scope: String, key: String): String? = lock.withLock {
        memScoped {
            val outVal = alloc<CPointerVar<ByteVar>>()
            val outErr = alloc<CPointerVar<ByteVar>>()
            val rc = kmpstorage_libsecret_get(appId, scope, key, outVal.ptr, outErr.ptr)
            try {
                if (rc < 0) error(readAndFreeError(outErr))
                if (rc == 0) null else outVal.value?.toKString()
            } finally {
                outVal.value?.let { kmpstorage_libsecret_free_string(it) }
                outErr.value?.let { kmpstorage_libsecret_free_string(it) }
            }
        }
    }

    override suspend fun put(scope: String, key: String, value: String) {
        lock.withLock {
            memScoped {
                val outErr = alloc<CPointerVar<ByteVar>>()
                val label = "KmpStorage ($appId): $scope/$key"
                val rc = kmpstorage_libsecret_put(appId, scope, key, label, value, outErr.ptr)
                try {
                    if (rc != 1) error(readAndFreeError(outErr))
                } finally {
                    outErr.value?.let { kmpstorage_libsecret_free_string(it) }
                }
            }
        }
    }

    override suspend fun remove(scope: String, key: String): Boolean = lock.withLock {
        memScoped {
            val outErr = alloc<CPointerVar<ByteVar>>()
            val rc = kmpstorage_libsecret_remove(appId, scope, key, outErr.ptr)
            try {
                if (rc < 0) error(readAndFreeError(outErr))
                rc == 1
            } finally {
                outErr.value?.let { kmpstorage_libsecret_free_string(it) }
            }
        }
    }

    override suspend fun clearScope(scope: String) {
        lock.withLock {
            memScoped {
                val outErr = alloc<CPointerVar<ByteVar>>()
                val rc = kmpstorage_libsecret_clear_scope(appId, scope, outErr.ptr)
                try {
                    if (rc < 0) error(readAndFreeError(outErr))
                } finally {
                    outErr.value?.let { kmpstorage_libsecret_free_string(it) }
                }
            }
        }
    }
}

private class LinuxAesGcmVaultCipher(
    private val keyDirPath: String,
) : KmpVaultCipher {
    private val lock = Mutex()
    private val aesGcm = CryptographyProvider.Default.get(AES.GCM)

    private suspend fun ensureKey(): AES.GCM.Key {
        val dirPath = Path(keyDirPath)
        SystemFileSystem.createDirectories(dirPath, mustCreate = false)
        chmod(keyDirPath, 448u) // 0700

        val keyPathStr = "$keyDirPath/master.key"
        val keyPath = Path(keyPathStr)
        val rawBytes = if (SystemFileSystem.exists(keyPath)) {
            val existing = SystemFileSystem.source(keyPath).buffered().use { it.readByteArray() }
            if (existing.size == 32) {
                existing
            } else {
                generateAndWriteKey(keyPathStr, keyPath)
            }
        } else {
            generateAndWriteKey(keyPathStr, keyPath)
        }
        return aesGcm.keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, rawBytes)
    }

    private fun generateAndWriteKey(keyPathStr: String, keyPath: Path): ByteArray {
        val raw = CryptographyRandom.nextBytes(32)
        val tmpStr = "$keyDirPath/.master.key.tmp"
        val tmpPath = Path(tmpStr)
        SystemFileSystem.sink(tmpPath, append = false).buffered().use { it.write(raw) }
        chmod(tmpStr, 384u) // 0600
        SystemFileSystem.atomicMove(tmpPath, keyPath)
        chmod(keyPathStr, 384u) // 0600
        return raw
    }

    override suspend fun encrypt(plaintext: ByteArray): ByteArray = lock.withLock {
        val key = ensureKey()
        val encrypted = key.cipher().encrypt(plaintext)
        MAGIC + encrypted
    }

    override suspend fun decrypt(ciphertext: ByteArray): ByteArray = lock.withLock {
        require(ciphertext.size > MAGIC.size) { "Encrypted vault payload is truncated" }
        for (i in MAGIC.indices) {
            require(ciphertext[i] == MAGIC[i]) { "Unsupported kmpstorage vault format header" }
        }
        val payload = ciphertext.copyOfRange(MAGIC.size, ciphertext.size)
        ensureKey().cipher().decrypt(payload)
    }

    private companion object {
        val MAGIC = byteArrayOf('K'.code.toByte(), 'V'.code.toByte(), 'L'.code.toByte(), '1'.code.toByte())
    }
}

internal actual fun createDirectorySecureVault(
    appId: String,
    vaultFiles: KmpFileStorage,
    vaultDirPath: String,
): KmpSecureVault = EncryptedFileKmpSecureVault(
    files = vaultFiles,
    relativePath = "credentials.enc",
    cipher = LinuxAesGcmVaultCipher(vaultDirPath),
)

public actual fun createPlatformKmpStorage(appId: String): KmpStorage {
    val cleanId = KmpStoragePaths.sanitizeAppId(appId)
    val dirs = resolveLinuxAppDirs(cleanId)
    return createFileSystemKmpStorage(cleanId, dirs) { vaultFiles, vaultDirPath ->
        if (isLinuxLibSecretAvailable()) {
            LibSecretKmpSecureVault(cleanId)
        } else {
            EncryptedFileKmpSecureVault(
                files = vaultFiles,
                relativePath = "credentials.enc",
                cipher = LinuxAesGcmVaultCipher(vaultDirPath),
            )
        }
    }
}
