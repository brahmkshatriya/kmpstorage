@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmpstorage

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSLibraryDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dataWithBytes
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlock
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitAll
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnAttributes
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.darwin.OSStatus

private fun resolveAppleAppDirs(appId: String): KmpAppDirs {
    val cleanId = KmpStoragePaths.sanitizeAppId(appId)
    val supportBase = (NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String ?: NSTemporaryDirectory()).trimEnd('/')
    val cacheBase = (NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String ?: NSTemporaryDirectory()).trimEnd('/')
    val libraryBase = (NSSearchPathForDirectoriesInDomains(NSLibraryDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String ?: supportBase).trimEnd('/')
    val tempBase = NSTemporaryDirectory().trimEnd('/')
    return KmpAppDirs(
        dataDir = "$supportBase/$cleanId",
        cacheDir = "$cacheBase/$cleanId",
        tempDir = "$tempBase/$cleanId",
        configDir = "$libraryBase/Preferences/$cleanId",
    )
}

private class AppleKeychainSecureVault(
    private val service: String,
) : KmpSecureVault {
    private val lock = Mutex()

    private fun accountName(scope: String, key: String): String =
        "${scope.length}:$scope:$key"

    override suspend fun get(scope: String, key: String): String? = lock.withLock {
        memScoped {
            val query = CFDictionaryCreateMutable(
                null,
                6,
                kCFTypeDictionaryKeyCallBacks.ptr,
                kCFTypeDictionaryValueCallBacks.ptr,
            ) ?: return@withLock null
            val svcRef: CFTypeRef? = CFBridgingRetain(service)
            val accRef: CFTypeRef? = CFBridgingRetain(accountName(scope, key))
            try {
                CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
                CFDictionaryAddValue(query, kSecAttrService, svcRef)
                CFDictionaryAddValue(query, kSecAttrAccount, accRef)
                CFDictionaryAddValue(query, kSecReturnData, kCFBooleanTrue)
                CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitOne)
                val result = alloc<CFTypeRefVar>()
                val status: OSStatus = SecItemCopyMatching(query, result.ptr)
                if (status == errSecItemNotFound) return@withLock null
                check(status == errSecSuccess) { "Keychain lookup failed with OSStatus $status" }
                val data = result.value?.let { CFBridgingRelease(it) as? NSData } ?: return@withLock null
                val length = data.length.toInt()
                if (length == 0) "" else data.bytes?.reinterpret<ByteVar>()?.readBytes(length)?.decodeToString()
            } finally {
                svcRef?.let { CFRelease(it) }
                accRef?.let { CFRelease(it) }
                CFRelease(query)
            }
        }
    }

    override suspend fun put(scope: String, key: String, value: String) {
        lock.withLock {
            val valueBytes = value.encodeToByteArray()
            val nsData = if (valueBytes.isEmpty()) {
                NSData()
            } else {
                valueBytes.usePinned { pinned ->
                    NSData.dataWithBytes(pinned.addressOf(0), valueBytes.size.toULong())
                }
            }
            val account = accountName(scope, key)
            val baseQuery = CFDictionaryCreateMutable(
                null,
                4,
                kCFTypeDictionaryKeyCallBacks.ptr,
                kCFTypeDictionaryValueCallBacks.ptr,
            ) ?: return@withLock
            val svcRef: CFTypeRef? = CFBridgingRetain(service)
            val accRef: CFTypeRef? = CFBridgingRetain(account)
            val dataRef: CFTypeRef? = CFBridgingRetain(nsData)
            try {
                CFDictionaryAddValue(baseQuery, kSecClass, kSecClassGenericPassword)
                CFDictionaryAddValue(baseQuery, kSecAttrService, svcRef)
                CFDictionaryAddValue(baseQuery, kSecAttrAccount, accRef)

                val updateAttrs = CFDictionaryCreateMutable(
                    null,
                    1,
                    kCFTypeDictionaryKeyCallBacks.ptr,
                    kCFTypeDictionaryValueCallBacks.ptr,
                )!!
                try {
                    CFDictionaryAddValue(updateAttrs, kSecValueData, dataRef)
                    val updateStatus = SecItemUpdate(baseQuery, updateAttrs)
                    if (updateStatus == errSecSuccess) return@withLock
                    if (updateStatus != errSecItemNotFound) {
                        error("Keychain update failed with OSStatus $updateStatus")
                    }
                } finally {
                    CFRelease(updateAttrs)
                }

                CFDictionaryAddValue(baseQuery, kSecValueData, dataRef)
                CFDictionaryAddValue(baseQuery, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlock)
                val addStatus = SecItemAdd(baseQuery, null)
                check(addStatus == errSecSuccess) { "Keychain insert failed with OSStatus $addStatus" }
            } finally {
                dataRef?.let { CFRelease(it) }
                accRef?.let { CFRelease(it) }
                svcRef?.let { CFRelease(it) }
                CFRelease(baseQuery)
            }
        }
    }

    override suspend fun remove(scope: String, key: String): Boolean = lock.withLock {
        val query = CFDictionaryCreateMutable(
            null,
            4,
            kCFTypeDictionaryKeyCallBacks.ptr,
            kCFTypeDictionaryValueCallBacks.ptr,
        ) ?: return@withLock false
        val svcRef: CFTypeRef? = CFBridgingRetain(service)
        val accRef: CFTypeRef? = CFBridgingRetain(accountName(scope, key))
        try {
            CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
            CFDictionaryAddValue(query, kSecAttrService, svcRef)
            CFDictionaryAddValue(query, kSecAttrAccount, accRef)
            when (val status = SecItemDelete(query)) {
                errSecSuccess -> true
                errSecItemNotFound -> false
                else -> error("Keychain delete failed with OSStatus $status")
            }
        } finally {
            accRef?.let { CFRelease(it) }
            svcRef?.let { CFRelease(it) }
            CFRelease(query)
        }
    }

    override suspend fun clearScope(scope: String) {
        lock.withLock {
            clearScopeLocked(scope)
        }
    }

    private fun clearScopeLocked(scope: String) {
        memScoped {
            val query = CFDictionaryCreateMutable(
                null,
                5,
                kCFTypeDictionaryKeyCallBacks.ptr,
                kCFTypeDictionaryValueCallBacks.ptr,
            ) ?: return
            val svcRef: CFTypeRef? = CFBridgingRetain(service)
            try {
                CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
                CFDictionaryAddValue(query, kSecAttrService, svcRef)
                CFDictionaryAddValue(query, kSecReturnAttributes, kCFBooleanTrue)
                CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitAll)
                val result = alloc<CFTypeRefVar>()
                val status = SecItemCopyMatching(query, result.ptr)
                if (status == errSecItemNotFound) return
                check(status == errSecSuccess) { "Keychain clearScope lookup failed with OSStatus $status" }
                val list = result.value?.let { CFBridgingRelease(it) as? List<*> } ?: return
                deleteMatchingAccountsLocked(list, "${scope.length}:$scope:")
            } finally {
                svcRef?.let { CFRelease(it) }
                CFRelease(query)
            }
        }
    }

    private fun deleteMatchingAccountsLocked(items: List<*>, prefix: String) {
        for (item in items) {
            val dict = item as? Map<*, *> ?: continue
            val acc = dict["acct"] as? String ?: continue
            if (acc.startsWith(prefix)) {
                deleteAccountLocked(acc)
            }
        }
    }

    private fun deleteAccountLocked(account: String) {
        val query = CFDictionaryCreateMutable(
            null,
            4,
            kCFTypeDictionaryKeyCallBacks.ptr,
            kCFTypeDictionaryValueCallBacks.ptr,
        ) ?: return
        val svcRef: CFTypeRef? = CFBridgingRetain(service)
        val accRef: CFTypeRef? = CFBridgingRetain(account)
        try {
            CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
            CFDictionaryAddValue(query, kSecAttrService, svcRef)
            CFDictionaryAddValue(query, kSecAttrAccount, accRef)
            SecItemDelete(query)
        } finally {
            accRef?.let { CFRelease(it) }
            svcRef?.let { CFRelease(it) }
            CFRelease(query)
        }
    }
}

internal actual fun createDirectorySecureVault(
    appId: String,
    vaultFiles: KmpFileStorage,
    vaultDirPath: String,
): KmpSecureVault = AppleKeychainSecureVault("dev.brahmkshatriya.kmpstorage.$appId")

public actual fun createPlatformKmpStorage(appId: String): KmpStorage {
    val dirs = resolveAppleAppDirs(appId)
    return createFileSystemKmpStorage(appId, dirs) { _, _ ->
        AppleKeychainSecureVault("dev.brahmkshatriya.kmpstorage.${KmpStoragePaths.sanitizeAppId(appId)}")
    }
}
