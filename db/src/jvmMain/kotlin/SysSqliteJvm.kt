package dev.brahmkshatriya.kmpstorage.db

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.nio.file.Files

private const val JNI_SQLITE_ROW = 100
private const val JNI_SQLITE_DONE = 101
private const val JNI_SQLITE_NULL = 5

internal actual fun sqliteIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

internal actual fun openSysSqliteConnection(path: String, busyTimeoutMs: Long): SysSqliteConn {
    SysSqliteJni.ensureLoaded()
    File(path).parentFile?.mkdirs()
    val dbPtr = try {
        SysSqliteJni.nativeOpen(path, busyTimeoutMs)
    } catch (e: Throwable) {
        throw KmpDbException("Failed to open system SQLite database '$path': ${e.message}", e)
    }
    val conn = JvmSysSqliteConn(dbPtr)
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

internal object SysSqliteJni {
    @Volatile
    private var loaded: Boolean = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val resourcePath = resolveNativeResourcePath()
            val stream = SysSqliteJni::class.java.classLoader?.getResourceAsStream(resourcePath)
                ?: throw KmpDbException("Missing JVM system-SQLite JNI shim resource: $resourcePath")
            val suffix = resourcePath.substringAfterLast('.')
            val tmpDir = Files.createTempDirectory("kmpstorage-sys-sqlite-").toFile()
            tmpDir.deleteOnExit()
            val tmpFile = File(tmpDir, "kmpstorage_sys_sqlite.$suffix")
            tmpFile.deleteOnExit()
            stream.use { input ->
                tmpFile.outputStream().use { output -> input.copyTo(output) }
            }
            System.load(tmpFile.absolutePath)
            loaded = true
        }
    }

    private fun resolveNativeResourcePath(): String {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        val archName = System.getProperty("os.arch").orEmpty().lowercase()
        val arch = if (archName == "aarch64" || archName == "arm64") "aarch64" else "x86_64"
        return when {
            "mac" in osName || "darwin" in osName -> "native/macos-$arch/libkmpstorage_sys_sqlite.dylib"
            "win" in osName -> "native/windows-$arch/kmpstorage_sys_sqlite.dll"
            else -> "native/linux-$arch/libkmpstorage_sys_sqlite.so"
        }
    }

    external fun nativeOpen(path: String, busyTimeoutMs: Long): Long
    external fun nativeClose(dbPtr: Long)
    external fun nativeExec(dbPtr: Long, sql: String)
    external fun nativePrepare(dbPtr: Long, sql: String): Long
    external fun nativeFinalize(stmtPtr: Long)
    external fun nativeBindNull(dbPtr: Long, stmtPtr: Long, idx: Int)
    external fun nativeBindLong(dbPtr: Long, stmtPtr: Long, idx: Int, value: Long)
    external fun nativeBindDouble(dbPtr: Long, stmtPtr: Long, idx: Int, value: Double)
    external fun nativeBindUtf8(dbPtr: Long, stmtPtr: Long, idx: Int, utf8: ByteArray)
    external fun nativeBindBlob(dbPtr: Long, stmtPtr: Long, idx: Int, blob: ByteArray)
    external fun nativeStep(dbPtr: Long, stmtPtr: Long): Int
    external fun nativeColumnCount(stmtPtr: Long): Int
    external fun nativeColumnType(stmtPtr: Long, idx: Int): Int
    external fun nativeColumnLong(stmtPtr: Long, idx: Int): Long
    external fun nativeColumnDouble(stmtPtr: Long, idx: Int): Double
    external fun nativeColumnUtf8(stmtPtr: Long, idx: Int): ByteArray
    external fun nativeColumnBlob(stmtPtr: Long, idx: Int): ByteArray
    external fun nativeChanges(dbPtr: Long): Long
    external fun nativeLastInsertRowId(dbPtr: Long): Long
}

private class JvmSysSqliteConn(
    private var dbPtr: Long,
) : SysSqliteConn {
    override val dispatcher: CoroutineDispatcher get() = Dispatchers.IO
    private fun requireDb(): Long {
        if (dbPtr == 0L) throw KmpDbException("SQLite connection is closed")
        return dbPtr
    }

    override fun exec(sql: String) {
        val db = requireDb()
        try {
            SysSqliteJni.nativeExec(db, sql)
        } catch (e: Throwable) {
            throw KmpDbException(e.message ?: "SQLite exec failed", e)
        }
    }

    override fun execute(sql: String, args: List<Any?>): SysExecResult {
        val db = requireDb()
        val stmt = prepare(db, sql)
        try {
            bindArgs(db, stmt, args)
            val rc = step(db, stmt)
            if (rc != JNI_SQLITE_DONE && rc != JNI_SQLITE_ROW) {
                throw KmpDbException("SQLite step returned unexpected code $rc")
            }
            return SysExecResult(
                changes = SysSqliteJni.nativeChanges(db),
                lastInsertRowId = SysSqliteJni.nativeLastInsertRowId(db),
            )
        } finally {
            SysSqliteJni.nativeFinalize(stmt)
        }
    }

    override fun query(sql: String, args: List<Any?>, columns: List<KmpDbColumn>): List<KmpDbRow> {
        val db = requireDb()
        val stmt = prepare(db, sql)
        val out = mutableListOf<KmpDbRow>()
        try {
            bindArgs(db, stmt, args)
            val colCount = minOf(columns.size, SysSqliteJni.nativeColumnCount(stmt))
            while (true) {
                val rc = step(db, stmt)
                if (rc == JNI_SQLITE_DONE) break
                val values = LinkedHashMap<String, Any?>(colCount * 2)
                for (i in 0 until colCount) {
                    val col = columns[i]
                    values[col.name] = readCell(stmt, i, col.type)
                }
                out.add(KmpDbRow(values))
            }
            return out
        } finally {
            SysSqliteJni.nativeFinalize(stmt)
        }
    }

    override fun queryLong(sql: String, args: List<Any?>): Long? {
        val db = requireDb()
        val stmt = prepare(db, sql)
        try {
            bindArgs(db, stmt, args)
            val rc = step(db, stmt)
            if (rc == JNI_SQLITE_DONE) return null
            return if (SysSqliteJni.nativeColumnType(stmt, 0) == JNI_SQLITE_NULL) {
                null
            } else {
                SysSqliteJni.nativeColumnLong(stmt, 0)
            }
        } finally {
            SysSqliteJni.nativeFinalize(stmt)
        }
    }

    override fun queryDouble(sql: String, args: List<Any?>): Double? {
        val db = requireDb()
        val stmt = prepare(db, sql)
        try {
            bindArgs(db, stmt, args)
            val rc = step(db, stmt)
            if (rc == JNI_SQLITE_DONE) return null
            return if (SysSqliteJni.nativeColumnType(stmt, 0) == JNI_SQLITE_NULL) {
                null
            } else {
                SysSqliteJni.nativeColumnDouble(stmt, 0)
            }
        } finally {
            SysSqliteJni.nativeFinalize(stmt)
        }
    }

    override fun queryStrings(sql: String, args: List<Any?>): List<String> {
        val db = requireDb()
        val stmt = prepare(db, sql)
        val out = mutableListOf<String>()
        try {
            bindArgs(db, stmt, args)
            while (true) {
                val rc = step(db, stmt)
                if (rc == JNI_SQLITE_DONE) break
                if (SysSqliteJni.nativeColumnType(stmt, 0) != JNI_SQLITE_NULL) {
                    out.add(SysSqliteJni.nativeColumnUtf8(stmt, 0).decodeToString())
                }
            }
            return out
        } finally {
            SysSqliteJni.nativeFinalize(stmt)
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
        val ptr = dbPtr
        if (ptr == 0L) return
        dbPtr = 0L
        SysSqliteJni.nativeClose(ptr)
    }

    private fun prepare(db: Long, sql: String): Long = try {
        SysSqliteJni.nativePrepare(db, sql)
    } catch (e: Throwable) {
        throw KmpDbException(e.message ?: "SQLite prepare failed", e)
    }

    private fun step(db: Long, stmt: Long): Int = try {
        SysSqliteJni.nativeStep(db, stmt)
    } catch (e: Throwable) {
        throw KmpDbException(e.message ?: "SQLite step failed", e)
    }

    private fun bindArgs(db: Long, stmt: Long, args: List<Any?>) {
        try {
            args.forEachIndexed { idx, value ->
                val slot = idx + 1
                when (value) {
                    null -> SysSqliteJni.nativeBindNull(db, stmt, slot)
                    is Long -> SysSqliteJni.nativeBindLong(db, stmt, slot, value)
                    is Int -> SysSqliteJni.nativeBindLong(db, stmt, slot, value.toLong())
                    is Double -> SysSqliteJni.nativeBindDouble(db, stmt, slot, value)
                    is Float -> SysSqliteJni.nativeBindDouble(db, stmt, slot, value.toDouble())
                    is Boolean -> SysSqliteJni.nativeBindLong(db, stmt, slot, if (value) 1L else 0L)
                    is String -> SysSqliteJni.nativeBindUtf8(db, stmt, slot, value.encodeToByteArray())
                    is ByteArray -> SysSqliteJni.nativeBindBlob(db, stmt, slot, value)
                    else -> SysSqliteJni.nativeBindUtf8(db, stmt, slot, value.toString().encodeToByteArray())
                }
            }
        } catch (e: Throwable) {
            throw KmpDbException(e.message ?: "SQLite bind failed", e)
        }
    }

    private fun readCell(stmt: Long, idx: Int, type: KmpDbColumnType): Any? {
        if (SysSqliteJni.nativeColumnType(stmt, idx) == JNI_SQLITE_NULL) return null
        return when (type) {
            KmpDbColumnType.Text -> SysSqliteJni.nativeColumnUtf8(stmt, idx).decodeToString()
            KmpDbColumnType.Integer -> SysSqliteJni.nativeColumnLong(stmt, idx)
            KmpDbColumnType.Real -> SysSqliteJni.nativeColumnDouble(stmt, idx)
            KmpDbColumnType.Boolean -> SysSqliteJni.nativeColumnLong(stmt, idx) != 0L
            KmpDbColumnType.Blob -> SysSqliteJni.nativeColumnBlob(stmt, idx)
        }
    }
}
