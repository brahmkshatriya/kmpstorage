@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmpstorage.db

import cnames.structs.kmp_sys_db_opaque
import cnames.structs.kmp_sys_stmt_opaque
import kotlinx.cinterop.ExperimentalForeignApi
import dev.brahmkshatriya.kmpstorage.db.interop.KMP_SQLITE_DONE
import dev.brahmkshatriya.kmpstorage.db.interop.KMP_SQLITE_NULL
import dev.brahmkshatriya.kmpstorage.db.interop.KMP_SQLITE_OK
import dev.brahmkshatriya.kmpstorage.db.interop.KMP_SQLITE_ROW
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_bind_blob
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_bind_double
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_bind_int64
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_bind_null
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_bind_text
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_busy_timeout
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_changes
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_close
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_column_blob
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_column_bytes
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_column_count
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_column_double
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_column_int64
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_column_text
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_column_type
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_ensure_loaded
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_errmsg
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_exec
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_finalize
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_last_insert_rowid
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_open
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_prepare
import dev.brahmkshatriya.kmpstorage.db.interop.kmp_sys_sqlite_step
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

private val DUMMY_EMPTY_BYTES = ByteArray(1)

internal actual fun sqliteIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

internal actual fun openSysSqliteConnection(path: String, busyTimeoutMs: Long): SysSqliteConn {
    if (kmp_sys_sqlite_ensure_loaded() == 0) {
        throw KmpDbException("System SQLite library (libsqlite3 / winsqlite3) not found on this host")
    }
    val dbPtr = memScoped {
        val out = alloc<CPointerVar<kmp_sys_db_opaque>>()
        val rc = kmp_sys_sqlite_open(path, out.ptr)
        val ptr = out.value
        if (rc != KMP_SQLITE_OK || ptr == null) {
            val msg = ptr?.let { kmp_sys_sqlite_errmsg(it)?.toKString() } ?: "rc=$rc"
            if (ptr != null) kmp_sys_sqlite_close(ptr)
            throw KmpDbException("Failed to open system SQLite database '$path': $msg")
        }
        ptr
    }
    if (busyTimeoutMs > 0L) {
        kmp_sys_sqlite_busy_timeout(dbPtr, busyTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
    val conn = NativeSysSqliteConn(dbPtr)
    try {
        conn.exec("PRAGMA journal_mode = WAL")
        conn.exec("PRAGMA foreign_keys = ON")
        conn.exec("PRAGMA synchronous = NORMAL")
    } catch (e: Throwable) {
        conn.close()
        throw e
    }
    return conn
}

private class NativeSysSqliteConn(
    private var dbPtr: CPointer<kmp_sys_db_opaque>?,
) : SysSqliteConn {
    override val dispatcher: CoroutineDispatcher get() = Dispatchers.IO
    private fun requireDb(): CPointer<kmp_sys_db_opaque> =
        dbPtr ?: throw KmpDbException("SQLite connection is closed")

    private fun errmsg(db: CPointer<kmp_sys_db_opaque>): String =
        kmp_sys_sqlite_errmsg(db)?.toKString() ?: "unknown SQLite error"

    override fun exec(sql: String) {
        val db = requireDb()
        val rc = kmp_sys_sqlite_exec(db, sql)
        if (rc != KMP_SQLITE_OK) {
            throw KmpDbException("SQLite exec failed (rc=$rc): ${errmsg(db)}")
        }
    }

    override fun execute(sql: String, args: List<Any?>): SysExecResult {
        val db = requireDb()
        val stmt = prepareStmt(db, sql)
        try {
            bindArgs(db, stmt, args)
            val rc = kmp_sys_sqlite_step(stmt)
            if (rc != KMP_SQLITE_DONE && rc != KMP_SQLITE_ROW) {
                throw KmpDbException("SQLite step failed (rc=$rc): ${errmsg(db)}")
            }
            return SysExecResult(
                changes = kmp_sys_sqlite_changes(db).toLong(),
                lastInsertRowId = kmp_sys_sqlite_last_insert_rowid(db),
            )
        } finally {
            kmp_sys_sqlite_finalize(stmt)
        }
    }

    override fun query(sql: String, args: List<Any?>, columns: List<KmpDbColumn>): List<KmpDbRow> {
        val db = requireDb()
        val stmt = prepareStmt(db, sql)
        val out = mutableListOf<KmpDbRow>()
        try {
            bindArgs(db, stmt, args)
            val colCount = minOf(columns.size, kmp_sys_sqlite_column_count(stmt))
            while (true) {
                val rc = kmp_sys_sqlite_step(stmt)
                if (rc == KMP_SQLITE_DONE) break
                if (rc != KMP_SQLITE_ROW) {
                    throw KmpDbException("SQLite query step failed (rc=$rc): ${errmsg(db)}")
                }
                val values = LinkedHashMap<String, Any?>(colCount * 2)
                for (i in 0 until colCount) {
                    val col = columns[i]
                    values[col.name] = readCell(stmt, i, col.type)
                }
                out.add(KmpDbRow(values))
            }
            return out
        } finally {
            kmp_sys_sqlite_finalize(stmt)
        }
    }

    override fun queryLong(sql: String, args: List<Any?>): Long? {
        val db = requireDb()
        val stmt = prepareStmt(db, sql)
        try {
            bindArgs(db, stmt, args)
            val rc = kmp_sys_sqlite_step(stmt)
            if (rc == KMP_SQLITE_DONE) return null
            if (rc != KMP_SQLITE_ROW) {
                throw KmpDbException("SQLite queryLong failed (rc=$rc): ${errmsg(db)}")
            }
            return if (kmp_sys_sqlite_column_type(stmt, 0) == KMP_SQLITE_NULL) {
                null
            } else {
                kmp_sys_sqlite_column_int64(stmt, 0)
            }
        } finally {
            kmp_sys_sqlite_finalize(stmt)
        }
    }

    override fun queryDouble(sql: String, args: List<Any?>): Double? {
        val db = requireDb()
        val stmt = prepareStmt(db, sql)
        try {
            bindArgs(db, stmt, args)
            val rc = kmp_sys_sqlite_step(stmt)
            if (rc == KMP_SQLITE_DONE) return null
            if (rc != KMP_SQLITE_ROW) {
                throw KmpDbException("SQLite queryDouble failed (rc=$rc): ${errmsg(db)}")
            }
            return if (kmp_sys_sqlite_column_type(stmt, 0) == KMP_SQLITE_NULL) {
                null
            } else {
                kmp_sys_sqlite_column_double(stmt, 0)
            }
        } finally {
            kmp_sys_sqlite_finalize(stmt)
        }
    }

    override fun queryStrings(sql: String, args: List<Any?>): List<String> {
        val db = requireDb()
        val stmt = prepareStmt(db, sql)
        val out = mutableListOf<String>()
        try {
            bindArgs(db, stmt, args)
            while (true) {
                val rc = kmp_sys_sqlite_step(stmt)
                if (rc == KMP_SQLITE_DONE) break
                if (rc != KMP_SQLITE_ROW) {
                    throw KmpDbException("SQLite queryStrings failed (rc=$rc): ${errmsg(db)}")
                }
                if (kmp_sys_sqlite_column_type(stmt, 0) != KMP_SQLITE_NULL) {
                    out.add(readText(stmt, 0))
                }
            }
            return out
        } finally {
            kmp_sys_sqlite_finalize(stmt)
        }
    }

    override fun beginTransaction() {
        exec("BEGIN IMMEDIATE")
    }

    override fun commitTransaction() {
        exec("COMMIT")
    }

    override fun rollbackTransaction() {
        exec("ROLLBACK")
    }

    override fun close() {
        val ptr = dbPtr ?: return
        dbPtr = null
        kmp_sys_sqlite_close(ptr)
    }

    private fun prepareStmt(db: CPointer<kmp_sys_db_opaque>, sql: String): CPointer<kmp_sys_stmt_opaque> = memScoped {
        val out = alloc<CPointerVar<kmp_sys_stmt_opaque>>()
        val rc = kmp_sys_sqlite_prepare(db, sql, -1, out.ptr)
        val stmt = out.value
        if (rc != KMP_SQLITE_OK || stmt == null) {
            throw KmpDbException("SQLite prepare failed (rc=$rc): ${errmsg(db)}")
        }
        stmt
    }

    private fun bindArgs(db: CPointer<kmp_sys_db_opaque>, stmt: CPointer<kmp_sys_stmt_opaque>, args: List<Any?>) {
        args.forEachIndexed { idx, value ->
            val slot = idx + 1
            val rc = when (value) {
                null -> kmp_sys_sqlite_bind_null(stmt, slot)
                is Long -> kmp_sys_sqlite_bind_int64(stmt, slot, value)
                is Int -> kmp_sys_sqlite_bind_int64(stmt, slot, value.toLong())
                is Double -> kmp_sys_sqlite_bind_double(stmt, slot, value)
                is Float -> kmp_sys_sqlite_bind_double(stmt, slot, value.toDouble())
                is Boolean -> kmp_sys_sqlite_bind_int64(stmt, slot, if (value) 1L else 0L)
                is String -> bindUtf8(stmt, slot, value.encodeToByteArray())
                is ByteArray -> bindBlob(stmt, slot, value)
                else -> bindUtf8(stmt, slot, value.toString().encodeToByteArray())
            }
            if (rc != KMP_SQLITE_OK) {
                throw KmpDbException("SQLite bind failed at $slot (rc=$rc): ${errmsg(db)}")
            }
        }
    }

    private fun bindUtf8(stmt: CPointer<kmp_sys_stmt_opaque>, slot: Int, bytes: ByteArray): Int {
        if (bytes.isEmpty()) {
            return DUMMY_EMPTY_BYTES.usePinned { pinned ->
                kmp_sys_sqlite_bind_text(stmt, slot, pinned.addressOf(0), 0)
            }
        }
        return bytes.usePinned { pinned ->
            kmp_sys_sqlite_bind_text(stmt, slot, pinned.addressOf(0), bytes.size)
        }
    }

    private fun bindBlob(stmt: CPointer<kmp_sys_stmt_opaque>, slot: Int, bytes: ByteArray): Int {
        if (bytes.isEmpty()) {
            return DUMMY_EMPTY_BYTES.usePinned { pinned ->
                kmp_sys_sqlite_bind_blob(stmt, slot, pinned.addressOf(0), 0)
            }
        }
        return bytes.usePinned { pinned ->
            kmp_sys_sqlite_bind_blob(stmt, slot, pinned.addressOf(0), bytes.size)
        }
    }

    private fun readCell(stmt: CPointer<kmp_sys_stmt_opaque>, idx: Int, type: KmpDbColumnType): Any? {
        if (kmp_sys_sqlite_column_type(stmt, idx) == KMP_SQLITE_NULL) return null
        return when (type) {
            KmpDbColumnType.Text -> readText(stmt, idx)
            KmpDbColumnType.Integer -> kmp_sys_sqlite_column_int64(stmt, idx)
            KmpDbColumnType.Real -> kmp_sys_sqlite_column_double(stmt, idx)
            KmpDbColumnType.Boolean -> kmp_sys_sqlite_column_int64(stmt, idx) != 0L
            KmpDbColumnType.Blob -> readBlob(stmt, idx)
        }
    }

    private fun readText(stmt: CPointer<kmp_sys_stmt_opaque>, idx: Int): String {
        val ptr = kmp_sys_sqlite_column_text(stmt, idx) ?: return ""
        val size = kmp_sys_sqlite_column_bytes(stmt, idx)
        if (size <= 0) return ""
        return ptr.readBytes(size).decodeToString()
    }

    private fun readBlob(stmt: CPointer<kmp_sys_stmt_opaque>, idx: Int): ByteArray {
        val ptr = kmp_sys_sqlite_column_blob(stmt, idx) ?: return ByteArray(0)
        val size = kmp_sys_sqlite_column_bytes(stmt, idx)
        if (size <= 0) return ByteArray(0)
        return ptr.readBytes(size)
    }
}
