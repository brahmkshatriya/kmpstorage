@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.kmpstorage

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.JsFun
import kotlin.js.JsBoolean
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toBoolean
import kotlinx.coroutines.suspendCancellableCoroutine

@JsFun("(code) => (0, eval)(code)")
private external fun jsEvalHelper(code: String): JsAny

private val wasmHelper: JsAny by lazy { jsEvalHelper(WEB_STORAGE_JS_HELPER) }

@JsFun("(h, a, area, path) => h.readFileBase64(a, area, path)")
private external fun jsReadFile(h: JsAny, a: String, area: String, path: String): Promise<JsString?>

@JsFun("(h, a, area, path, b64) => h.writeFileBase64(a, area, path, b64)")
private external fun jsWriteFile(h: JsAny, a: String, area: String, path: String, b64: String): Promise<JsAny?>

@JsFun("(h, a, area, path) => h.deleteFile(a, area, path)")
private external fun jsDeleteFile(h: JsAny, a: String, area: String, path: String): Promise<JsBoolean>

@JsFun("(h, a, area, path) => h.existsFile(a, area, path)")
private external fun jsExistsFile(h: JsAny, a: String, area: String, path: String): Promise<JsBoolean>

@JsFun("(h, a, area, dir) => h.listFiles(a, area, dir)")
private external fun jsListFiles(h: JsAny, a: String, area: String, dir: String): Promise<JsString>

@JsFun("(h, a, area, prefix) => h.clearArea(a, area, prefix)")
private external fun jsClearArea(h: JsAny, a: String, area: String, prefix: String): Promise<JsAny?>

@JsFun("(h, a, key) => h.readVaultBlobBase64(a, key)")
private external fun jsReadVault(h: JsAny, a: String, key: String): Promise<JsString?>

@JsFun("(h, a, key, b64) => h.writeVaultBlobBase64(a, key, b64)")
private external fun jsWriteVault(h: JsAny, a: String, key: String, b64: String): Promise<JsAny?>

@JsFun("(h, a, key) => h.deleteVaultBlob(a, key)")
private external fun jsDeleteVault(h: JsAny, a: String, key: String): Promise<JsBoolean>

private suspend fun <T : JsAny?> Promise<T>.awaitWasm(): T = suspendCancellableCoroutine { cont ->
    val ignored = then(
        onFulfilled = { value ->
            cont.resume(value)
            null
        },
        onRejected = { err ->
            cont.resumeWithException(IllegalStateException(err.toString()))
            null
        },
    )
    @Suppress("UNUSED_EXPRESSION")
    ignored
}

internal actual object WebStorageBridge {
    actual suspend fun readFileBase64(appId: String, areaKey: String, relativePath: String): String? =
        jsReadFile(wasmHelper, appId, areaKey, relativePath).awaitWasm()?.toString()

    actual suspend fun writeFileBase64(appId: String, areaKey: String, relativePath: String, base64: String) {
        jsWriteFile(wasmHelper, appId, areaKey, relativePath, base64).awaitWasm()
    }

    actual suspend fun deleteFile(appId: String, areaKey: String, relativePath: String): Boolean =
        jsDeleteFile(wasmHelper, appId, areaKey, relativePath).awaitWasm().toBoolean()

    actual suspend fun existsFile(appId: String, areaKey: String, relativePath: String): Boolean =
        jsExistsFile(wasmHelper, appId, areaKey, relativePath).awaitWasm().toBoolean()

    actual suspend fun listFiles(appId: String, areaKey: String, relativeDir: String): List<String> {
        val joined = jsListFiles(wasmHelper, appId, areaKey, relativeDir).awaitWasm().toString()
        return if (joined.isEmpty()) emptyList() else joined.split('\n').filter { it.isNotEmpty() }
    }

    actual suspend fun clearArea(appId: String, areaKey: String, relativePrefix: String) {
        jsClearArea(wasmHelper, appId, areaKey, relativePrefix).awaitWasm()
    }

    actual suspend fun readVaultBlobBase64(appId: String, entryKey: String): String? =
        jsReadVault(wasmHelper, appId, entryKey).awaitWasm()?.toString()

    actual suspend fun writeVaultBlobBase64(appId: String, entryKey: String, base64: String) {
        jsWriteVault(wasmHelper, appId, entryKey, base64).awaitWasm()
    }

    actual suspend fun deleteVaultBlob(appId: String, entryKey: String): Boolean =
        jsDeleteVault(wasmHelper, appId, entryKey).awaitWasm().toBoolean()
}
