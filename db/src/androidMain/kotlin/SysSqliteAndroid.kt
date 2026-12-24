package dev.brahmkshatriya.kmpstorage.db

import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteProgram
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.io.File
import java.util.concurrent.Executors

internal actual fun sqliteIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

internal actual fun openSysSqliteConnection(path: String, busyTimeoutMs: Long): SysSqliteConn {
    File(path).parentFile?.mkdirs()
    val db = SQLiteDatabase.openDatabase(
        path,
        null,
        SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
    )
    try {
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
        if (busyTimeoutMs > 0L) {
            db.rawQuery("PRAGMA busy_timeout = $busyTimeoutMs", null).use { it.moveToFirst() }
        }
        db.execSQL("PRAGMA synchronous = NORMAL")
    } catch (e: Throwable) {
        db.close()
        throw KmpDbException("Failed to initialize Android SQLite database at '$path': ${e.message}", e)
    }
    // Android's SQLiteDatabase binds transactions to a ThreadLocal SQLiteSession, so every
    // operation on a connection must run on one dedicated thread to prevent pool deadlocks.
    val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kmpstorage-db-${File(path).name}").apply { isDaemon = true }
    }
    return AndroidSysSqliteConn(db, executor.asCoroutineDispatcher())
}

private class AndroidSysSqliteConn(
    private val db: SQLiteDatabase,
    private val singleThreadDispatcher: ExecutorCoroutineDispatcher,
) : SysSqliteConn {
    override val dispatcher: CoroutineDispatcher get() = singleThreadDispatcher
    override fun exec(sql: String) {
        try {
            db.execSQL(sql)
        } catch (e: Throwable) {
            throw KmpDbException("SQLite exec failed: ${e.message}", e)
        }
    }

    override fun execute(sql: String, args: List<Any?>): SysExecResult {
        val stmt = try {
            db.compileStatement(sql)
        } catch (e: Throwable) {
            throw KmpDbException("SQLite prepare failed: ${e.message}", e)
        }
        return try {
            bindProgram(stmt, args)
            val isInsert = sql.trimStart().startsWith("INSERT", ignoreCase = true)
            if (isInsert) {
                val rowId = stmt.executeInsert()
                SysExecResult(changes = if (rowId != -1L) 1L else 0L, lastInsertRowId = rowId)
            } else {
                val changes = stmt.executeUpdateDelete().toLong()
                SysExecResult(changes = changes, lastInsertRowId = 0L)
            }
        } catch (e: Throwable) {
            throw KmpDbException("SQLite execute failed: ${e.message}", e)
        } finally {
            stmt.close()
        }
    }

    override fun query(sql: String, args: List<Any?>, columns: List<KmpDbColumn>): List<KmpDbRow> {
        val out = mutableListOf<KmpDbRow>()
        openCursor(sql, args).use { cursor ->
            val colCount = minOf(columns.size, cursor.columnCount)
            while (cursor.moveToNext()) {
                val values = LinkedHashMap<String, Any?>(colCount * 2)
                for (i in 0 until colCount) {
                    val col = columns[i]
                    values[col.name] = readCursorCell(cursor, i, col.type)
                }
                out.add(KmpDbRow(values))
            }
        }
        return out
    }

    override fun queryLong(sql: String, args: List<Any?>): Long? = openCursor(sql, args).use { cursor ->
        if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getLong(0)
    }

    override fun queryDouble(sql: String, args: List<Any?>): Double? = openCursor(sql, args).use { cursor ->
        if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getDouble(0)
    }

    override fun queryStrings(sql: String, args: List<Any?>): List<String> {
        val out = mutableListOf<String>()
        openCursor(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                if (!cursor.isNull(0)) {
                    out.add(cursor.getString(0))
                }
            }
        }
        return out
    }

    override fun beginTransaction() {
        db.beginTransactionNonExclusive()
    }

    override fun commitTransaction() {
        db.setTransactionSuccessful()
        db.endTransaction()
    }

    override fun rollbackTransaction() {
        if (db.inTransaction()) {
            db.endTransaction()
        }
    }

    override fun close() {
        try {
            db.close()
        } finally {
            singleThreadDispatcher.close()
        }
    }

    private fun openCursor(sql: String, args: List<Any?>): Cursor {
        return try {
            val factory = SQLiteDatabase.CursorFactory { _, masterQuery, editTable, query ->
                bindProgram(query, args)
                SQLiteCursor(masterQuery, editTable, query)
            }
            db.rawQueryWithFactory(factory, sql, emptyArray(), "")
        } catch (e: Throwable) {
            throw KmpDbException("SQLite query failed: ${e.message}", e)
        }
    }
}

internal fun bindProgram(program: SQLiteProgram, args: List<Any?>) {
    args.forEachIndexed { idx, value ->
        val slot = idx + 1
        when (value) {
            null -> program.bindNull(slot)
            is Long -> program.bindLong(slot, value)
            is Int -> program.bindLong(slot, value.toLong())
            is Double -> program.bindDouble(slot, value)
            is Float -> program.bindDouble(slot, value.toDouble())
            is String -> program.bindString(slot, value)
            is ByteArray -> program.bindBlob(slot, value)
            is Boolean -> program.bindLong(slot, if (value) 1L else 0L)
            else -> program.bindString(slot, value.toString())
        }
    }
}

internal fun readCursorCell(cursor: Cursor, index: Int, type: KmpDbColumnType): Any? {
    if (cursor.isNull(index)) return null
    return when (type) {
        KmpDbColumnType.Text -> cursor.getString(index)
        KmpDbColumnType.Integer -> cursor.getLong(index)
        KmpDbColumnType.Real -> cursor.getDouble(index)
        KmpDbColumnType.Boolean -> cursor.getLong(index) != 0L
        KmpDbColumnType.Blob -> cursor.getBlob(index)
    }
}
