@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmpstorage

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.getenv
import platform.windows.CRYPTPROTECT_UI_FORBIDDEN
import platform.windows.CryptProtectData
import platform.windows.CryptUnprotectData
import platform.windows.DATA_BLOB
import platform.windows.LocalFree

private fun envOrNull(name: String): String? =
    getenv(name)?.toKString()?.takeIf { it.isNotBlank() }

private fun resolveWindowsAppDirs(appId: String): KmpAppDirs {
    val cleanId = KmpStoragePaths.sanitizeAppId(appId)
    val home = envOrNull("USERPROFILE") ?: "C:\\"
    val localAppData = (envOrNull("LOCALAPPDATA") ?: "${home.trimEnd('\\')}\\AppData\\Local").trimEnd('\\')
    val appData = (envOrNull("APPDATA") ?: localAppData).trimEnd('\\')
    val tempBase = (envOrNull("TEMP") ?: envOrNull("TMP") ?: "${localAppData}\\Temp").trimEnd('\\')
    return KmpAppDirs(
        dataDir = "$localAppData\\$cleanId\\data",
        cacheDir = "$localAppData\\$cleanId\\cache",
        tempDir = "$tempBase\\$cleanId",
        configDir = "$appData\\$cleanId\\config",
    )
}

private class WindowsDpapiVaultCipher(
    appId: String,
) : KmpVaultCipher {
    private val entropy = "dev.brahmkshatriya.kmpstorage:$appId".encodeToByteArray()

    override suspend fun encrypt(plaintext: ByteArray): ByteArray = memScoped {
        val inBlob = alloc<DATA_BLOB>()
        val entropyBlob = alloc<DATA_BLOB>()
        val outBlob = alloc<DATA_BLOB>()
        val safeInput = plaintext.takeIf { it.isNotEmpty() } ?: ByteArray(1)
        safeInput.usePinned { inPin ->
            entropy.usePinned { entPin ->
                inBlob.cbData = plaintext.size.toUInt()
                inBlob.pbData = if (plaintext.isEmpty()) null else inPin.addressOf(0).reinterpret()
                entropyBlob.cbData = entropy.size.toUInt()
                entropyBlob.pbData = entPin.addressOf(0).reinterpret()
                val ok = CryptProtectData(
                    pDataIn = inBlob.ptr,
                    szDataDescr = null,
                    pOptionalEntropy = entropyBlob.ptr,
                    pvReserved = null,
                    pPromptStruct = null,
                    dwFlags = CRYPTPROTECT_UI_FORBIDDEN.toUInt(),
                    pDataOut = outBlob.ptr,
                )
                check(ok != 0) { "Windows CryptProtectData failed" }
                try {
                    val len = outBlob.cbData.toInt()
                    val ptr = outBlob.pbData
                    if (len <= 0 || ptr == null) ByteArray(0) else ptr.readBytes(len)
                } finally {
                    outBlob.pbData?.let { LocalFree(it) }
                }
            }
        }
    }

    override suspend fun decrypt(ciphertext: ByteArray): ByteArray = memScoped {
        if (ciphertext.isEmpty()) return@memScoped ByteArray(0)
        val inBlob = alloc<DATA_BLOB>()
        val entropyBlob = alloc<DATA_BLOB>()
        val outBlob = alloc<DATA_BLOB>()
        ciphertext.usePinned { inPin ->
            entropy.usePinned { entPin ->
                inBlob.cbData = ciphertext.size.toUInt()
                inBlob.pbData = inPin.addressOf(0).reinterpret()
                entropyBlob.cbData = entropy.size.toUInt()
                entropyBlob.pbData = entPin.addressOf(0).reinterpret()
                val ok = CryptUnprotectData(
                    pDataIn = inBlob.ptr,
                    ppszDataDescr = null,
                    pOptionalEntropy = entropyBlob.ptr,
                    pvReserved = null,
                    pPromptStruct = null,
                    dwFlags = CRYPTPROTECT_UI_FORBIDDEN.toUInt(),
                    pDataOut = outBlob.ptr,
                )
                check(ok != 0) { "Windows CryptUnprotectData failed" }
                try {
                    val len = outBlob.cbData.toInt()
                    val ptr = outBlob.pbData
                    if (len <= 0 || ptr == null) ByteArray(0) else ptr.readBytes(len)
                } finally {
                    outBlob.pbData?.let { LocalFree(it) }
                }
            }
        }
    }
}

internal actual fun createDirectorySecureVault(
    appId: String,
    vaultFiles: KmpFileStorage,
    vaultDirPath: String,
): KmpSecureVault = EncryptedFileKmpSecureVault(
    files = vaultFiles,
    relativePath = "credentials.dpapi",
    cipher = WindowsDpapiVaultCipher(appId),
)

public actual fun createPlatformKmpStorage(appId: String): KmpStorage {
    val dirs = resolveWindowsAppDirs(appId)
    return createFileSystemKmpStorage(appId, dirs) { vaultFiles, _ ->
        EncryptedFileKmpSecureVault(
            files = vaultFiles,
            relativePath = "credentials.dpapi",
            cipher = WindowsDpapiVaultCipher(appId),
        )
    }
}
