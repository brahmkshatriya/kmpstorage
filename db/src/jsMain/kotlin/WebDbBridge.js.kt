package dev.brahmkshatriya.kmpstorage.db

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.Promise

@Suppress("UnsafeCastFromDynamic")
private val webDbHelper: dynamic = js("eval")(WEB_DB_JS_HELPER)

private suspend fun <T> Promise<T>.awaitJs(): T = suspendCancellableCoroutine { cont ->
    @Suppress("UNUSED_VARIABLE")
    val ignored = then(
        onFulfilled = { value -> cont.resume(value) },
        onRejected = { err -> cont.resumeWithException(KmpDbException(err.message ?: err.toString(), err)) },
    )
}

internal actual object WebDbBridge {
    actual fun isIndexedDbAvailable(): Boolean =
        webDbHelper.isAvailable().unsafeCast<Boolean>()

    actual suspend fun open(
        dbName: String,
        schemaJson: String,
        version: Int,
        destructiveDowngrade: Boolean,
    ): String = webDbHelper.open(dbName, schemaJson, version, destructiveDowngrade)
        .unsafeCast<Promise<String>>()
        .awaitJs()

    actual suspend fun getRow(handleId: String, table: String, keyJson: String): String? =
        webDbHelper.getRow(handleId, table, keyJson)
            .unsafeCast<Promise<String?>>()
            .awaitJs()

    actual suspend fun getAllRows(handleId: String, table: String): String =
        webDbHelper.getAllRows(handleId, table)
            .unsafeCast<Promise<String>>()
            .awaitJs()

    actual suspend fun commitBatch(handleId: String, opsJson: String) {
        webDbHelper.commitBatch(handleId, opsJson)
            .unsafeCast<Promise<Unit>>()
            .awaitJs()
    }

    actual fun close(handleId: String) {
        webDbHelper.close(handleId)
    }

    actual suspend fun deleteDb(dbName: String): Boolean =
        webDbHelper.deleteDb(dbName)
            .unsafeCast<Promise<Boolean>>()
            .awaitJs()
}
