#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"

static _Thread_local char g_last_err[512] = {0};

static void set_err(const char *msg) {
    if (!msg) {
        g_last_err[0] = '\0';
        return;
    }
    strncpy(g_last_err, msg, sizeof(g_last_err) - 1);
    g_last_err[sizeof(g_last_err) - 1] = '\0';
}

JNIEXPORT jint JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_version(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jint)tinyasr_version();
}

JNIEXPORT jstring JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_getLastError(JNIEnv *env, jobject thiz) {
    (void)thiz;
    return (*env)->NewStringUTF(env, g_last_err);
}

JNIEXPORT jlong JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_loadFile(
    JNIEnv *env, jobject thiz, jstring jAsrPath, jstring jVadPath, jint threads
) {
    (void)thiz;
    set_err("");
    if (!jAsrPath || !jVadPath) {
        set_err("null model path");
        return 0;
    }
    const char *asrPath = (*env)->GetStringUTFChars(env, jAsrPath, NULL);
    const char *vadPath = (*env)->GetStringUTFChars(env, jVadPath, NULL);
    char err[512] = {0};
    tinyasr_models *m = tinyasr_load_file(asrPath, vadPath, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, jAsrPath, asrPath);
    (*env)->ReleaseStringUTFChars(env, jVadPath, vadPath);
    if (!m) {
        set_err(err[0] ? err : "tinyasr_load_file failed");
        return 0;
    }
    if (threads > 1) {
        tinyasr_set_threads(m, (uint32_t)threads);
    }
    return (jlong)(uintptr_t)m;
}

JNIEXPORT void JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_freeModels(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    if (handle != 0) {
        tinyasr_free((tinyasr_models *)(uintptr_t)handle);
    }
}

JNIEXPORT jobjectArray JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_listLanguages(JNIEnv *env, jobject thiz, jlong handle) {
    (void)thiz;
    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)handle;
    uint32_t count = m ? tinyasr_lang_count(m) : 0;
    jobjectArray arr = (*env)->NewObjectArray(env, (jsize)count, strCls, NULL);
    for (uint32_t i = 0; i < count; i++) {
        const char *code = tinyasr_lang(m, i);
        jstring s = (*env)->NewStringUTF(env, code ? code : "");
        (*env)->SetObjectArrayElement(env, arr, (jsize)i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    return arr;
}

JNIEXPORT jlong JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_sessionNew(
    JNIEnv *env, jobject thiz, jlong modelsHandle, jstring jLang, jint beam, jboolean lowCpu
) {
    (void)thiz;
    set_err("");
    if (modelsHandle == 0 || !jLang) {
        set_err("invalid models handle or language");
        return 0;
    }
    const char *lang = (*env)->GetStringUTFChars(env, jLang, NULL);
    char err[512] = {0};
    tinyasr_session *s = tinyasr_session_new(
        (const tinyasr_models *)(uintptr_t)modelsHandle,
        lang,
        NULL,
        (uint32_t)(beam > 0 ? beam : 0),
        lowCpu ? 1 : 0,
        err,
        sizeof(err)
    );
    (*env)->ReleaseStringUTFChars(env, jLang, lang);
    if (!s) {
        set_err(err[0] ? err : "tinyasr_session_new failed");
        return 0;
    }
    return (jlong)(uintptr_t)s;
}

JNIEXPORT void JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_sessionSetContext(
    JNIEnv *env, jobject thiz, jlong sessionHandle,
    jstring jTitle, jstring jDesc, jstring jCaption, jfloat score
) {
    (void)thiz;
    if (sessionHandle == 0) return;
    const char *title = jTitle ? (*env)->GetStringUTFChars(env, jTitle, NULL) : NULL;
    const char *desc = jDesc ? (*env)->GetStringUTFChars(env, jDesc, NULL) : NULL;
    const char *caption = jCaption ? (*env)->GetStringUTFChars(env, jCaption, NULL) : NULL;
    tinyasr_session_set_context((tinyasr_session *)(uintptr_t)sessionHandle, title, desc, caption, score);
    if (title) (*env)->ReleaseStringUTFChars(env, jTitle, title);
    if (desc) (*env)->ReleaseStringUTFChars(env, jDesc, desc);
    if (caption) (*env)->ReleaseStringUTFChars(env, jCaption, caption);
}

JNIEXPORT jstring JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_sessionPush(
    JNIEnv *env, jobject thiz, jlong sessionHandle, jfloatArray jPcm
) {
    (void)thiz;
    if (sessionHandle == 0 || !jPcm) return NULL;
    jsize len = (*env)->GetArrayLength(env, jPcm);
    if (len <= 0) return NULL;
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jPcm, NULL);
    if (!pcm) return NULL;
    const char *json = tinyasr_session_push((tinyasr_session *)(uintptr_t)sessionHandle, pcm, (size_t)len);
    (*env)->ReleaseFloatArrayElements(env, jPcm, pcm, JNI_ABORT);
    return json ? (*env)->NewStringUTF(env, json) : NULL;
}

JNIEXPORT jstring JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_sessionFinish(
    JNIEnv *env, jobject thiz, jlong sessionHandle
) {
    (void)thiz;
    if (sessionHandle == 0) return NULL;
    const char *json = tinyasr_session_finish((tinyasr_session *)(uintptr_t)sessionHandle);
    return json ? (*env)->NewStringUTF(env, json) : NULL;
}

JNIEXPORT void JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_sessionFree(
    JNIEnv *env, jobject thiz, jlong sessionHandle
) {
    (void)env;
    (void)thiz;
    if (sessionHandle != 0) {
        tinyasr_session_free((tinyasr_session *)(uintptr_t)sessionHandle);
    }
}

JNIEXPORT jlong JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_fileNew(
    JNIEnv *env, jobject thiz, jlong modelsHandle, jstring jLang, jint beam
) {
    (void)thiz;
    set_err("");
    if (modelsHandle == 0 || !jLang) {
        set_err("invalid models handle or language");
        return 0;
    }
    const char *lang = (*env)->GetStringUTFChars(env, jLang, NULL);
    char err[512] = {0};
    tinyasr_file *f = tinyasr_file_new(
        (const tinyasr_models *)(uintptr_t)modelsHandle,
        lang,
        (uint32_t)(beam > 0 ? beam : 0),
        err,
        sizeof(err)
    );
    (*env)->ReleaseStringUTFChars(env, jLang, lang);
    if (!f) {
        set_err(err[0] ? err : "tinyasr_file_new failed");
        return 0;
    }
    return (jlong)(uintptr_t)f;
}

JNIEXPORT void JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_fileSetContext(
    JNIEnv *env, jobject thiz, jlong fileHandle,
    jstring jTitle, jstring jDesc, jstring jCaption, jfloat score
) {
    (void)thiz;
    if (fileHandle == 0) return;
    const char *title = jTitle ? (*env)->GetStringUTFChars(env, jTitle, NULL) : NULL;
    const char *desc = jDesc ? (*env)->GetStringUTFChars(env, jDesc, NULL) : NULL;
    const char *caption = jCaption ? (*env)->GetStringUTFChars(env, jCaption, NULL) : NULL;
    tinyasr_file_set_context((tinyasr_file *)(uintptr_t)fileHandle, title, desc, caption, score);
    if (title) (*env)->ReleaseStringUTFChars(env, jTitle, title);
    if (desc) (*env)->ReleaseStringUTFChars(env, jDesc, desc);
    if (caption) (*env)->ReleaseStringUTFChars(env, jCaption, caption);
}

JNIEXPORT void JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_filePush(
    JNIEnv *env, jobject thiz, jlong fileHandle, jfloatArray jPcm
) {
    (void)thiz;
    if (fileHandle == 0 || !jPcm) return;
    jsize len = (*env)->GetArrayLength(env, jPcm);
    if (len <= 0) return;
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jPcm, NULL);
    if (!pcm) return;
    tinyasr_file_push((tinyasr_file *)(uintptr_t)fileHandle, pcm, (size_t)len);
    (*env)->ReleaseFloatArrayElements(env, jPcm, pcm, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_fileFinish(
    JNIEnv *env, jobject thiz, jlong fileHandle
) {
    (void)env;
    (void)thiz;
    if (fileHandle != 0) {
        tinyasr_file_finish((tinyasr_file *)(uintptr_t)fileHandle);
    }
}

JNIEXPORT jstring JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_fileNext(
    JNIEnv *env, jobject thiz, jlong fileHandle
) {
    (void)thiz;
    if (fileHandle == 0) return NULL;
    const char *json = tinyasr_file_next((tinyasr_file *)(uintptr_t)fileHandle);
    return json ? (*env)->NewStringUTF(env, json) : NULL;
}

JNIEXPORT void JNICALL
Java_com_ping_verbead_engine_TinyAsrNative_fileFree(
    JNIEnv *env, jobject thiz, jlong fileHandle
) {
    (void)env;
    (void)thiz;
    if (fileHandle != 0) {
        tinyasr_file_free((tinyasr_file *)(uintptr_t)fileHandle);
    }
}
