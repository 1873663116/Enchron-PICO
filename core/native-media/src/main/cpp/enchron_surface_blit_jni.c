#include "enchron_jni_common.h"

#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>

static pthread_once_t g_lut_once = PTHREAD_ONCE_INIT;
static uint8_t g_pq_lut[256];
static uint8_t g_hlg_lut[256];

static inline uint8_t clamp_u8(int v) {
    if (v < 0) return 0;
    if (v > 255) return 255;
    return (uint8_t)v;
}

static uint8_t srgb_oetf_u8(double y) {
    if (y <= 0.0) return 0;
    if (y >= 1.0) return 255;
    double s = (y <= 0.0031308) ? (12.92 * y) : (1.055 * pow(y, 1.0 / 2.4) - 0.055);
    return clamp_u8((int)(s * 255.0 + 0.5));
}

static void init_transfer_luts(void) {
    const double m1 = 2610.0 / 16384.0;
    const double m2 = 2523.0 / 32.0;
    const double c1 = 3424.0 / 4096.0;
    const double c2 = 2413.0 / 128.0;
    const double c3 = 2392.0 / 128.0;
    const double lmax = 1000.0 / 203.0;
    const double inv_lmax2 = 1.0 / (lmax * lmax);

    const double hlg_a = 0.17883277;
    const double hlg_b = 0.28466892;
    const double hlg_c = 0.55991073;

    for (int i = 0; i < 256; ++i) {
        double e = (double)i / 255.0;

        double p = pow(e, 1.0 / m2);
        double num = p - c1;
        if (num < 0.0) num = 0.0;
        double den = c2 - c3 * p;
        if (den < 1e-9) den = 1e-9;
        double nits = 10000.0 * pow(num / den, 1.0 / m1);
        double x_pq = nits / 203.0;
        double tm_pq = (x_pq * (1.0 + x_pq * inv_lmax2)) / (1.0 + x_pq);
        g_pq_lut[i] = srgb_oetf_u8(tm_pq);

        double lin_hlg = (e <= 0.5) ? ((e * e) / 3.0) : ((exp((e - hlg_c) / hlg_a) + hlg_b) / 12.0);
        double x_hlg = lin_hlg * 2.5;
        double tm_hlg = x_hlg / (1.0 + 0.35 * x_hlg);
        g_hlg_lut[i] = srgb_oetf_u8(tm_hlg);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSurfaceBlitter_nativeBlitYuvToSurface(
    JNIEnv *env,
    jobject thiz,
    jobject surface,
    jint imageFormat,
    jint cropLeft,
    jint cropTop,
    jint cropWidth,
    jint cropHeight,
    jint colorSpaceMode,
    jint transferMode,
    jint fullRange,
    jobject yBuffer,
    jint yOffset,
    jint yRowStride,
    jint yPixelStride,
    jobject uBuffer,
    jint uOffset,
    jint uRowStride,
    jint uPixelStride,
    jobject vBuffer,
    jint vOffset,
    jint vRowStride,
    jint vPixelStride
) {
    (void)thiz;
    if (!surface || !yBuffer || !uBuffer || !vBuffer) {
        return JNI_FALSE;
    }
    if (cropWidth <= 0 || cropHeight <= 0 || cropLeft < 0 || cropTop < 0) {
        return JNI_FALSE;
    }
    if (yRowStride <= 0 || uRowStride <= 0 || vRowStride <= 0 ||
        yPixelStride <= 0 || uPixelStride <= 0 || vPixelStride <= 0 ||
        yOffset < 0 || uOffset < 0 || vOffset < 0) {
        return JNI_FALSE;
    }
    int is_p010 = (imageFormat == 54) ? 1 : 0;
    if (!is_p010 && imageFormat != 35) {
        return JNI_FALSE;
    }

    const uint8_t *y_base = (const uint8_t *)(*env)->GetDirectBufferAddress(env, yBuffer);
    const uint8_t *u_base = (const uint8_t *)(*env)->GetDirectBufferAddress(env, uBuffer);
    const uint8_t *v_base = (const uint8_t *)(*env)->GetDirectBufferAddress(env, vBuffer);
    jlong y_cap = (*env)->GetDirectBufferCapacity(env, yBuffer);
    jlong u_cap = (*env)->GetDirectBufferCapacity(env, uBuffer);
    jlong v_cap = (*env)->GetDirectBufferCapacity(env, vBuffer);
    if (!y_base || !u_base || !v_base || y_cap <= 0 || u_cap <= 0 || v_cap <= 0) {
        return JNI_FALSE;
    }

    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window) {
        return JNI_FALSE;
    }

    if (ANativeWindow_setBuffersGeometry(window, cropWidth, cropHeight, WINDOW_FORMAT_RGBA_8888) != 0) {
        ANativeWindow_release(window);
        return JNI_FALSE;
    }

    ANativeWindow_Buffer out_buf;
    if (ANativeWindow_lock(window, &out_buf, NULL) != 0) {
        ANativeWindow_release(window);
        return JNI_FALSE;
    }

    int w = cropWidth < out_buf.width ? cropWidth : out_buf.width;
    int h = cropHeight < out_buf.height ? cropHeight : out_buf.height;
    if (w <= 0 || h <= 0 || !out_buf.bits) {
        ANativeWindow_unlockAndPost(window);
        ANativeWindow_release(window);
        return JNI_FALSE;
    }

    int sample_shift_byte = is_p010 ? 1 : 0;
    jlong max_y = (jlong)yOffset + (jlong)(cropTop + h - 1) * yRowStride + (jlong)(cropLeft + w - 1) * yPixelStride + sample_shift_byte;
    jlong max_u = (jlong)uOffset + (jlong)((cropTop + h - 1) >> 1) * uRowStride + (jlong)((cropLeft + w - 1) >> 1) * uPixelStride + sample_shift_byte;
    jlong max_v = (jlong)vOffset + (jlong)((cropTop + h - 1) >> 1) * vRowStride + (jlong)((cropLeft + w - 1) >> 1) * vPixelStride + sample_shift_byte;
    if (max_y >= y_cap || max_u >= u_cap || max_v >= v_cap) {
        ANativeWindow_unlockAndPost(window);
        ANativeWindow_release(window);
        return JNI_FALSE;
    }

    pthread_once(&g_lut_once, init_transfer_luts);
    const uint8_t *lut = NULL;
    if (transferMode == 1) {
        lut = g_pq_lut;
    } else if (transferMode == 2) {
        lut = g_hlg_lut;
    }

    int y_sub = fullRange ? 0 : 16;
    int y_mul = fullRange ? 256 : 298;
    int rv_c;
    int gu_c;
    int gv_c;
    int bu_c;
    if (colorSpaceMode == 1) {
        rv_c = fullRange ? 378 : 430;
        gu_c = fullRange ? 42 : 48;
        gv_c = fullRange ? 146 : 166;
        bu_c = fullRange ? 482 : 549;
    } else {
        rv_c = fullRange ? 403 : 459;
        gu_c = fullRange ? 48 : 55;
        gv_c = fullRange ? 120 : 136;
        bu_c = fullRange ? 475 : 541;
    }

    const uint8_t *y_ptr = y_base + yOffset + sample_shift_byte;
    const uint8_t *u_ptr = u_base + uOffset + sample_shift_byte;
    const uint8_t *v_ptr = v_base + vOffset + sample_shift_byte;
    uint32_t *dst_base = (uint32_t *)out_buf.bits;

    for (int row = 0; row < h; ++row) {
        int sy = cropTop + row;
        int cy = sy >> 1;
        const uint8_t *y_row = y_ptr + (size_t)sy * (size_t)yRowStride + (size_t)cropLeft * (size_t)yPixelStride;
        const uint8_t *u_row = u_ptr + (size_t)cy * (size_t)uRowStride;
        const uint8_t *v_row = v_ptr + (size_t)cy * (size_t)vRowStride;
        uint32_t *dst_row = dst_base + (size_t)row * (size_t)out_buf.stride;

        for (int col = 0; col < w; ++col) {
            int cx = (cropLeft + col) >> 1;
            int yv = (int)y_row[(size_t)col * (size_t)yPixelStride] - y_sub;
            if (yv < 0) yv = 0;
            int y_scaled = yv * y_mul + 128;
            int u = (int)u_row[(size_t)cx * (size_t)uPixelStride] - 128;
            int v = (int)v_row[(size_t)cx * (size_t)vPixelStride] - 128;

            uint8_t r = clamp_u8((y_scaled + rv_c * v) >> 8);
            uint8_t g = clamp_u8((y_scaled - gu_c * u - gv_c * v) >> 8);
            uint8_t b = clamp_u8((y_scaled + bu_c * u) >> 8);
            if (lut) {
                r = lut[r];
                g = lut[g];
                b = lut[b];
            }
            dst_row[col] = 0xFF000000u | ((uint32_t)b << 16) | ((uint32_t)g << 8) | (uint32_t)r;
        }
    }

    ANativeWindow_unlockAndPost(window);
    ANativeWindow_release(window);
    return JNI_TRUE;
}
