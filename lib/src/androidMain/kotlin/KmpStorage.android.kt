package dev.brahmkshatriya.kmpstorage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.Volatile

/** Android entry point for initializing [KmpStorage] with an application [Context]. */
public object KmpStorageAndroid {
    @Volatile
    private var appContext: Context? = null

    /** Registers [context]'s application context for [createPlatformKmpStorage]. */
    public fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    /** Creates an Android [KmpStorage] backed by [context]'s private directories and Android Keystore. */
    public fun createKmpStorage(context: Context, appId: String): KmpStorage {
        val cleanId = KmpStoragePaths.sanitizeAppId(appId)
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        val baseDir = File(appCtx.filesDir, "kmpstorage/$cleanId").absolutePath
        val cacheDir = File(appCtx.cacheDir, "kmpstorage/$cleanId").absolutePath
        val noBackupDir = File(appCtx.noBackupFilesDir, "kmpstorage/$cleanId").absolutePath
        val dirs = KmpAppDirs(
            dataDir = "$baseDir/data",
            cacheDir = cacheDir,
            tempDir = "$cacheDir/tmp",
            configDir = "$noBackupDir/config",
        )
        return createFileSystemKmpStorage(cleanId, dirs) { vaultFiles, _ ->
            EncryptedFileKmpSecureVault(
                files = vaultFiles,
                relativePath = "credentials.enc",
                cipher = AndroidKeystoreVaultCipher("dev.brahmkshatriya.kmpstorage.$cleanId"),
            )
        }
    }

    internal fun requireContext(): Context =
        appContext ?: error("KmpStorageAndroid.init(context) must be called before createPlatformKmpStorage(appId)")
}

private class AndroidKeystoreVaultCipher(
    private val alias: String,
) : KmpVaultCipher {
    private val lock = Mutex()

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    override suspend fun encrypt(plaintext: ByteArray): ByteArray = lock.withLock {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        VaultBinaryEnvelope.pack(iv, ciphertext)
    }

    override suspend fun decrypt(ciphertext: ByteArray): ByteArray = lock.withLock {
        val unpacked = VaultBinaryEnvelope.unpack(ciphertext)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, unpacked.iv))
        cipher.doFinal(unpacked.payload)
    }
}

private class AndroidLocalFileVaultCipher(
    private val keyDirPath: String,
) : KmpVaultCipher {
    private val lock = Mutex()
    private val random = SecureRandom()

    private fun ensureKey(): SecretKey {
        val dir = File(keyDirPath).apply { mkdirs() }
        val keyFile = File(dir, "master.key")
        if (keyFile.isFile) {
            val bytes = keyFile.readBytes()
            if (bytes.size == 32) return SecretKeySpec(bytes, "AES")
        }
        val raw = ByteArray(32).also(random::nextBytes)
        val tmp = File(dir, ".master.key.tmp")
        tmp.writeBytes(raw)
        tmp.setReadable(false, false)
        tmp.setWritable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(keyFile)) {
            keyFile.writeBytes(raw)
            tmp.delete()
        }
        keyFile.setReadable(false, false)
        keyFile.setWritable(false, false)
        keyFile.setReadable(true, true)
        keyFile.setWritable(true, true)
        return SecretKeySpec(raw, "AES")
    }

    override suspend fun encrypt(plaintext: ByteArray): ByteArray = lock.withLock {
        val iv = ByteArray(VaultBinaryEnvelope.IV_SIZE).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, ensureKey(), GCMParameterSpec(128, iv))
        VaultBinaryEnvelope.pack(iv, cipher.doFinal(plaintext))
    }

    override suspend fun decrypt(ciphertext: ByteArray): ByteArray = lock.withLock {
        val unpacked = VaultBinaryEnvelope.unpack(ciphertext)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, ensureKey(), GCMParameterSpec(128, unpacked.iv))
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
    cipher = AndroidLocalFileVaultCipher(vaultDirPath),
)

public actual fun createPlatformKmpStorage(appId: String): KmpStorage =
    KmpStorageAndroid.createKmpStorage(KmpStorageAndroid.requireContext(), appId)
