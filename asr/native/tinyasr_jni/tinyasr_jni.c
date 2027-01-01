#include <jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"

#define TAG "ErciTinyAsr"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

typedef struct { tinyasr_models *models; } EngineHandle;
typedef struct { tinyasr_session *session; } SessionHandle;

static _Thread_local char g_last_error[512];

static void save_error(const char *text) {
    if (!text) text = "unknown";
    snprintf(g_last_error, sizeof(g_last_error), "%s", text);
}

static jbyteArray utf8_bytes(JNIEnv *env, const char *text) {
    if (!text) return NULL;
    size_t n = strlen(text);
    if (n > 16u * 1024u * 1024u) { save_error("json_too_large"); return NULL; }
    jbyteArray result = (*env)->NewByteArray(env, (jsize)n);
    if (!result) return NULL;
    (*env)->SetByteArrayRegion(env, result, 0, (jsize)n, (const jbyte *)text);
    return result;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)vm; (void)reserved;
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL Java_com_erci_asr_tiny_TinyAsrNative_nativeVersion(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)tinyasr_version();
}

JNIEXPORT jbyteArray JNICALL Java_com_erci_asr_tiny_TinyAsrNative_nativeLastError(JNIEnv *env, jobject thiz) {
    (void)thiz;
    return utf8_bytes(env, g_last_error);
}

JNIEXPORT jlong JNICALL Java_com_erci_asr_tiny_TinyAsrNative_nativeCreate(
        JNIEnv *env, jobject thiz, jstring model_path, jstring vad_path, jint threads) {
    (void)thiz;
    g_last_error[0] = '\0';
    if (!model_path || !vad_path) { save_error("missing_model_path"); return 0; }
    const char *model = (*env)->GetStringUTFChars(env, model_path, NULL);
    const char *vad = (*env)->GetStringUTFChars(env, vad_path, NULL);
    if (!model || !vad) {
        if (model) (*env)->ReleaseStringUTFChars(env, model_path, model);
        if (vad) (*env)->ReleaseStringUTFChars(env, vad_path, vad);
        save_error("path_encoding_failed");
        return 0;
    }
    char err[512]; err[0] = '\0';
    tinyasr_models *models = tinyasr_load_file(model, vad, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, model_path, model);
    (*env)->ReleaseStringUTFChars(env, vad_path, vad);
    if (!models) { save_error(err[0] ? err : "tinyasr_load_failed"); return 0; }
    int count = threads < 1 ? 1 : (threads > 8 ? 8 : threads);
    tinyasr_set_threads(models, (uint32_t)count);
    EngineHandle *handle = (EngineHandle *)calloc(1, sizeof(EngineHandle));
    if (!handle) { tinyasr_free(models); save_error("engine_alloc_failed"); return 0; }
    handle->models = models;
    return (jlong)(intptr_t)handle;
}

JNIEXPORT void JNICALL Java_com_erci_asr_tiny_TinyAsrNative_nativeDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    EngineHandle *engine = (EngineHandle *)(intptr_t)handle;
    if (!engine) return;
    tinyasr_models *models = engine->models;
    engine->models = NULL;
    free(engine);
    if (models) tinyasr_free(models);
}

JNIEXPORT jlong JNICALL Java_com_erci_asr_tiny_TinyAsrNative_nativeNewSession(
        JNIEnv *env, jobject thiz, jlong handle, jstring lang, jstring title, jstring description, jstring caption, jfloat score) {
    (void)thiz;
    g_last_error[0] = '\0';
    EngineHandle *engine = (EngineHandle *)(intptr_t)handle;
    if (!engine || !engine->models) { save_error("engine_closed"); return 0; }
    if (!lang) { save_error("missing_lang"); return 0; }
    const char *lang_utf8 = (*env)->GetStringUTFChars(env, lang, NULL);
    if (!lang_utf8) { save_error("lang_encoding_failed"); return 0; }
    char err[512]; err[0] = '\0';
    tinyasr_session *session = tinyasr_session_new(engine->models, lang_utf8, NULL, 0, 0, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, lang, lang_utf8);
    if (!session) { save_error(err[0] ? err : "session_new_failed"); return 0; }

    const char *title_u = NULL, *desc_u = NULL, *caption_u = NULL;
    if (title) title_u = (*env)->GetStringUTFChars(env, title, NULL);
    if (description) desc_u = (*env)->GetStringUTFChars(env, description, NULL);
    if (caption) caption_u = (*env)->GetStringUTFChars(env, caption, NULL);
    tinyasr_session_set_context(session, title_u, desc_u, caption_u, score);
    if (title_u) (*env)->ReleaseStringUTFChars(env, title, title_u);
    if (desc_u) (*env)->ReleaseStringUTFChars(env, description, desc_u);
    if (caption_u) (*env)->ReleaseStringUTFChars(env, caption, caption_u);

    SessionHandle *handle_out = (SessionHandle *)calloc(1, sizeof(SessionHandle));
    if (!handle_out) { tinyasr_session_free(session); save_error("session_alloc_failed"); return 0; }
    handle_out->session = session;
    return (jlong)(intptr_t)handle_out;
}

JNIEXPORT jbyteArray JNICALL Java_com_erci_asr_tiny_TinyAsrNative_nativePush(
        JNIEnv *env, jobject thiz, jlong session_handle, jfloatArray pcm, jint offset, jint count) {
    (void)thiz;
    g_last_error[0] = '\0';
    SessionHandle *session = (SessionHandle *)(intptr_t)session_handle;
    if (!session || !session->session || !pcm || count <= 0) { save_error("invalid_push_args"); return NULL; }
    jsize total = (*env)->GetArrayLength(env, pcm);
    if (offset < 0 || count < 0 || offset > total || count > total - offset) { save_error("push_bounds"); return NULL; }
    float *samples = (float *)malloc(sizeof(float) * (size_t)count);
    if (!samples) { save_error("push_alloc_failed"); return NULL; }
    (*env)->GetFloatArrayRegion(env, pcm, offset, count, samples);
    const char *json = tinyasr_session_push(session->session, samples, (size_t)count);
    free(samples);
    if (!json) { save_error("session_push_failed"); return NULL; }
    return utf8_bytes(env, json);
}

JNIEXPORT jbyteArray JNICALL Java_com_erci_asr_tiny_TinyAsrNative_nativeFinish(
        JNIEnv *env, jobject thiz, jlong session_handle) {
    (void)thiz;
    g_last_error[0] = '\0';
    SessionHandle *session = (SessionHandle *)(intptr_t)session_handle;
    if (!session || !session->session) { save_error("session_closed"); return NULL; }
    const char *json = tinyasr_session_finish(session->session);
    if (!json) { save_error("session_finish_failed"); return NULL; }
    return utf8_bytes(env, json);
}

JNIEXPORT void JNICALL Java_com_erci_asr_tiny_TinyAsrNative_nativeFreeSession(JNIEnv *env, jobject thiz, jlong session_handle) {
    (void)env; (void)thiz;
    SessionHandle *session = (SessionHandle *)(intptr_t)session_handle;
    if (!session) return;
    tinyasr_session *native = session->session;
    session->session = NULL;
    free(session);
    if (native) tinyasr_session_free(native);
}
