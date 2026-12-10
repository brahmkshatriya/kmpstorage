#ifndef KMPSTORAGE_LIBSECRET_IMPL_H
#define KMPSTORAGE_LIBSECRET_IMPL_H

#include <dlfcn.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef int kmpstorage_gboolean;

typedef struct {
    uint32_t domain;
    int code;
    char *message;
} kmpstorage_GError;

typedef void *(*kmpstorage_secret_schema_new_fn)(
    const char *name,
    int flags,
    ...
);

typedef kmpstorage_gboolean (*kmpstorage_secret_password_store_sync_fn)(
    const void *schema,
    const char *collection,
    const char *label,
    const char *password,
    void *cancellable,
    kmpstorage_GError **error,
    ...
);

typedef char *(*kmpstorage_secret_password_lookup_sync_fn)(
    const void *schema,
    void *cancellable,
    kmpstorage_GError **error,
    ...
);

typedef kmpstorage_gboolean (*kmpstorage_secret_password_clear_sync_fn)(
    const void *schema,
    void *cancellable,
    kmpstorage_GError **error,
    ...
);

typedef void (*kmpstorage_secret_password_free_fn)(char *password);
typedef void (*kmpstorage_g_error_free_fn)(kmpstorage_GError *error);

static pthread_mutex_t kmpstorage_libsecret_mutex = PTHREAD_MUTEX_INITIALIZER;
static int kmpstorage_libsecret_init_done = 0;
static int kmpstorage_libsecret_probe_done = 0;
static int kmpstorage_libsecret_probe_ok = 0;

static void *kmpstorage_libsecret_handle = NULL;
static void *kmpstorage_glib_handle = NULL;
static void *kmpstorage_secret_schema = NULL;

static kmpstorage_secret_schema_new_fn fn_secret_schema_new = NULL;
static kmpstorage_secret_password_store_sync_fn fn_secret_password_store_sync = NULL;
static kmpstorage_secret_password_lookup_sync_fn fn_secret_password_lookup_sync = NULL;
static kmpstorage_secret_password_clear_sync_fn fn_secret_password_clear_sync = NULL;
static kmpstorage_secret_password_free_fn fn_secret_password_free = NULL;
static kmpstorage_g_error_free_fn fn_g_error_free = NULL;

static char *kmpstorage_dup_cstr(const char *s) {
    if (!s) return NULL;
    size_t len = strlen(s);
    char *copy = (char *)malloc(len + 1);
    if (!copy) return NULL;
    memcpy(copy, s, len + 1);
    return copy;
}

static void kmpstorage_capture_gerror(kmpstorage_GError **err, char **out_error) {
    if (!err || !*err) return;
    if (out_error) {
        const char *msg = (*err)->message ? (*err)->message : "libsecret call failed";
        *out_error = kmpstorage_dup_cstr(msg);
    }
    if (fn_g_error_free) {
        fn_g_error_free(*err);
    }
    *err = NULL;
}

static int kmpstorage_libsecret_ensure_loaded_locked(void) {
    if (kmpstorage_libsecret_init_done) {
        return kmpstorage_secret_schema != NULL ? 1 : 0;
    }
    kmpstorage_libsecret_init_done = 1;

    kmpstorage_libsecret_handle = dlopen("libsecret-1.so.0", RTLD_LAZY | RTLD_LOCAL);
    if (!kmpstorage_libsecret_handle) {
        kmpstorage_libsecret_handle = dlopen("libsecret-1.so", RTLD_LAZY | RTLD_LOCAL);
    }
    if (!kmpstorage_libsecret_handle) {
        return 0;
    }

    fn_secret_schema_new = (kmpstorage_secret_schema_new_fn)dlsym(kmpstorage_libsecret_handle, "secret_schema_new");
    fn_secret_password_store_sync = (kmpstorage_secret_password_store_sync_fn)dlsym(kmpstorage_libsecret_handle, "secret_password_store_sync");
    fn_secret_password_lookup_sync = (kmpstorage_secret_password_lookup_sync_fn)dlsym(kmpstorage_libsecret_handle, "secret_password_lookup_sync");
    fn_secret_password_clear_sync = (kmpstorage_secret_password_clear_sync_fn)dlsym(kmpstorage_libsecret_handle, "secret_password_clear_sync");
    fn_secret_password_free = (kmpstorage_secret_password_free_fn)dlsym(kmpstorage_libsecret_handle, "secret_password_free");
    fn_g_error_free = (kmpstorage_g_error_free_fn)dlsym(kmpstorage_libsecret_handle, "g_error_free");

    if (!fn_g_error_free) {
        kmpstorage_glib_handle = dlopen("libglib-2.0.so.0", RTLD_LAZY | RTLD_LOCAL);
        if (!kmpstorage_glib_handle) {
            kmpstorage_glib_handle = dlopen("libglib-2.0.so", RTLD_LAZY | RTLD_LOCAL);
        }
        if (kmpstorage_glib_handle) {
            fn_g_error_free = (kmpstorage_g_error_free_fn)dlsym(kmpstorage_glib_handle, "g_error_free");
        }
    }

    if (!fn_secret_schema_new ||
        !fn_secret_password_store_sync ||
        !fn_secret_password_lookup_sync ||
        !fn_secret_password_clear_sync ||
        !fn_secret_password_free) {
        return 0;
    }

    /* SECRET_SCHEMA_NONE = 0, SECRET_SCHEMA_ATTRIBUTE_STRING = 0 */
    kmpstorage_secret_schema = fn_secret_schema_new(
        "dev.brahmkshatriya.kmpstorage",
        0,
        "app", 0,
        "scope", 0,
        "key", 0,
        (const char *)NULL
    );
    return kmpstorage_secret_schema != NULL ? 1 : 0;
}

static inline int kmpstorage_libsecret_is_available(void) {
    pthread_mutex_lock(&kmpstorage_libsecret_mutex);
    if (kmpstorage_libsecret_probe_done) {
        int cached = kmpstorage_libsecret_probe_ok;
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        return cached;
    }
    if (!kmpstorage_libsecret_ensure_loaded_locked()) {
        kmpstorage_libsecret_probe_done = 1;
        kmpstorage_libsecret_probe_ok = 0;
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        return 0;
    }
    kmpstorage_GError *err = NULL;
    char *pw = fn_secret_password_lookup_sync(
        kmpstorage_secret_schema,
        NULL,
        &err,
        "app", "__kmpstorage_probe__",
        "scope", "__probe__",
        "key", "__probe__",
        (const char *)NULL
    );
    if (pw) {
        fn_secret_password_free(pw);
    }
    if (err) {
        if (fn_g_error_free) {
            fn_g_error_free(err);
        }
        kmpstorage_libsecret_probe_ok = 0;
    } else {
        kmpstorage_libsecret_probe_ok = 1;
    }
    kmpstorage_libsecret_probe_done = 1;
    int result = kmpstorage_libsecret_probe_ok;
    pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
    return result;
}

static inline int kmpstorage_libsecret_get(
    const char *app,
    const char *scope,
    const char *key,
    char **out_value,
    char **out_error
) {
    if (out_value) *out_value = NULL;
    if (out_error) *out_error = NULL;
    if (!app || !scope || !key) {
        if (out_error) *out_error = kmpstorage_dup_cstr("libsecret arguments must not be null");
        return -1;
    }
    pthread_mutex_lock(&kmpstorage_libsecret_mutex);
    if (!kmpstorage_libsecret_ensure_loaded_locked()) {
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        if (out_error) *out_error = kmpstorage_dup_cstr("libsecret shared library is unavailable");
        return -1;
    }
    kmpstorage_GError *err = NULL;
    char *pw = fn_secret_password_lookup_sync(
        kmpstorage_secret_schema,
        NULL,
        &err,
        "app", app,
        "scope", scope,
        "key", key,
        (const char *)NULL
    );
    if (err) {
        if (pw) fn_secret_password_free(pw);
        kmpstorage_capture_gerror(&err, out_error);
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        return -1;
    }
    if (!pw) {
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        return 0;
    }
    char *dup = kmpstorage_dup_cstr(pw);
    fn_secret_password_free(pw);
    pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
    if (!dup) {
        if (out_error) *out_error = kmpstorage_dup_cstr("out of memory");
        return -1;
    }
    if (out_value) {
        *out_value = dup;
    } else {
        free(dup);
    }
    return 1;
}

static inline int kmpstorage_libsecret_put(
    const char *app,
    const char *scope,
    const char *key,
    const char *label,
    const char *value,
    char **out_error
) {
    if (out_error) *out_error = NULL;
    if (!app || !scope || !key || !label || !value) {
        if (out_error) *out_error = kmpstorage_dup_cstr("libsecret arguments must not be null");
        return -1;
    }
    pthread_mutex_lock(&kmpstorage_libsecret_mutex);
    if (!kmpstorage_libsecret_ensure_loaded_locked()) {
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        if (out_error) *out_error = kmpstorage_dup_cstr("libsecret shared library is unavailable");
        return -1;
    }
    kmpstorage_GError *err = NULL;
    kmpstorage_gboolean ok = fn_secret_password_store_sync(
        kmpstorage_secret_schema,
        "default",
        label,
        value,
        NULL,
        &err,
        "app", app,
        "scope", scope,
        "key", key,
        (const char *)NULL
    );
    if (err) {
        kmpstorage_capture_gerror(&err, out_error);
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        return -1;
    }
    pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
    return ok ? 1 : 0;
}

static inline int kmpstorage_libsecret_remove(
    const char *app,
    const char *scope,
    const char *key,
    char **out_error
) {
    if (out_error) *out_error = NULL;
    if (!app || !scope || !key) {
        if (out_error) *out_error = kmpstorage_dup_cstr("libsecret arguments must not be null");
        return -1;
    }
    pthread_mutex_lock(&kmpstorage_libsecret_mutex);
    if (!kmpstorage_libsecret_ensure_loaded_locked()) {
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        if (out_error) *out_error = kmpstorage_dup_cstr("libsecret shared library is unavailable");
        return -1;
    }
    kmpstorage_GError *err = NULL;
    kmpstorage_gboolean removed = fn_secret_password_clear_sync(
        kmpstorage_secret_schema,
        NULL,
        &err,
        "app", app,
        "scope", scope,
        "key", key,
        (const char *)NULL
    );
    if (err) {
        kmpstorage_capture_gerror(&err, out_error);
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        return -1;
    }
    pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
    return removed ? 1 : 0;
}

static inline int kmpstorage_libsecret_clear_scope(
    const char *app,
    const char *scope,
    char **out_error
) {
    if (out_error) *out_error = NULL;
    if (!app || !scope) {
        if (out_error) *out_error = kmpstorage_dup_cstr("libsecret arguments must not be null");
        return -1;
    }
    pthread_mutex_lock(&kmpstorage_libsecret_mutex);
    if (!kmpstorage_libsecret_ensure_loaded_locked()) {
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        if (out_error) *out_error = kmpstorage_dup_cstr("libsecret shared library is unavailable");
        return -1;
    }
    kmpstorage_GError *err = NULL;
    kmpstorage_gboolean cleared = fn_secret_password_clear_sync(
        kmpstorage_secret_schema,
        NULL,
        &err,
        "app", app,
        "scope", scope,
        (const char *)NULL
    );
    if (err) {
        kmpstorage_capture_gerror(&err, out_error);
        pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
        return -1;
    }
    pthread_mutex_unlock(&kmpstorage_libsecret_mutex);
    return cleared ? 1 : 0;
}

static inline void kmpstorage_libsecret_free_string(char *str) {
    free(str);
}

#endif /* KMPSTORAGE_LIBSECRET_IMPL_H */
