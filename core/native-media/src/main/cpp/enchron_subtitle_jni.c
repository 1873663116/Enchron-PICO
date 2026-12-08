#include "enchron_jni_common.h"
#include "enchron_subtitle_core.h"

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeCreateAssRenderer(
    JNIEnv *env,
    jobject thiz,
    jint width,
    jint height,
    jbyteArray headerBytes,
    jstring extraFontDir
) {
    (void)thiz;
    const uint8_t *hdr = NULL;
    size_t hdr_len = 0;
    jbyte *hdr_elems = NULL;
    if (headerBytes) {
        jsize len = (*env)->GetArrayLength(env, headerBytes);
        if (len > 0) {
            hdr_elems = (*env)->GetByteArrayElements(env, headerBytes, NULL);
            if (hdr_elems) {
                hdr = (const uint8_t *)hdr_elems;
                hdr_len = (size_t)len;
            }
        }
    }
    const char *dir = extraFontDir ? (*env)->GetStringUTFChars(env, extraFontDir, NULL) : NULL;
    EnchronAssRenderer *r = enchron_ass_create((int)width, (int)height, hdr, hdr_len, dir);
    if (dir) (*env)->ReleaseStringUTFChars(env, extraFontDir, dir);
    if (hdr_elems) (*env)->ReleaseByteArrayElements(env, headerBytes, hdr_elems, JNI_ABORT);
    return (jlong)(intptr_t)r;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeAddFont(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jstring jname,
    jbyteArray data
) {
    (void)thiz;
    EnchronAssRenderer *r = (EnchronAssRenderer *)(intptr_t)handle;
    if (!r || !jname || !data) {
        return;
    }
    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    jsize len = (*env)->GetArrayLength(env, data);
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (name && bytes && len > 0) {
        enchron_ass_add_font(r, name, (const uint8_t *)bytes, (size_t)len);
    }
    if (bytes) (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    if (name) (*env)->ReleaseStringUTFChars(env, jname, name);
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeLoadExternalScript(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jstring jformat,
    jbyteArray data
) {
    (void)thiz;
    EnchronAssRenderer *r = (EnchronAssRenderer *)(intptr_t)handle;
    if (!r || !data) {
        return;
    }
    const char *fmt = jformat ? (*env)->GetStringUTFChars(env, jformat, NULL) : NULL;
    jsize len = (*env)->GetArrayLength(env, data);
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (bytes && len > 0) {
        enchron_ass_load_external_script(r, fmt, (const uint8_t *)bytes, (size_t)len);
    }
    if (bytes) (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    if (fmt) (*env)->ReleaseStringUTFChars(env, jformat, fmt);
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeIngestAssPacket(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jbyteArray data,
    jlong ptsUs,
    jlong durationUs,
    jboolean isPlainText
) {
    (void)thiz;
    EnchronAssRenderer *r = (EnchronAssRenderer *)(intptr_t)handle;
    if (!r || !data) {
        return;
    }
    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0) {
        return;
    }
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (bytes) {
        enchron_ass_ingest_packet(r, (const uint8_t *)bytes, (size_t)len, (int64_t)ptsUs, (int64_t)durationUs, isPlainText != JNI_FALSE);
        (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    }
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeFlushAssEvents(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    enchron_ass_flush_events((EnchronAssRenderer *)(intptr_t)handle);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeRenderAssFrame(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jlong timeMs,
    jobject rgbaDirectBuffer,
    jintArray infoOut
) {
    (void)thiz;
    EnchronAssRenderer *r = (EnchronAssRenderer *)(intptr_t)handle;
    if (!r || !rgbaDirectBuffer || !infoOut) {
        return -1;
    }
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, rgbaDirectBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, rgbaDirectBuffer);
    if (!dst || cap <= 0) {
        return -2;
    }
    EnchronAssFrameInfo fi;
    int rc = enchron_ass_render_frame(r, (int64_t)timeMs, dst, (size_t)cap, &fi);
    if (rc < 0) {
        return rc;
    }
    jint info[8] = {
        fi.has_frame,
        fi.detect_change,
        fi.content_x,
        fi.content_y,
        fi.content_width,
        fi.content_height,
        fi.canvas_width,
        fi.canvas_height
    };
    (*env)->SetIntArrayRegion(env, infoOut, 0, 8, info);
    return rc;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeDestroyAssRenderer(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    enchron_ass_destroy((EnchronAssRenderer *)(intptr_t)handle);
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeCreateBitmapDecoder(
    JNIEnv *env,
    jobject thiz,
    jint codecId,
    jbyteArray extradata,
    jint width,
    jint height
) {
    (void)thiz;
    const uint8_t *ex = NULL;
    size_t ex_len = 0;
    jbyte *ex_elems = NULL;
    if (extradata) {
        jsize len = (*env)->GetArrayLength(env, extradata);
        if (len > 0) {
            ex_elems = (*env)->GetByteArrayElements(env, extradata, NULL);
            if (ex_elems) {
                ex = (const uint8_t *)ex_elems;
                ex_len = (size_t)len;
            }
        }
    }
    EnchronBitmapDecoder *d = enchron_bitmap_sub_create((int)codecId, ex, ex_len, (int)width, (int)height);
    if (ex_elems) (*env)->ReleaseByteArrayElements(env, extradata, ex_elems, JNI_ABORT);
    return (jlong)(intptr_t)d;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeDecodeBitmapPacket(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jbyteArray packetData,
    jlong ptsUs,
    jlong durationUs,
    jobject rgbaDirectBuffer,
    jintArray infoOut
) {
    (void)thiz;
    EnchronBitmapDecoder *d = (EnchronBitmapDecoder *)(intptr_t)handle;
    if (!d || !packetData || !rgbaDirectBuffer || !infoOut) {
        return -1;
    }
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, rgbaDirectBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, rgbaDirectBuffer);
    if (!dst || cap <= 0) {
        return -2;
    }
    jsize len = (*env)->GetArrayLength(env, packetData);
    jbyte *bytes = (*env)->GetByteArrayElements(env, packetData, NULL);
    if (!bytes) {
        return -1;
    }
    EnchronBitmapFrameInfo fi;
    int rc = enchron_bitmap_sub_decode(d, (const uint8_t *)bytes, (size_t)len, (int64_t)ptsUs, (int64_t)durationUs, dst, (size_t)cap, &fi);
    (*env)->ReleaseByteArrayElements(env, packetData, bytes, JNI_ABORT);
    if (rc < 0) {
        return rc;
    }
    jint info[9] = {
        fi.event_code,
        fi.start_ms,
        fi.end_ms,
        fi.content_x,
        fi.content_y,
        fi.content_width,
        fi.content_height,
        fi.canvas_width,
        fi.canvas_height
    };
    (*env)->SetIntArrayRegion(env, infoOut, 0, 9, info);
    return rc;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeDestroyBitmapDecoder(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    enchron_bitmap_sub_destroy((EnchronBitmapDecoder *)(intptr_t)handle);
}
