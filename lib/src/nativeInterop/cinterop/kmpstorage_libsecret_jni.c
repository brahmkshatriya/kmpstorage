#include <jni.h>
#include "kmpstorage_libsecret_impl.h"

static void throw_illegal_state(JNIEnv *env, const char *msg) {
    jclass ex_cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (ex_cls != NULL) {
        (*env)->ThrowNew(env, ex_cls, msg ? msg : "libsecret operation failed");
    }
}

JNIEXPORT jboolean JNICALL
Java_dev_brahmkshatriya_kmpstorage_JvmLibSecretNative_nativeIsAvailable(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return kmpstorage_libsecret_is_available() == 1 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_dev_brahmkshatriya_kmpstorage_JvmLibSecretNative_nativeGet(
    JNIEnv *env,
    jclass cls,
    jstring j_app,
    jstring j_scope,
    jstring j_key
) {
    (void)cls;
    const char *app = (*env)->GetStringUTFChars(env, j_app, NULL);
    const char *scope = (*env)->GetStringUTFChars(env, j_scope, NULL);
    const char *key = (*env)->GetStringUTFChars(env, j_key, NULL);
    char *out_value = NULL;
    char *out_error = NULL;
    int rc = kmpstorage_libsecret_get(app, scope, key, &out_value, &out_error);
    (*env)->ReleaseStringUTFChars(env, j_app, app);
    (*env)->ReleaseStringUTFChars(env, j_scope, scope);
    (*env)->ReleaseStringUTFChars(env, j_key, key);

    if (rc < 0) {
        throw_illegal_state(env, out_error);
        kmpstorage_libsecret_free_string(out_error);
        kmpstorage_libsecret_free_string(out_value);
        return NULL;
    }
    if (rc == 0 || !out_value) {
        kmpstorage_libsecret_free_string(out_value);
        return NULL;
    }
    jstring res = (*env)->NewStringUTF(env, out_value);
    kmpstorage_libsecret_free_string(out_value);
    return res;
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_kmpstorage_JvmLibSecretNative_nativePut(
    JNIEnv *env,
    jclass cls,
    jstring j_app,
    jstring j_scope,
    jstring j_key,
    jstring j_label,
    jstring j_value
) {
    (void)cls;
    const char *app = (*env)->GetStringUTFChars(env, j_app, NULL);
    const char *scope = (*env)->GetStringUTFChars(env, j_scope, NULL);
    const char *key = (*env)->GetStringUTFChars(env, j_key, NULL);
    const char *label = (*env)->GetStringUTFChars(env, j_label, NULL);
    const char *value = (*env)->GetStringUTFChars(env, j_value, NULL);
    char *out_error = NULL;
    int rc = kmpstorage_libsecret_put(app, scope, key, label, value, &out_error);
    (*env)->ReleaseStringUTFChars(env, j_app, app);
    (*env)->ReleaseStringUTFChars(env, j_scope, scope);
    (*env)->ReleaseStringUTFChars(env, j_key, key);
    (*env)->ReleaseStringUTFChars(env, j_label, label);
    (*env)->ReleaseStringUTFChars(env, j_value, value);

    if (rc != 1) {
        throw_illegal_state(env, out_error ? out_error : "libsecret failed to store secret");
        kmpstorage_libsecret_free_string(out_error);
    }
}

JNIEXPORT jboolean JNICALL
Java_dev_brahmkshatriya_kmpstorage_JvmLibSecretNative_nativeRemove(
    JNIEnv *env,
    jclass cls,
    jstring j_app,
    jstring j_scope,
    jstring j_key
) {
    (void)cls;
    const char *app = (*env)->GetStringUTFChars(env, j_app, NULL);
    const char *scope = (*env)->GetStringUTFChars(env, j_scope, NULL);
    const char *key = (*env)->GetStringUTFChars(env, j_key, NULL);
    char *out_error = NULL;
    int rc = kmpstorage_libsecret_remove(app, scope, key, &out_error);
    (*env)->ReleaseStringUTFChars(env, j_app, app);
    (*env)->ReleaseStringUTFChars(env, j_scope, scope);
    (*env)->ReleaseStringUTFChars(env, j_key, key);

    if (rc < 0) {
        throw_illegal_state(env, out_error);
        kmpstorage_libsecret_free_string(out_error);
        return JNI_FALSE;
    }
    return rc == 1 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_kmpstorage_JvmLibSecretNative_nativeClearScope(
    JNIEnv *env,
    jclass cls,
    jstring j_app,
    jstring j_scope
) {
    (void)cls;
    const char *app = (*env)->GetStringUTFChars(env, j_app, NULL);
    const char *scope = (*env)->GetStringUTFChars(env, j_scope, NULL);
    char *out_error = NULL;
    int rc = kmpstorage_libsecret_clear_scope(app, scope, &out_error);
    (*env)->ReleaseStringUTFChars(env, j_app, app);
    (*env)->ReleaseStringUTFChars(env, j_scope, scope);

    if (rc < 0) {
        throw_illegal_state(env, out_error);
        kmpstorage_libsecret_free_string(out_error);
    }
}
