#include "enchron_jni_common.h"
#include "enchron_ffmpeg_core.h"

#include <libavutil/error.h>
#include <stdatomic.h>

typedef struct EnchronJniByteSourceCtx {
    jobject callback_ref;
    jmethodID read_at_mid;
    jmethodID is_cancelled_mid;
    jbyteArray transfer_array;
    int transfer_cap;
    atomic_bool interrupted;
} EnchronJniByteSourceCtx;

static bool jni_bs_is_cancelled(void *opaque) {
    EnchronJniByteSourceCtx *ctx = (EnchronJniByteSourceCtx *)opaque;
    if (!ctx || atomic_load(&ctx->interrupted)) {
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
        enchron_detach_env(did_attach);
        return true;
    }
    enchron_detach_env(did_attach);
    if (cancelled) {
        atomic_store(&ctx->interrupted, true);
        return true;
    }
    return false;
}

static int jni_bs_read_at(void *opaque, int64_t pos, uint8_t *dst, int count) {
    EnchronJniByteSourceCtx *ctx = (EnchronJniByteSourceCtx *)opaque;
    if (!ctx || !ctx->callback_ref || count <= 0) {
        return -1;
    }
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    if (!env) {
        return -1;
    }
    if (!ctx->transfer_array || ctx->transfer_cap < count) {
        if (ctx->transfer_array) {
            (*env)->DeleteGlobalRef(env, ctx->transfer_array);
            ctx->transfer_array = NULL;
        }
        jbyteArray local_arr = (*env)->NewByteArray(env, count);
        if (!local_arr) {
            enchron_detach_env(did_attach);
            return -1;
        }
        ctx->transfer_array = (jbyteArray)(*env)->NewGlobalRef(env, local_arr);
        (*env)->DeleteLocalRef(env, local_arr);
        ctx->transfer_cap = count;
    }
    jint got = (*env)->CallIntMethod(env, ctx->callback_ref, ctx->read_at_mid, (jlong)pos, ctx->transfer_array, (jint)count);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        enchron_detach_env(did_attach);
        return -1;
    }
    if (got <= 0) {
        enchron_detach_env(did_attach);
        return got == 0 ? 0 : -1;
    }
    (*env)->GetByteArrayRegion(env, ctx->transfer_array, 0, got, (jbyte *)dst);
    enchron_detach_env(did_attach);
    return (int)got;
}

static void jni_bs_destroy(void *opaque) {
    EnchronJniByteSourceCtx *ctx = (EnchronJniByteSourceCtx *)opaque;
    if (!ctx) {
        return;
    }
    if (ctx->callback_ref || ctx->transfer_array) {
        int did_attach = 0;
        JNIEnv *env = enchron_attach_env(&did_attach);
        if (env) {
            if (ctx->callback_ref) (*env)->DeleteGlobalRef(env, ctx->callback_ref);
            if (ctx->transfer_array) (*env)->DeleteGlobalRef(env, ctx->transfer_array);
            enchron_detach_env(did_attach);
        }
    }
    free(ctx);
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeOpenPath(
    JNIEnv *env,
    jobject thiz,
    jstring jpath
) {
    (void)thiz;
    if (!jpath) return 0;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) return 0;
    EnchronDemuxSession *s = enchron_demux_open_path(path);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return (jlong)(intptr_t)s;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeOpenBluRayPath(
    JNIEnv *env,
    jobject thiz,
    jstring jpath,
    jint playlistId
) {
    (void)thiz;
    if (!jpath || playlistId < 0) return 0;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) return 0;
    EnchronDemuxSession *s = enchron_demux_open_bluray_path(path, (uint32_t)playlistId);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return (jlong)(intptr_t)s;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeOpenFd(
    JNIEnv *env,
    jobject thiz,
    jint fd,
    jlong declaredLength
) {
    (void)env;
    (void)thiz;
    return (jlong)(intptr_t)enchron_demux_open_fd((int)fd, (int64_t)declaredLength);
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeOpenByteSource(
    JNIEnv *env,
    jobject thiz,
    jobject callbackObj,
    jlong declaredLength
) {
    (void)thiz;
    if (!callbackObj) return 0;
    jclass cls = (*env)->GetObjectClass(env, callbackObj);
    if (!cls) return 0;
    jmethodID read_mid = (*env)->GetMethodID(env, cls, "readAt", "(J[BI)I");
    jmethodID cancel_mid = (*env)->GetMethodID(env, cls, "isCancelled", "()Z");
    (*env)->DeleteLocalRef(env, cls);
    if (!read_mid) return 0;
    EnchronJniByteSourceCtx *ctx = (EnchronJniByteSourceCtx *)calloc(1, sizeof(EnchronJniByteSourceCtx));
    if (!ctx) return 0;
    ctx->callback_ref = (*env)->NewGlobalRef(env, callbackObj);
    ctx->read_at_mid = read_mid;
    ctx->is_cancelled_mid = cancel_mid;
    atomic_store(&ctx->interrupted, false);
    EnchronByteSourceVTable vt = {
        .ctx = ctx,
        .read_at = jni_bs_read_at,
        .is_cancelled = jni_bs_is_cancelled,
        .destroy = jni_bs_destroy
    };
    return (jlong)(intptr_t)enchron_demux_open_custom(vt, (int64_t)declaredLength);
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeInterrupt(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    enchron_demux_interrupt((EnchronDemuxSession *)(intptr_t)handle);
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeClose(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    enchron_demux_close((EnchronDemuxSession *)(intptr_t)handle);
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeProbeJson(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)thiz;
    char *raw = enchron_demux_probe_json_alloc((EnchronDemuxSession *)(intptr_t)handle);
    jstring res = (*env)->NewStringUTF(env, raw ? raw : "{}");
    free(raw);
    return res;
}

JNIEXPORT jbyteArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeCopyStreamExtradata(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex
) {
    (void)thiz;
    int size = 0;
    uint8_t *buf = enchron_demux_copy_stream_extradata_alloc((EnchronDemuxSession *)(intptr_t)handle, (int)streamIndex, &size);
    if (!buf || size <= 0) {
        free(buf);
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, size);
    if (out) {
        (*env)->SetByteArrayRegion(env, out, 0, size, (const jbyte *)buf);
    }
    free(buf);
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeSelectVideoStream(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex
) {
    (void)env;
    (void)thiz;
    return enchron_demux_select_video_stream((EnchronDemuxSession *)(intptr_t)handle, (int)streamIndex) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeSetHevcStripMode(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jboolean stripRpuEl,
    jboolean stripNonBaseLayers
) {
    (void)env;
    (void)thiz;
    enchron_demux_set_hevc_strip_mode(
        (EnchronDemuxSession *)(intptr_t)handle,
        stripRpuEl == JNI_TRUE,
        stripNonBaseLayers == JNI_TRUE
    );
}

JNIEXPORT jbyteArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeGetVideoAnnexBCsd(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)thiz;
    int size = 0;
    uint8_t *buf = enchron_demux_copy_video_annexb_csd_alloc((EnchronDemuxSession *)(intptr_t)handle, &size);
    if (!buf || size <= 0) {
        free(buf);
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, size);
    if (out) {
        (*env)->SetByteArrayRegion(env, out, 0, size, (const jbyte *)buf);
    }
    free(buf);
    return out;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeSelectAudioStream(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex,
    jint maxChannels,
    jlong minPtsUs
) {
    (void)env;
    (void)thiz;
    return (jlong)enchron_demux_select_audio_stream((EnchronDemuxSession *)(intptr_t)handle, (int)streamIndex, (int)maxChannels, (int64_t)minPtsUs);
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeTakeOverSubtitleStream(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex,
    jlong minPtsUs
) {
    (void)env;
    (void)thiz;
    return (jlong)enchron_demux_take_over_subtitle_stream((EnchronDemuxSession *)(intptr_t)handle, (int)streamIndex, (int64_t)minPtsUs);
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeReleaseStream(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex,
    jlong token
) {
    (void)env;
    (void)thiz;
    enchron_demux_release_stream((EnchronDemuxSession *)(intptr_t)handle, (int)streamIndex, (uint64_t)token);
}

JNIEXPORT jboolean JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeSeek(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jlong targetUs,
    jlong newEpoch
) {
    (void)env;
    (void)thiz;
    return enchron_demux_seek((EnchronDemuxSession *)(intptr_t)handle, (int64_t)targetUs, (int64_t)newEpoch) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeReadVideoPacket(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jobject directBuffer,
    jlongArray metaOut
) {
    (void)thiz;
    if (!directBuffer || !metaOut) return -1;
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, directBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, directBuffer);
    if (!dst || cap <= 0) return -1;
    int64_t meta[7];
    int status = enchron_demux_read_video_packet((EnchronDemuxSession *)(intptr_t)handle, dst, (size_t)cap, meta);
    jlong jmeta[7] = { meta[0], meta[1], meta[2], meta[3], meta[4], meta[5], meta[6] };
    (*env)->SetLongArrayRegion(env, metaOut, 0, 7, jmeta);
    return (jint)status;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeDecodeAudioFrame(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jobject directBuffer,
    jlongArray metaOut
) {
    (void)thiz;
    if (!directBuffer || !metaOut) return -1;
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, directBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, directBuffer);
    if (!dst || cap <= 0) return -1;
    int64_t meta[6];
    int status = enchron_demux_decode_audio_frame((EnchronDemuxSession *)(intptr_t)handle, dst, (size_t)cap, meta);
    jlong jmeta[6] = { meta[0], meta[1], meta[2], meta[3], meta[4], meta[5] };
    (*env)->SetLongArrayRegion(env, metaOut, 0, 6, jmeta);
    return (jint)status;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativePollSubtitlePacket(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jobject directBuffer,
    jlongArray metaOut
) {
    (void)thiz;
    if (!directBuffer || !metaOut) return -1;
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, directBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, directBuffer);
    if (!dst || cap <= 0) return -1;
    int64_t meta[6];
    int status = enchron_demux_poll_subtitle_packet((EnchronDemuxSession *)(intptr_t)handle, dst, (size_t)cap, meta);
    jlong jmeta[6] = { meta[0], meta[1], meta[2], meta[3], meta[4], meta[5] };
    (*env)->SetLongArrayRegion(env, metaOut, 0, 6, jmeta);
    return (jint)status;
}

JNIEXPORT jintArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeAudioOutputInfo(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)thiz;
    int info[3];
    enchron_demux_audio_output_info((EnchronDemuxSession *)(intptr_t)handle, info);
    jint jinfo[3] = { info[0], info[1], info[2] };
    jintArray arr = (*env)->NewIntArray(env, 3);
    if (arr) {
        (*env)->SetIntArrayRegion(env, arr, 0, 3, jinfo);
    }
    return arr;
}
