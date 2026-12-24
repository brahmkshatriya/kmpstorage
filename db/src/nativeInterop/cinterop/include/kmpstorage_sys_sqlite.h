#ifndef KMPSTORAGE_SYS_SQLITE_H
#define KMPSTORAGE_SYS_SQLITE_H

#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define KMP_SQLITE_OK 0
#define KMP_SQLITE_ROW 100
#define KMP_SQLITE_DONE 101

#define KMP_SQLITE_OPEN_READWRITE 0x00000002
#define KMP_SQLITE_OPEN_CREATE    0x00000004
#define KMP_SQLITE_OPEN_FULLMUTEX 0x00010000

#define KMP_SQLITE_INTEGER 1
#define KMP_SQLITE_FLOAT   2
#define KMP_SQLITE_TEXT    3
#define KMP_SQLITE_BLOB    4
#define KMP_SQLITE_NULL    5

#define KMP_SQLITE_TRANSIENT ((void (*)(void *))-1)

typedef struct kmp_sys_db_opaque kmp_sys_db;
typedef struct kmp_sys_stmt_opaque kmp_sys_stmt;

#if defined(__APPLE__)
#include <sqlite3.h>

static inline int kmp_sys_sqlite_ensure_loaded(void) { return 1; }

static inline int kmp_sys_sqlite_open(const char *path, kmp_sys_db **out_db) {
    sqlite3 *raw = NULL;
    int rc = sqlite3_open_v2(
        path,
        &raw,
        KMP_SQLITE_OPEN_READWRITE | KMP_SQLITE_OPEN_CREATE | KMP_SQLITE_OPEN_FULLMUTEX,
        NULL
    );
    *out_db = (kmp_sys_db *)raw;
    return rc;
}
static inline int kmp_sys_sqlite_close(kmp_sys_db *db) { return sqlite3_close_v2((sqlite3 *)db); }
static inline int kmp_sys_sqlite_busy_timeout(kmp_sys_db *db, int ms) { return sqlite3_busy_timeout((sqlite3 *)db, ms); }
static inline int kmp_sys_sqlite_exec(kmp_sys_db *db, const char *sql) { return sqlite3_exec((sqlite3 *)db, sql, NULL, NULL, NULL); }
static inline int kmp_sys_sqlite_prepare(kmp_sys_db *db, const char *sql, int nbyte, kmp_sys_stmt **out_stmt) {
    sqlite3_stmt *raw = NULL;
    int rc = sqlite3_prepare_v2((sqlite3 *)db, sql, nbyte, &raw, NULL);
    *out_stmt = (kmp_sys_stmt *)raw;
    return rc;
}
static inline int kmp_sys_sqlite_finalize(kmp_sys_stmt *stmt) { return sqlite3_finalize((sqlite3_stmt *)stmt); }
static inline int kmp_sys_sqlite_step(kmp_sys_stmt *stmt) { return sqlite3_step((sqlite3_stmt *)stmt); }
static inline int kmp_sys_sqlite_bind_null(kmp_sys_stmt *stmt, int idx) { return sqlite3_bind_null((sqlite3_stmt *)stmt, idx); }
static inline int kmp_sys_sqlite_bind_int64(kmp_sys_stmt *stmt, int idx, int64_t val) { return sqlite3_bind_int64((sqlite3_stmt *)stmt, idx, val); }
static inline int kmp_sys_sqlite_bind_double(kmp_sys_stmt *stmt, int idx, double val) { return sqlite3_bind_double((sqlite3_stmt *)stmt, idx, val); }
static inline int kmp_sys_sqlite_bind_text(kmp_sys_stmt *stmt, int idx, const void *val, int nbyte) {
    return sqlite3_bind_text((sqlite3_stmt *)stmt, idx, (const char *)val, nbyte, SQLITE_TRANSIENT);
}
static inline int kmp_sys_sqlite_bind_blob(kmp_sys_stmt *stmt, int idx, const void *val, int nbyte) {
    return sqlite3_bind_blob((sqlite3_stmt *)stmt, idx, val, nbyte, SQLITE_TRANSIENT);
}
static inline int kmp_sys_sqlite_column_count(kmp_sys_stmt *stmt) { return sqlite3_column_count((sqlite3_stmt *)stmt); }
static inline int kmp_sys_sqlite_column_type(kmp_sys_stmt *stmt, int idx) { return sqlite3_column_type((sqlite3_stmt *)stmt, idx); }
static inline int64_t kmp_sys_sqlite_column_int64(kmp_sys_stmt *stmt, int idx) { return sqlite3_column_int64((sqlite3_stmt *)stmt, idx); }
static inline double kmp_sys_sqlite_column_double(kmp_sys_stmt *stmt, int idx) { return sqlite3_column_double((sqlite3_stmt *)stmt, idx); }
static inline const void *kmp_sys_sqlite_column_text(kmp_sys_stmt *stmt, int idx) {
    return (const void *)sqlite3_column_text((sqlite3_stmt *)stmt, idx);
}
static inline const void *kmp_sys_sqlite_column_blob(kmp_sys_stmt *stmt, int idx) {
    return sqlite3_column_blob((sqlite3_stmt *)stmt, idx);
}
static inline int kmp_sys_sqlite_column_bytes(kmp_sys_stmt *stmt, int idx) { return sqlite3_column_bytes((sqlite3_stmt *)stmt, idx); }
static inline int kmp_sys_sqlite_changes(kmp_sys_db *db) { return sqlite3_changes((sqlite3 *)db); }
static inline int64_t kmp_sys_sqlite_last_insert_rowid(kmp_sys_db *db) { return sqlite3_last_insert_rowid((sqlite3 *)db); }
static inline const char *kmp_sys_sqlite_errmsg(kmp_sys_db *db) { return sqlite3_errmsg((sqlite3 *)db); }

#else /* Linux (dlopen libsqlite3.so.0) & Windows (LoadLibraryA winsqlite3.dll) */

#if defined(_WIN32)
#include <windows.h>
#else
#include <dlfcn.h>
#include <pthread.h>
#endif

typedef int (*pfn_sqlite3_open_v2)(const char *, kmp_sys_db **, int, const char *);
typedef int (*pfn_sqlite3_close_v2)(kmp_sys_db *);
typedef int (*pfn_sqlite3_close)(kmp_sys_db *);
typedef int (*pfn_sqlite3_busy_timeout)(kmp_sys_db *, int);
typedef int (*pfn_sqlite3_exec)(kmp_sys_db *, const char *, int (*)(void *, int, char **, char **), void *, char **);
typedef int (*pfn_sqlite3_prepare_v2)(kmp_sys_db *, const char *, int, kmp_sys_stmt **, const char **);
typedef int (*pfn_sqlite3_finalize)(kmp_sys_stmt *);
typedef int (*pfn_sqlite3_step)(kmp_sys_stmt *);
typedef int (*pfn_sqlite3_bind_null)(kmp_sys_stmt *, int);
typedef int (*pfn_sqlite3_bind_int64)(kmp_sys_stmt *, int, int64_t);
typedef int (*pfn_sqlite3_bind_double)(kmp_sys_stmt *, int, double);
typedef int (*pfn_sqlite3_bind_text)(kmp_sys_stmt *, int, const char *, int, void (*)(void *));
typedef int (*pfn_sqlite3_bind_blob)(kmp_sys_stmt *, int, const void *, int, void (*)(void *));
typedef int (*pfn_sqlite3_column_count)(kmp_sys_stmt *);
typedef int (*pfn_sqlite3_column_type)(kmp_sys_stmt *, int);
typedef int64_t (*pfn_sqlite3_column_int64)(kmp_sys_stmt *, int);
typedef double (*pfn_sqlite3_column_double)(kmp_sys_stmt *, int);
typedef const unsigned char *(*pfn_sqlite3_column_text)(kmp_sys_stmt *, int);
typedef const void *(*pfn_sqlite3_column_blob)(kmp_sys_stmt *, int);
typedef int (*pfn_sqlite3_column_bytes)(kmp_sys_stmt *, int);
typedef int (*pfn_sqlite3_changes)(kmp_sys_db *);
typedef int64_t (*pfn_sqlite3_last_insert_rowid)(kmp_sys_db *);
typedef const char *(*pfn_sqlite3_errmsg)(kmp_sys_db *);

typedef struct {
    int init_done;
    int available;
    pfn_sqlite3_open_v2 open_v2;
    pfn_sqlite3_close_v2 close_v2;
    pfn_sqlite3_close close_v1;
    pfn_sqlite3_busy_timeout busy_timeout;
    pfn_sqlite3_exec exec;
    pfn_sqlite3_prepare_v2 prepare_v2;
    pfn_sqlite3_finalize finalize;
    pfn_sqlite3_step step;
    pfn_sqlite3_bind_null bind_null;
    pfn_sqlite3_bind_int64 bind_int64;
    pfn_sqlite3_bind_double bind_double;
    pfn_sqlite3_bind_text bind_text;
    pfn_sqlite3_bind_blob bind_blob;
    pfn_sqlite3_column_count column_count;
    pfn_sqlite3_column_type column_type;
    pfn_sqlite3_column_int64 column_int64;
    pfn_sqlite3_column_double column_double;
    pfn_sqlite3_column_text column_text;
    pfn_sqlite3_column_blob column_blob;
    pfn_sqlite3_column_bytes column_bytes;
    pfn_sqlite3_changes changes;
    pfn_sqlite3_last_insert_rowid last_insert_rowid;
    pfn_sqlite3_errmsg errmsg;
} kmp_sys_sqlite_api_t;

static kmp_sys_sqlite_api_t kmp_sys_api = {0};

#if defined(_WIN32)
static volatile LONG kmp_sys_lock = 0;
static inline void kmp_sys_acquire_lock(void) {
    while (InterlockedCompareExchange(&kmp_sys_lock, 1, 0) != 0) {
        Sleep(0);
    }
}
static inline void kmp_sys_release_lock(void) {
    InterlockedExchange(&kmp_sys_lock, 0);
}
static inline void *kmp_sys_open_lib(void) {
    HMODULE mod = LoadLibraryA("winsqlite3.dll");
    if (!mod) mod = LoadLibraryA("sqlite3.dll");
    return (void *)mod;
}
static inline void *kmp_sys_sym(void *lib, const char *name) {
    return (void *)GetProcAddress((HMODULE)lib, name);
}
#else
static pthread_mutex_t kmp_sys_mutex = PTHREAD_MUTEX_INITIALIZER;
static inline void kmp_sys_acquire_lock(void) { pthread_mutex_lock(&kmp_sys_mutex); }
static inline void kmp_sys_release_lock(void) { pthread_mutex_unlock(&kmp_sys_mutex); }
static inline void *kmp_sys_open_lib(void) {
    void *lib = dlopen("libsqlite3.so.0", RTLD_LAZY | RTLD_LOCAL);
    if (!lib) lib = dlopen("libsqlite3.so", RTLD_LAZY | RTLD_LOCAL);
    return lib;
}
static inline void *kmp_sys_sym(void *lib, const char *name) {
    return dlsym(lib, name);
}
#endif

static inline int kmp_sys_sqlite_ensure_loaded(void) {
    if (kmp_sys_api.init_done) return kmp_sys_api.available;
    kmp_sys_acquire_lock();
    if (!kmp_sys_api.init_done) {
        void *lib = kmp_sys_open_lib();
        if (lib != NULL) {
            kmp_sys_api.open_v2 = (pfn_sqlite3_open_v2)kmp_sys_sym(lib, "sqlite3_open_v2");
            kmp_sys_api.close_v2 = (pfn_sqlite3_close_v2)kmp_sys_sym(lib, "sqlite3_close_v2");
            kmp_sys_api.close_v1 = (pfn_sqlite3_close)kmp_sys_sym(lib, "sqlite3_close");
            kmp_sys_api.busy_timeout = (pfn_sqlite3_busy_timeout)kmp_sys_sym(lib, "sqlite3_busy_timeout");
            kmp_sys_api.exec = (pfn_sqlite3_exec)kmp_sys_sym(lib, "sqlite3_exec");
            kmp_sys_api.prepare_v2 = (pfn_sqlite3_prepare_v2)kmp_sys_sym(lib, "sqlite3_prepare_v2");
            kmp_sys_api.finalize = (pfn_sqlite3_finalize)kmp_sys_sym(lib, "sqlite3_finalize");
            kmp_sys_api.step = (pfn_sqlite3_step)kmp_sys_sym(lib, "sqlite3_step");
            kmp_sys_api.bind_null = (pfn_sqlite3_bind_null)kmp_sys_sym(lib, "sqlite3_bind_null");
            kmp_sys_api.bind_int64 = (pfn_sqlite3_bind_int64)kmp_sys_sym(lib, "sqlite3_bind_int64");
            kmp_sys_api.bind_double = (pfn_sqlite3_bind_double)kmp_sys_sym(lib, "sqlite3_bind_double");
            kmp_sys_api.bind_text = (pfn_sqlite3_bind_text)kmp_sys_sym(lib, "sqlite3_bind_text");
            kmp_sys_api.bind_blob = (pfn_sqlite3_bind_blob)kmp_sys_sym(lib, "sqlite3_bind_blob");
            kmp_sys_api.column_count = (pfn_sqlite3_column_count)kmp_sys_sym(lib, "sqlite3_column_count");
            kmp_sys_api.column_type = (pfn_sqlite3_column_type)kmp_sys_sym(lib, "sqlite3_column_type");
            kmp_sys_api.column_int64 = (pfn_sqlite3_column_int64)kmp_sys_sym(lib, "sqlite3_column_int64");
            kmp_sys_api.column_double = (pfn_sqlite3_column_double)kmp_sys_sym(lib, "sqlite3_column_double");
            kmp_sys_api.column_text = (pfn_sqlite3_column_text)kmp_sys_sym(lib, "sqlite3_column_text");
            kmp_sys_api.column_blob = (pfn_sqlite3_column_blob)kmp_sys_sym(lib, "sqlite3_column_blob");
            kmp_sys_api.column_bytes = (pfn_sqlite3_column_bytes)kmp_sys_sym(lib, "sqlite3_column_bytes");
            kmp_sys_api.changes = (pfn_sqlite3_changes)kmp_sys_sym(lib, "sqlite3_changes");
            kmp_sys_api.last_insert_rowid = (pfn_sqlite3_last_insert_rowid)kmp_sys_sym(lib, "sqlite3_last_insert_rowid");
            kmp_sys_api.errmsg = (pfn_sqlite3_errmsg)kmp_sys_sym(lib, "sqlite3_errmsg");
            kmp_sys_api.available = (
                kmp_sys_api.open_v2 && (kmp_sys_api.close_v2 || kmp_sys_api.close_v1) &&
                kmp_sys_api.exec && kmp_sys_api.prepare_v2 && kmp_sys_api.finalize &&
                kmp_sys_api.step && kmp_sys_api.bind_null && kmp_sys_api.bind_int64 &&
                kmp_sys_api.bind_double && kmp_sys_api.bind_text && kmp_sys_api.bind_blob &&
                kmp_sys_api.column_count && kmp_sys_api.column_type && kmp_sys_api.column_int64 &&
                kmp_sys_api.column_double && kmp_sys_api.column_text && kmp_sys_api.column_blob &&
                kmp_sys_api.column_bytes && kmp_sys_api.changes && kmp_sys_api.last_insert_rowid &&
                kmp_sys_api.errmsg
            ) ? 1 : 0;
        }
        kmp_sys_api.init_done = 1;
    }
    kmp_sys_release_lock();
    return kmp_sys_api.available;
}

static inline int kmp_sys_sqlite_open(const char *path, kmp_sys_db **out_db) {
    if (!kmp_sys_sqlite_ensure_loaded()) return -1;
    return kmp_sys_api.open_v2(
        path,
        out_db,
        KMP_SQLITE_OPEN_READWRITE | KMP_SQLITE_OPEN_CREATE | KMP_SQLITE_OPEN_FULLMUTEX,
        NULL
    );
}
static inline int kmp_sys_sqlite_close(kmp_sys_db *db) {
    if (!db) return KMP_SQLITE_OK;
    if (kmp_sys_api.close_v2) return kmp_sys_api.close_v2(db);
    return kmp_sys_api.close_v1(db);
}
static inline int kmp_sys_sqlite_busy_timeout(kmp_sys_db *db, int ms) {
    return kmp_sys_api.busy_timeout ? kmp_sys_api.busy_timeout(db, ms) : KMP_SQLITE_OK;
}
static inline int kmp_sys_sqlite_exec(kmp_sys_db *db, const char *sql) {
    return kmp_sys_api.exec(db, sql, NULL, NULL, NULL);
}
static inline int kmp_sys_sqlite_prepare(kmp_sys_db *db, const char *sql, int nbyte, kmp_sys_stmt **out_stmt) {
    return kmp_sys_api.prepare_v2(db, sql, nbyte, out_stmt, NULL);
}
static inline int kmp_sys_sqlite_finalize(kmp_sys_stmt *stmt) { return kmp_sys_api.finalize(stmt); }
static inline int kmp_sys_sqlite_step(kmp_sys_stmt *stmt) { return kmp_sys_api.step(stmt); }
static inline int kmp_sys_sqlite_bind_null(kmp_sys_stmt *stmt, int idx) { return kmp_sys_api.bind_null(stmt, idx); }
static inline int kmp_sys_sqlite_bind_int64(kmp_sys_stmt *stmt, int idx, int64_t val) { return kmp_sys_api.bind_int64(stmt, idx, val); }
static inline int kmp_sys_sqlite_bind_double(kmp_sys_stmt *stmt, int idx, double val) { return kmp_sys_api.bind_double(stmt, idx, val); }
static inline int kmp_sys_sqlite_bind_text(kmp_sys_stmt *stmt, int idx, const void *val, int nbyte) {
    return kmp_sys_api.bind_text(stmt, idx, (const char *)val, nbyte, KMP_SQLITE_TRANSIENT);
}
static inline int kmp_sys_sqlite_bind_blob(kmp_sys_stmt *stmt, int idx, const void *val, int nbyte) {
    return kmp_sys_api.bind_blob(stmt, idx, val, nbyte, KMP_SQLITE_TRANSIENT);
}
static inline int kmp_sys_sqlite_column_count(kmp_sys_stmt *stmt) { return kmp_sys_api.column_count(stmt); }
static inline int kmp_sys_sqlite_column_type(kmp_sys_stmt *stmt, int idx) { return kmp_sys_api.column_type(stmt, idx); }
static inline int64_t kmp_sys_sqlite_column_int64(kmp_sys_stmt *stmt, int idx) { return kmp_sys_api.column_int64(stmt, idx); }
static inline double kmp_sys_sqlite_column_double(kmp_sys_stmt *stmt, int idx) { return kmp_sys_api.column_double(stmt, idx); }
static inline const void *kmp_sys_sqlite_column_text(kmp_sys_stmt *stmt, int idx) {
    return (const void *)kmp_sys_api.column_text(stmt, idx);
}
static inline const void *kmp_sys_sqlite_column_blob(kmp_sys_stmt *stmt, int idx) {
    return kmp_sys_api.column_blob(stmt, idx);
}
static inline int kmp_sys_sqlite_column_bytes(kmp_sys_stmt *stmt, int idx) { return kmp_sys_api.column_bytes(stmt, idx); }
static inline int kmp_sys_sqlite_changes(kmp_sys_db *db) { return kmp_sys_api.changes(db); }
static inline int64_t kmp_sys_sqlite_last_insert_rowid(kmp_sys_db *db) { return kmp_sys_api.last_insert_rowid(db); }
static inline const char *kmp_sys_sqlite_errmsg(kmp_sys_db *db) {
    return (db && kmp_sys_api.errmsg) ? kmp_sys_api.errmsg(db) : "System SQLite library not found";
}

#endif
#endif
