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

void enchron_sb_init(EnchronStrBuf *sb) {
    sb->cap = 512;
    sb->len = 0;
    sb->data = (char *)malloc(sb->cap);
    if (sb->data) {
        sb->data[0] = '\0';
    } else {
        sb->cap = 0;
    }
}

void enchron_sb_free(EnchronStrBuf *sb) {
    free(sb->data);
    sb->data = NULL;
    sb->len = 0;
    sb->cap = 0;
}

static void enchron_sb_reserve(EnchronStrBuf *sb, size_t extra) {
    if (sb->len + extra + 1 <= sb->cap) {
        return;
    }
    size_t next = sb->cap ? sb->cap * 2 : 512;
    while (next < sb->len + extra + 1) {
        next *= 2;
    }
    char *grown = (char *)realloc(sb->data, next);
    if (!grown) {
        return;
    }
    sb->data = grown;
    sb->cap = next;
}

void enchron_sb_append_n(EnchronStrBuf *sb, const char *s, size_t n) {
    if (!s || n == 0) {
        return;
    }
    enchron_sb_reserve(sb, n);
    if (!sb->data || sb->len + n + 1 > sb->cap) {
        return;
    }
    memcpy(sb->data + sb->len, s, n);
    sb->len += n;
    sb->data[sb->len] = '\0';
}

void enchron_sb_append(EnchronStrBuf *sb, const char *s) {
    if (!s) {
        return;
    }
    enchron_sb_append_n(sb, s, strlen(s));
}

void enchron_sb_append_fmt(EnchronStrBuf *sb, const char *fmt, ...) {
    char stack_buf[512];
    va_list args;
    va_start(args, fmt);
    int needed = vsnprintf(stack_buf, sizeof(stack_buf), fmt, args);
    va_end(args);
    if (needed < 0) {
        return;
    }
    if ((size_t)needed < sizeof(stack_buf)) {
        enchron_sb_append_n(sb, stack_buf, (size_t)needed);
        return;
    }
    char *heap_buf = (char *)malloc((size_t)needed + 1);
    if (!heap_buf) {
        return;
    }
    va_start(args, fmt);
    vsnprintf(heap_buf, (size_t)needed + 1, fmt, args);
    va_end(args);
    enchron_sb_append_n(sb, heap_buf, (size_t)needed);
    free(heap_buf);
}

void enchron_sb_append_json_str(EnchronStrBuf *sb, const char *s) {
    enchron_sb_append_n(sb, "\"", 1);
    if (s) {
        for (const unsigned char *p = (const unsigned char *)s; *p; ++p) {
            unsigned char c = *p;
            if (c == '"') {
                enchron_sb_append_n(sb, "\\\"", 2);
            } else if (c == '\\') {
                enchron_sb_append_n(sb, "\\\\", 2);
            } else if (c == '\b') {
                enchron_sb_append_n(sb, "\\b", 2);
            } else if (c == '\f') {
                enchron_sb_append_n(sb, "\\f", 2);
            } else if (c == '\n') {
                enchron_sb_append_n(sb, "\\n", 2);
            } else if (c == '\r') {
                enchron_sb_append_n(sb, "\\r", 2);
            } else if (c == '\t') {
                enchron_sb_append_n(sb, "\\t", 2);
            } else if (c < 0x20) {
                enchron_sb_append_fmt(sb, "\\u%04x", (unsigned int)c);
            } else {
                enchron_sb_append_n(sb, (const char *)p, 1);
            }
        }
    }
    enchron_sb_append_n(sb, "\"", 1);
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
