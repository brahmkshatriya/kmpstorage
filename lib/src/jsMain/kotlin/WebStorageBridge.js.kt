package dev.brahmkshatriya.kmpstorage

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.Promise
import kotlinx.coroutines.suspendCancellableCoroutine

@Suppress("UnsafeCastFromDynamic")
private val helper: dynamic = js("eval")(WEB_STORAGE_JS_HELPER)

private suspend fun <T> Promise<T>.awaitJs(): T = suspendCancellableCoroutine { cont ->
    @Suppress("UNUSED_VARIABLE")
    val ignored = then(
        onFulfilled = { value -> cont.resume(value) },
        onRejected = { err -> cont.resumeWithException(err) },
    )
}

internal actual object WebStorageBridge {
    actual suspend fun readFileBase64(appId: String, areaKey: String, relativePath: String): String? {
        val promise: Promise<String?> = helper.readFileBase64(appId, areaKey, relativePath).unsafeCast<Promise<String?>>()
        return promise.awaitJs()
    }

    actual suspend fun writeFileBase64(appId: String, areaKey: String, relativePath: String, base64: String) {
        val promise: Promise<Unit> = helper.writeFileBase64(appId, areaKey, relativePath, base64).unsafeCast<Promise<Unit>>()
        promise.awaitJs()
    }

    actual suspend fun deleteFile(appId: String, areaKey: String, relativePath: String): Boolean {
        val promise: Promise<Boolean> = helper.deleteFile(appId, areaKey, relativePath).unsafeCast<Promise<Boolean>>()
        return promise.awaitJs()
    }

    actual suspend fun existsFile(appId: String, areaKey: String, relativePath: String): Boolean {
        val promise: Promise<Boolean> = helper.existsFile(appId, areaKey, relativePath).unsafeCast<Promise<Boolean>>()
        return promise.awaitJs()
    }

    actual suspend fun listFiles(appId: String, areaKey: String, relativeDir: String): List<String> {
        val promise: Promise<String> = helper.listFiles(appId, areaKey, relativeDir).unsafeCast<Promise<String>>()
        val joined = promise.awaitJs()
        return if (joined.isEmpty()) emptyList() else joined.split('\n').filter { it.isNotEmpty() }
    }

    actual suspend fun clearArea(appId: String, areaKey: String, relativePrefix: String) {
        val promise: Promise<Unit> = helper.clearArea(appId, areaKey, relativePrefix).unsafeCast<Promise<Unit>>()
        promise.awaitJs()
    }

    actual suspend fun readVaultBlobBase64(appId: String, entryKey: String): String? {
        val promise: Promise<String?> = helper.readVaultBlobBase64(appId, entryKey).unsafeCast<Promise<String?>>()
        return promise.awaitJs()
    }

    actual suspend fun writeVaultBlobBase64(appId: String, entryKey: String, base64: String) {
        val promise: Promise<Unit> = helper.writeVaultBlobBase64(appId, entryKey, base64).unsafeCast<Promise<Unit>>()
        promise.awaitJs()
    }

    actual suspend fun deleteVaultBlob(appId: String, entryKey: String): Boolean {
        val promise: Promise<Boolean> = helper.deleteVaultBlob(appId, entryKey).unsafeCast<Promise<Boolean>>()
        return promise.awaitJs()
    }
}
