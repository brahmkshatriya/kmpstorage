@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.kmpstorage.db

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.JsFun
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsBoolean
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toBoolean

@JsFun("(code) => (0, eval)(code)")
private external fun jsDbEval(code: String): JsAny

private val wasmDbHelper: JsAny by lazy { jsDbEval(WEB_DB_JS_HELPER) }

@JsFun("(h) => h.isAvailable()")
private external fun jsDbIsAvailable(h: JsAny): Boolean

@JsFun("(h, name, schema, ver, dd) => h.open(name, schema, ver, dd)")
private external fun jsDbOpen(h: JsAny, name: String, schema: String, ver: Int, dd: Boolean): Promise<JsString>

@JsFun("(h, id, table, key) => h.getRow(id, table, key)")
private external fun jsDbGetRow(h: JsAny, id: String, table: String, key: String): Promise<JsString?>

@JsFun("(h, id, table) => h.getAllRows(id, table)")
private external fun jsDbGetAllRows(h: JsAny, id: String, table: String): Promise<JsString>

@JsFun("(h, id, ops) => h.commitBatch(id, ops)")
private external fun jsDbCommitBatch(h: JsAny, id: String, ops: String): Promise<JsAny?>

@JsFun("(h, id) => { h.close(id); }")
private external fun jsDbClose(h: JsAny, id: String)

@JsFun("(h, name) => h.deleteDb(name)")
private external fun jsDbDelete(h: JsAny, name: String): Promise<JsBoolean>

private suspend fun <T : JsAny?> Promise<T>.awaitWasm(): T = suspendCancellableCoroutine { cont ->
    val ignored = then(
        onFulfilled = { value ->
            cont.resume(value)
            null
        },
        onRejected = { err ->
            cont.resumeWithException(KmpDbException(err.toString()))
            null
        },
    )
    @Suppress("UNUSED_EXPRESSION")
    ignored
}

internal actual object WebDbBridge {
    actual fun isIndexedDbAvailable(): Boolean = jsDbIsAvailable(wasmDbHelper)

    actual suspend fun open(
        dbName: String,
        schemaJson: String,
        version: Int,
        destructiveDowngrade: Boolean,
    ): String = jsDbOpen(wasmDbHelper, dbName, schemaJson, version, destructiveDowngrade)
        .awaitWasm()
        .toString()

    actual suspend fun getRow(handleId: String, table: String, keyJson: String): String? =
        jsDbGetRow(wasmDbHelper, handleId, table, keyJson)
            .awaitWasm()
            ?.toString()

    actual suspend fun getAllRows(handleId: String, table: String): String =
        jsDbGetAllRows(wasmDbHelper, handleId, table)
            .awaitWasm()
            .toString()

    actual suspend fun commitBatch(handleId: String, opsJson: String) {
        jsDbCommitBatch(wasmDbHelper, handleId, opsJson).awaitWasm()
    }

    actual fun close(handleId: String) {
        jsDbClose(wasmDbHelper, handleId)
    }

    actual suspend fun deleteDb(dbName: String): Boolean =
        jsDbDelete(wasmDbHelper, dbName)
            .awaitWasm()
            .toBoolean()
}
