#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "kmpstorage_sys_sqlite.h"

static void throw_db_error(JNIEnv *env, const char *msg) {
    jclass ex = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (ex != NULL) {
        (*env)->ThrowNew(env, ex, msg ? msg : "System SQLite error");
    }
}

static void throw_sqlite_err(JNIEnv *env, kmp_sys_db *db, const char *prefix) {
    const char *err = kmp_sys_sqlite_errmsg(db);
    char buf[512];
    snprintf(buf, sizeof(buf), "%s: %s", prefix ? prefix : "SQLite", err ? err : "unknown error");
    throw_db_error(env, buf);
}

JNIEXPORT jlong JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeOpen(
    JNIEnv *env,
    jobject thiz,
    jstring path,
    jlong busyTimeoutMs
) {
    (void)thiz;
    if (!kmp_sys_sqlite_ensure_loaded()) {
        throw_db_error(env, "System SQLite library (libsqlite3 / winsqlite3) not available on this host");
        return 0;
    }
    const char *cpath = (*env)->GetStringUTFChars(env, path, NULL);
    if (!cpath) return 0;
    kmp_sys_db *db = NULL;
    int rc = kmp_sys_sqlite_open(cpath, &db);
    (*env)->ReleaseStringUTFChars(env, path, cpath);
    if (rc != KMP_SQLITE_OK || !db) {
        throw_sqlite_err(env, db, "sqlite3_open_v2 failed");
        if (db) kmp_sys_sqlite_close(db);
        return 0;
    }
    if (busyTimeoutMs > 0) {
        kmp_sys_sqlite_busy_timeout(db, (int)busyTimeoutMs);
    }
    return (jlong)(intptr_t)db;
}

JNIEXPORT void JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeClose(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr
) {
    (void)env;
    (void)thiz;
    kmp_sys_db *db = (kmp_sys_db *)(intptr_t)dbPtr;
    if (db) kmp_sys_sqlite_close(db);
}

JNIEXPORT void JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeExec(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr,
    jstring sql
) {
    (void)thiz;
    kmp_sys_db *db = (kmp_sys_db *)(intptr_t)dbPtr;
    const char *csql = (*env)->GetStringUTFChars(env, sql, NULL);
    if (!csql) return;
    int rc = kmp_sys_sqlite_exec(db, csql);
    (*env)->ReleaseStringUTFChars(env, sql, csql);
    if (rc != KMP_SQLITE_OK) {
        throw_sqlite_err(env, db, "sqlite3_exec failed");
    }
}

JNIEXPORT jlong JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativePrepare(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr,
    jstring sql
) {
    (void)thiz;
    kmp_sys_db *db = (kmp_sys_db *)(intptr_t)dbPtr;
    const char *csql = (*env)->GetStringUTFChars(env, sql, NULL);
    if (!csql) return 0;
    kmp_sys_stmt *stmt = NULL;
    int rc = kmp_sys_sqlite_prepare(db, csql, -1, &stmt);
    (*env)->ReleaseStringUTFChars(env, sql, csql);
    if (rc != KMP_SQLITE_OK || !stmt) {
        throw_sqlite_err(env, db, "sqlite3_prepare_v2 failed");
        return 0;
    }
    return (jlong)(intptr_t)stmt;
}

JNIEXPORT void JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeFinalize(
    JNIEnv *env,
    jobject thiz,
    jlong stmtPtr
) {
    (void)env;
    (void)thiz;
    kmp_sys_stmt *stmt = (kmp_sys_stmt *)(intptr_t)stmtPtr;
    if (stmt) kmp_sys_sqlite_finalize(stmt);
}

JNIEXPORT void JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeBindNull(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr,
    jlong stmtPtr,
    jint idx
) {
    (void)thiz;
    int rc = kmp_sys_sqlite_bind_null((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx);
    if (rc != KMP_SQLITE_OK) throw_sqlite_err(env, (kmp_sys_db *)(intptr_t)dbPtr, "bind_null failed");
}

JNIEXPORT void JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeBindLong(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr,
    jlong stmtPtr,
    jint idx,
    jlong value
) {
    (void)thiz;
    int rc = kmp_sys_sqlite_bind_int64((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx, (int64_t)value);
    if (rc != KMP_SQLITE_OK) throw_sqlite_err(env, (kmp_sys_db *)(intptr_t)dbPtr, "bind_int64 failed");
}

JNIEXPORT void JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeBindDouble(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr,
    jlong stmtPtr,
    jint idx,
    jdouble value
) {
    (void)thiz;
    int rc = kmp_sys_sqlite_bind_double((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx, (double)value);
    if (rc != KMP_SQLITE_OK) throw_sqlite_err(env, (kmp_sys_db *)(intptr_t)dbPtr, "bind_double failed");
}

JNIEXPORT void JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeBindUtf8(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr,
    jlong stmtPtr,
    jint idx,
    jbyteArray utf8
) {
    (void)thiz;
    jsize len = (*env)->GetArrayLength(env, utf8);
    int rc;
    if (len == 0) {
        rc = kmp_sys_sqlite_bind_text((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx, "", 0);
    } else {
        jbyte *bytes = (*env)->GetByteArrayElements(env, utf8, NULL);
        if (!bytes) return;
        rc = kmp_sys_sqlite_bind_text((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx, (const char *)bytes, (int)len);
        (*env)->ReleaseByteArrayElements(env, utf8, bytes, JNI_ABORT);
    }
    if (rc != KMP_SQLITE_OK) throw_sqlite_err(env, (kmp_sys_db *)(intptr_t)dbPtr, "bind_text failed");
}

JNIEXPORT void JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeBindBlob(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr,
    jlong stmtPtr,
    jint idx,
    jbyteArray blob
) {
    (void)thiz;
    jsize len = (*env)->GetArrayLength(env, blob);
    int rc;
    if (len == 0) {
        static const unsigned char empty_byte = 0;
        rc = kmp_sys_sqlite_bind_blob((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx, &empty_byte, 0);
    } else {
        jbyte *bytes = (*env)->GetByteArrayElements(env, blob, NULL);
        if (!bytes) return;
        rc = kmp_sys_sqlite_bind_blob((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx, bytes, (int)len);
        (*env)->ReleaseByteArrayElements(env, blob, bytes, JNI_ABORT);
    }
    if (rc != KMP_SQLITE_OK) throw_sqlite_err(env, (kmp_sys_db *)(intptr_t)dbPtr, "bind_blob failed");
}

JNIEXPORT jint JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeStep(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr,
    jlong stmtPtr
) {
    (void)thiz;
    int rc = kmp_sys_sqlite_step((kmp_sys_stmt *)(intptr_t)stmtPtr);
    if (rc != KMP_SQLITE_ROW && rc != KMP_SQLITE_DONE) {
        throw_sqlite_err(env, (kmp_sys_db *)(intptr_t)dbPtr, "sqlite3_step failed");
    }
    return (jint)rc;
}

JNIEXPORT jint JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeColumnCount(
    JNIEnv *env,
    jobject thiz,
    jlong stmtPtr
) {
    (void)env;
    (void)thiz;
    return (jint)kmp_sys_sqlite_column_count((kmp_sys_stmt *)(intptr_t)stmtPtr);
}

JNIEXPORT jint JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeColumnType(
    JNIEnv *env,
    jobject thiz,
    jlong stmtPtr,
    jint idx
) {
    (void)env;
    (void)thiz;
    return (jint)kmp_sys_sqlite_column_type((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx);
}

JNIEXPORT jlong JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeColumnLong(
    JNIEnv *env,
    jobject thiz,
    jlong stmtPtr,
    jint idx
) {
    (void)env;
    (void)thiz;
    return (jlong)kmp_sys_sqlite_column_int64((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx);
}

JNIEXPORT jdouble JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeColumnDouble(
    JNIEnv *env,
    jobject thiz,
    jlong stmtPtr,
    jint idx
) {
    (void)env;
    (void)thiz;
    return (jdouble)kmp_sys_sqlite_column_double((kmp_sys_stmt *)(intptr_t)stmtPtr, (int)idx);
}

JNIEXPORT jbyteArray JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeColumnUtf8(
    JNIEnv *env,
    jobject thiz,
    jlong stmtPtr,
    jint idx
) {
    (void)thiz;
    kmp_sys_stmt *stmt = (kmp_sys_stmt *)(intptr_t)stmtPtr;
    const void *text = kmp_sys_sqlite_column_text(stmt, (int)idx);
    int bytes = kmp_sys_sqlite_column_bytes(stmt, (int)idx);
    if (!text || bytes <= 0) {
        return (*env)->NewByteArray(env, 0);
    }
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)bytes);
    if (arr != NULL) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)bytes, (const jbyte *)text);
    }
    return arr;
}

JNIEXPORT jbyteArray JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeColumnBlob(
    JNIEnv *env,
    jobject thiz,
    jlong stmtPtr,
    jint idx
) {
    (void)thiz;
    kmp_sys_stmt *stmt = (kmp_sys_stmt *)(intptr_t)stmtPtr;
    const void *blob = kmp_sys_sqlite_column_blob(stmt, (int)idx);
    int bytes = kmp_sys_sqlite_column_bytes(stmt, (int)idx);
    if (!blob || bytes <= 0) {
        return (*env)->NewByteArray(env, 0);
    }
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)bytes);
    if (arr != NULL) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)bytes, (const jbyte *)blob);
    }
    return arr;
}

JNIEXPORT jlong JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeChanges(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr
) {
    (void)env;
    (void)thiz;
    return (jlong)kmp_sys_sqlite_changes((kmp_sys_db *)(intptr_t)dbPtr);
}

JNIEXPORT jlong JNICALL Java_dev_brahmkshatriya_kmpstorage_db_SysSqliteJni_nativeLastInsertRowId(
    JNIEnv *env,
    jobject thiz,
    jlong dbPtr
) {
    (void)env;
    (void)thiz;
    return (jlong)kmp_sys_sqlite_last_insert_rowid((kmp_sys_db *)(intptr_t)dbPtr);
}
