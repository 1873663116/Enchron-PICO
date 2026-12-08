#include "enchron_jni_common.h"

#include <stdarg.h>
#include <stdio.h>
#include <string.h>

#include <ass/ass.h>
#include <ft2build.h>
#include FT_FREETYPE_H
#include <harfbuzz/hb.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libbluray/bluray.h>
#include <Limelight.h>
#include <openssl/crypto.h>
#include <opus/opus.h>
#include <smb2/smb2.h>
#include <smb2/libsmb2.h>

static JavaVM *g_enchron_jvm = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_enchron_jvm = vm;
    return JNI_VERSION_1_6;
}

JavaVM *enchron_get_jvm(void) {
    return g_enchron_jvm;
}

JNIEnv *enchron_attach_env(int *did_attach) {
    if (did_attach) {
        *did_attach = 0;
    }
    if (!g_enchron_jvm) {
        return NULL;
    }
    JNIEnv *env = NULL;
    jint status = (*g_enchron_jvm)->GetEnv(g_enchron_jvm, (void **)&env, JNI_VERSION_1_6);
    if (status == JNI_OK) {
        return env;
    }
    if (status == JNI_EDETACHED) {
        if ((*g_enchron_jvm)->AttachCurrentThread(g_enchron_jvm, &env, NULL) == JNI_OK) {
            if (did_attach) {
                *did_attach = 1;
            }
            return env;
        }
    }
    return NULL;
}

void enchron_detach_env(int did_attach) {
    if (did_attach && g_enchron_jvm) {
        (*g_enchron_jvm)->DetachCurrentThread(g_enchron_jvm);
    }
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMediaRuntime_nativeProbeVersions(
    JNIEnv *env,
    jobject thiz
) {
    (void)thiz;

    const char *ff_ver = av_version_info();
    unsigned ff_fmt = avformat_version();
    unsigned ff_cod = avcodec_version();

    int ass_ver = ass_library_version();

    FT_Library ft_lib = NULL;
    FT_Int ft_major = 0, ft_minor = 0, ft_patch = 0;
    if (FT_Init_FreeType(&ft_lib) == 0 && ft_lib != NULL) {
        FT_Library_Version(ft_lib, &ft_major, &ft_minor, &ft_patch);
        FT_Done_FreeType(ft_lib);
    }

    const char *hb_ver = hb_version_string();

    int bd_major = 0, bd_minor = 0, bd_micro = 0;
    bd_get_version(&bd_major, &bd_minor, &bd_micro);

    struct smb2_context *smb = smb2_init_context();
    const char *smb_status = "failed";
    if (smb != NULL) {
        smb_status = "ready";
        smb2_destroy_context(smb);
    }

    const char *ssl_ver = OpenSSL_version(OPENSSL_VERSION);
    const char *opus_ver = opus_get_version_string();

    const char *ml_params = LiGetLaunchUrlQueryParameters();
    const char *ml_status = (ml_params != NULL && strlen(ml_params) > 0) ? "ready" : "failed";

    char out[2048];
    snprintf(
        out,
        sizeof(out),
        "ffmpeg=%s (avformat=%u.%u.%u, avcodec=%u.%u.%u)\n"
        "libass=0x%08x\n"
        "freetype=%d.%d.%d\n"
        "harfbuzz=%s\n"
        "libbluray=%d.%d.%d\n"
        "libsmb2=%s\n"
        "openssl=%s\n"
        "opus=%s\n"
        "moonlight=%s\n",
        ff_ver ? ff_ver : "unknown",
        (ff_fmt >> 16) & 0xff, (ff_fmt >> 8) & 0xff, ff_fmt & 0xff,
        (ff_cod >> 16) & 0xff, (ff_cod >> 8) & 0xff, ff_cod & 0xff,
        ass_ver,
        ft_major, ft_minor, ft_patch,
        hb_ver ? hb_ver : "unknown",
        bd_major, bd_minor, bd_micro,
        smb_status,
        ssl_ver ? ssl_ver : "unknown",
        opus_ver ? opus_ver : "unknown",
        ml_status
    );

    return (*env)->NewStringUTF(env, out);
}
