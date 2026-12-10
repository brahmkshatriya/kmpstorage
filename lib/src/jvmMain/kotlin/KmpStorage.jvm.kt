package dev.brahmkshatriya.kmpstorage

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private fun isLinuxJvmHost(): Boolean =
    "linux" in System.getProperty("os.name", "").lowercase()

internal object JvmLibSecretNative {
    private val loaded: Boolean by lazy {
        if (!isLinuxJvmHost()) return@lazy false
        val arch = if (System.getProperty("os.arch", "").lowercase() in setOf("aarch64", "arm64")) {
            "aarch64"
        } else {
            "x86_64"
        }
        val resourcePath = "/native/linux-$arch/libkmpstorage_libsecret.so"
        val stream = JvmLibSecretNative::class.java.getResourceAsStream(resourcePath) ?: return@lazy false
        try {
            val tmpFile = Files.createTempFile("kmpstorage-libsecret-", ".so").toFile()
            tmpFile.deleteOnExit()
            stream.use { input ->
                tmpFile.outputStream().use { output -> input.copyTo(output) }
            }
            @Suppress("UnsafeDynamicallyLoadedCode")
            System.load(tmpFile.absolutePath)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun isLibSecretAvailable(): Boolean = loaded && try {
        nativeIsAvailable()
    } catch (_: Throwable) {
        false
    }

    @JvmStatic
    external fun nativeIsAvailable(): Boolean

    @JvmStatic
    external fun nativeGet(app: String, scope: String, key: String): String?

    @JvmStatic
    external fun nativePut(app: String, scope: String, key: String, label: String, value: String)

    @JvmStatic
    external fun nativeRemove(app: String, scope: String, key: String): Boolean

    @JvmStatic
    external fun nativeClearScope(app: String, scope: String)
}

internal class JvmLibSecretKmpSecureVault(
    private val appId: String,
) : KmpSecureVault {
    private val lock = Mutex()

    override suspend fun get(scope: String, key: String): String? = lock.withLock {
        JvmLibSecretNative.nativeGet(appId, scope, key)
    }

    override suspend fun put(scope: String, key: String, value: String) {
        lock.withLock {
            JvmLibSecretNative.nativePut(appId, scope, key, "KmpStorage ($appId): $scope/$key", value)
        }
    }

    override suspend fun remove(scope: String, key: String): Boolean = lock.withLock {
        JvmLibSecretNative.nativeRemove(appId, scope, key)
    }

    override suspend fun clearScope(scope: String) {
        lock.withLock {
            JvmLibSecretNative.nativeClearScope(appId, scope)
        }
    }
}

private fun resolveJvmAppDirs(appId: String): KmpAppDirs {
    val cleanId = KmpStoragePaths.sanitizeAppId(appId)
    val os = System.getProperty("os.name", "").lowercase()
    val home = System.getProperty("user.home", ".")
    val tmpBase = System.getProperty("java.io.tmpdir", "/tmp").trimEnd('/', '\\')
    return when {
        "win" in os -> {
            val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                ?: "$home\\AppData\\Local"
            val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() } ?: localAppData
            KmpAppDirs(
                dataDir = "$localAppData\\$cleanId\\data",
                cacheDir = "$localAppData\\$cleanId\\cache",
                tempDir = "$tmpBase\\$cleanId",
                configDir = "$appData\\$cleanId\\config",
            )
        }
        "mac" in os -> KmpAppDirs(
            dataDir = "$home/Library/Application Support/$cleanId",
            cacheDir = "$home/Library/Caches/$cleanId",
            tempDir = "$tmpBase/$cleanId",
            configDir = "$home/Library/Application Support/$cleanId/config",
        )
        else -> {
            val dataHome = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share"
            val cacheHome = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.cache"
            val configHome = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.config"
            KmpAppDirs(
                dataDir = "${dataHome.trimEnd('/')}/$cleanId",
                cacheDir = "${cacheHome.trimEnd('/')}/$cleanId",
                tempDir = "$tmpBase/$cleanId",
                configDir = "${configHome.trimEnd('/')}/$cleanId",
            )
        }
    }
}

internal class JvmAesGcmVaultCipher(
    private val keyDirPath: String,
) : KmpVaultCipher {
    private val lock = Mutex()
    private val random = SecureRandom()

    private fun ensureKey(): SecretKey {
        val dir = File(keyDirPath)
        if (!dir.exists()) {
            dir.mkdirs()
            try {
                Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------"))
            } catch (_: UnsupportedOperationException) {
            }
        }
        val keyFile = File(dir, "master.key")
        if (keyFile.isFile) {
            val bytes = keyFile.readBytes()
            if (bytes.size == 32) {
                return SecretKeySpec(bytes, "AES")
            }
        }
        val raw = ByteArray(32)
        random.nextBytes(raw)
        val tmp = File(dir, ".master.key.tmp")
        tmp.writeBytes(raw)
        runCatching {
            Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------"))
        }.onFailure {
            tmp.setReadable(false, false)
            tmp.setWritable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(true, true)
        }
        if (!tmp.renameTo(keyFile)) {
            keyFile.writeBytes(raw)
            tmp.delete()
        }
        runCatching {
            Files.setPosixFilePermissions(keyFile.toPath(), PosixFilePermissions.fromString("rw-------"))
        }.onFailure {
            keyFile.setReadable(false, false)
            keyFile.setWritable(false, false)
            keyFile.setReadable(true, true)
            keyFile.setWritable(true, true)
        }
        return SecretKeySpec(raw, "AES")
    }

    override suspend fun encrypt(plaintext: ByteArray): ByteArray = lock.withLock {
        val key = ensureKey()
        val iv = ByteArray(VaultBinaryEnvelope.IV_SIZE)
        random.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext)
        VaultBinaryEnvelope.pack(iv, ciphertext)
    }

    override suspend fun decrypt(ciphertext: ByteArray): ByteArray = lock.withLock {
        val unpacked = VaultBinaryEnvelope.unpack(ciphertext)
        val key = ensureKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, unpacked.iv))
        cipher.doFinal(unpacked.payload)
    }
}

internal actual fun createDirectorySecureVault(
    appId: String,
    vaultFiles: KmpFileStorage,
    vaultDirPath: String,
): KmpSecureVault = EncryptedFileKmpSecureVault(
    files = vaultFiles,
    relativePath = "credentials.enc",
    cipher = JvmAesGcmVaultCipher(vaultDirPath),
)

public actual fun createPlatformKmpStorage(appId: String): KmpStorage {
    val cleanId = KmpStoragePaths.sanitizeAppId(appId)
    val dirs = resolveJvmAppDirs(cleanId)
    return createFileSystemKmpStorage(cleanId, dirs) { vaultFiles, vaultDirPath ->
        if (JvmLibSecretNative.isLibSecretAvailable()) {
            JvmLibSecretKmpSecureVault(cleanId)
        } else {
            EncryptedFileKmpSecureVault(
                files = vaultFiles,
                relativePath = "credentials.enc",
                cipher = JvmAesGcmVaultCipher(vaultDirPath),
            )
        }
    }
}
