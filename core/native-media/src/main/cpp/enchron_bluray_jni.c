#include "enchron_jni_common.h"
#include "enchron_trace.h"
#include "vendor/BluRayDiscBridge.h"

#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct EnchronBdIoContext {
    jobject callback_ref;
    jmethodID read_at_mid;
    jmethodID is_cancelled_mid;
    jbyteArray transfer_array;
    int transfer_cap;
    atomic_bool interrupted;
} EnchronBdIoContext;

static int64_t bd_jni_image_read_at(void *context, int64_t offset, uint8_t *buffer, int64_t count) {
    EnchronBdIoContext *ctx = (EnchronBdIoContext *)context;
    if (!ctx || !ctx->callback_ref || offset < 0 || count <= 0) {
        return -1;
    }
    if (atomic_load(&ctx->interrupted)) {
        return -1;
    }
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    if (!env) {
        return -1;
    }
    int chunk = count > 262144 ? 262144 : (int)count;
    if (!ctx->transfer_array || ctx->transfer_cap < chunk) {
        if (ctx->transfer_array) {
            (*env)->DeleteGlobalRef(env, ctx->transfer_array);
            ctx->transfer_array = NULL;
        }
        jbyteArray local_arr = (*env)->NewByteArray(env, chunk);
        if (!local_arr) {
            enchron_detach_env(did_attach);
            return -1;
        }
        ctx->transfer_array = (jbyteArray)(*env)->NewGlobalRef(env, local_arr);
        (*env)->DeleteLocalRef(env, local_arr);
        ctx->transfer_cap = chunk;
    }
    jint got = (*env)->CallIntMethod(
        env,
        ctx->callback_ref,
        ctx->read_at_mid,
        (jlong)offset,
        ctx->transfer_array,
        (jint)chunk
    );
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        enchron_detach_env(did_attach);
        return -1;
    }
    if (got > 0) {
        (*env)->GetByteArrayRegion(env, ctx->transfer_array, 0, got, (jbyte *)buffer);
    }
    enchron_detach_env(did_attach);
    return (int64_t)got;
}

static bool bd_jni_is_cancelled(void *context) {
    EnchronBdIoContext *ctx = (EnchronBdIoContext *)context;
    if (!ctx) {
        return true;
    }
    if (atomic_load(&ctx->interrupted)) {
        return true;
    }
    if (!ctx->callback_ref || !ctx->is_cancelled_mid) {
        return false;
    }
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    if (!env) {
        return false;
    }
    jboolean cancelled = (*env)->CallBooleanMethod(env, ctx->callback_ref, ctx->is_cancelled_mid);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        cancelled = JNI_TRUE;
    }
    enchron_detach_env(did_attach);
    return cancelled == JNI_TRUE;
}

static void bd_jni_set_interrupted(void *context, bool interrupted) {
    EnchronBdIoContext *ctx = (EnchronBdIoContext *)context;
    if (ctx) {
        atomic_store(&ctx->interrupted, interrupted);
    }
}

static void bd_jni_context_close(void *context) {
    EnchronBdIoContext *ctx = (EnchronBdIoContext *)context;
    if (!ctx) {
        return;
    }
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    if (env) {
        if (ctx->callback_ref) (*env)->DeleteGlobalRef(env, ctx->callback_ref);
        if (ctx->transfer_array) (*env)->DeleteGlobalRef(env, ctx->transfer_array);
        enchron_detach_env(did_attach);
    }
    free(ctx);
}

static EnchronBdIoContext *create_bd_io_context(JNIEnv *env, jobject callbackObj) {
    if (!callbackObj) {
        return NULL;
    }
    jclass cls = (*env)->GetObjectClass(env, callbackObj);
    if (!cls) {
        return NULL;
    }
    jmethodID read_mid = (*env)->GetMethodID(env, cls, "readAt", "(J[BI)I");
    jmethodID cancel_mid = (*env)->GetMethodID(env, cls, "isCancelled", "()Z");
    (*env)->DeleteLocalRef(env, cls);
    if (!read_mid) {
        return NULL;
    }
    EnchronBdIoContext *ctx = (EnchronBdIoContext *)calloc(1, sizeof(EnchronBdIoContext));
    if (!ctx) {
        return NULL;
    }
    ctx->callback_ref = (*env)->NewGlobalRef(env, callbackObj);
    ctx->read_at_mid = read_mid;
    ctx->is_cancelled_mid = cancel_mid;
    atomic_store(&ctx->interrupted, false);
    return ctx;
}

static jstring catalog_to_json(JNIEnv *env, PBBlurayCatalog *catalog, const char *err_msg) {
    EnchronStrBuf sb;
    enchron_sb_init(&sb);
    enchron_sb_append(&sb, "{");
    if (!catalog) {
        enchron_sb_append(&sb, "\"ok\":false,\"error\":");
        enchron_sb_append_json_str(&sb, err_msg ? err_msg : "bluray catalog open failed");
        enchron_sb_append(&sb, ",\"titles\":[]}");
        jstring out = (*env)->NewStringUTF(env, sb.data ? sb.data : "{}");
        enchron_sb_free(&sb);
        return out;
    }
    uint32_t count = PBBlurayCatalogCount(catalog);
    enchron_sb_append(&sb, "\"ok\":true,\"titles\":[");
    for (uint32_t i = 0; i < count; ++i) {
        PBBlurayTitleInfo ti;
        if (!PBBlurayCatalogTitleAt(catalog, i, &ti)) {
            continue;
        }
        if (i > 0) enchron_sb_append(&sb, ",");
        enchron_sb_append(&sb, "{");
        enchron_sb_append_fmt(&sb, "\"playlistId\":%u", ti.playlistID);
        enchron_sb_append_fmt(&sb, ",\"duration90k\":%llu", (unsigned long long)ti.duration90k);
        enchron_sb_append_fmt(&sb, ",\"clipCount\":%u", ti.clipCount);
        enchron_sb_append_fmt(&sb, ",\"chapterCount\":%u", ti.chapterCount);
        enchron_sb_append_fmt(&sb, ",\"isMain\":%s", ti.isMain ? "true" : "false");
        enchron_sb_append(&sb, ",\"name\":");
        enchron_sb_append_json_str(&sb, ti.optionalName);
        enchron_sb_append(&sb, ",\"streams\":[");
        PBBlurayClipInfo clip;
        if (ti.clipCount > 0 && PBBlurayCatalogClipAt(catalog, i, 0, &clip)) {
            for (uint32_t s = 0; s < clip.streamCount; ++s) {
                PBBlurayStreamInfo si;
                if (!PBBlurayCatalogStreamAt(catalog, i, 0, s, &si)) {
                    continue;
                }
                if (s > 0) enchron_sb_append(&sb, ",");
                enchron_sb_append_fmt(
                    &sb,
                    "{\"pid\":%u,\"codingType\":%u,\"kind\":%u,\"language\":",
                    (unsigned int)si.pid,
                    (unsigned int)si.codingType,
                    (unsigned int)si.kind
                );
                enchron_sb_append_json_str(&sb, si.language);
                enchron_sb_append(&sb, "}");
            }
        }
        enchron_sb_append(&sb, "]}");
    }
    enchron_sb_append(&sb, "]}");
    PBBlurayCatalogClose(catalog);
    jstring out = (*env)->NewStringUTF(env, sb.data ? sb.data : "{}");
    enchron_sb_free(&sb);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeInspectCatalogPath(
    JNIEnv *env,
    jobject thiz,
    jstring jpath
) {
    (void)thiz;
    if (!jpath) {
        return catalog_to_json(env, NULL, "null path");
    }
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    char err[256] = {0};
    PBBlurayCatalog *cat = PBBlurayCatalogOpen(path, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return catalog_to_json(env, cat, err);
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeInspectCatalogByteSource(
    JNIEnv *env,
    jobject thiz,
    jobject callbackObj
) {
    (void)thiz;
    EnchronBdIoContext *ctx = create_bd_io_context(env, callbackObj);
    if (!ctx) {
        return catalog_to_json(env, NULL, "invalid callback");
    }
    PBBlurayIOCallbacks io;
    memset(&io, 0, sizeof(io));
    io.context = ctx;
    io.imageReadAt = bd_jni_image_read_at;
    io.isCancelled = bd_jni_is_cancelled;
    io.setInterrupted = bd_jni_set_interrupted;
    io.contextClose = bd_jni_context_close;
    char err[256] = {0};
    PBBlurayCatalog *cat = PBBlurayCatalogOpenWithIO(PBBlurayAccessImage, &io, err, sizeof(err));
    return catalog_to_json(env, cat, err);
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeOpenReaderPath(
    JNIEnv *env,
    jobject thiz,
    jstring jpath,
    jint playlistId
) {
    (void)thiz;
    if (!jpath) {
        return 0;
    }
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    char err[256] = {0};
    PBBlurayReader *reader = PBBlurayOpen(path, (uint32_t)playlistId, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return (jlong)(intptr_t)reader;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeOpenReaderByteSource(
    JNIEnv *env,
    jobject thiz,
    jobject callbackObj,
    jint playlistId
) {
    (void)thiz;
    EnchronBdIoContext *ctx = create_bd_io_context(env, callbackObj);
    if (!ctx) {
        return 0;
    }
    PBBlurayIOCallbacks io;
    memset(&io, 0, sizeof(io));
    io.context = ctx;
    io.imageReadAt = bd_jni_image_read_at;
    io.isCancelled = bd_jni_is_cancelled;
    io.setInterrupted = bd_jni_set_interrupted;
    io.contextClose = bd_jni_context_close;
    char err[256] = {0};
    PBBlurayReader *reader = PBBlurayOpenWithIO(PBBlurayAccessImage, &io, (uint32_t)playlistId, err, sizeof(err));
    return (jlong)(intptr_t)reader;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeRead(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jbyteArray buffer,
    jint offset,
    jint count
) {
    (void)thiz;
    PBBlurayReader *reader = (PBBlurayReader *)(intptr_t)handle;
    if (!reader || !buffer || count <= 0) {
        return -1;
    }
    uint8_t *tmp = (uint8_t *)malloc((size_t)count);
    if (!tmp) {
        return -1;
    }
    enchron_trace_begin("enchron.bluray.read");
    int got = PBBlurayRead(reader, tmp, (int)count);
    if (got > 0) {
        (*env)->SetByteArrayRegion(env, buffer, offset, got, (const jbyte *)tmp);
    }
    free(tmp);
    enchron_trace_end();
    return (jint)got;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeSeekBytes(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jlong offset
) {
    (void)env;
    (void)thiz;
    PBBlurayReader *reader = (PBBlurayReader *)(intptr_t)handle;
    if (!reader || offset < 0) {
        return -1;
    }
    enchron_trace_begin("enchron.bluray.read");
    jlong pos = (jlong)PBBluraySeekBytes(reader, (uint64_t)offset);
    enchron_trace_end();
    return pos;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeSize(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    PBBlurayReader *reader = (PBBlurayReader *)(intptr_t)handle;
    return reader ? (jlong)PBBluraySize(reader) : 0;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeDuration90k(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    PBBlurayReader *reader = (PBBlurayReader *)(intptr_t)handle;
    return reader ? (jlong)PBBlurayDuration(reader) : 0;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeSetInterrupted(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jboolean interrupted
) {
    (void)env;
    (void)thiz;
    PBBlurayReader *reader = (PBBlurayReader *)(intptr_t)handle;
    if (reader) {
        PBBlurayReaderSetInterrupted(reader, interrupted == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeBluRayBridge_nativeCloseReader(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    PBBlurayReader *reader = (PBBlurayReader *)(intptr_t)handle;
    if (reader) {
        PBBlurayClose(reader);
    }
}
