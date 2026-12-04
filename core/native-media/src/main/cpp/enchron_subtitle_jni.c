#include "enchron_jni_common.h"

#include <ctype.h>
#include <dirent.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

#include <ass/ass.h>
#include <libavcodec/avcodec.h>

typedef struct EnchronAssRenderer {
    ASS_Library *library;
    ASS_Renderer *renderer;
    ASS_Track *track;
    int width;
    int height;
    uint64_t change_id;
    char fallback_font_path[512];
} EnchronAssRenderer;

typedef struct EnchronBitmapDecoder {
    AVCodecContext *decoder;
    int canvas_width;
    int canvas_height;
} EnchronBitmapDecoder;

static const char *ENCHRON_DEFAULT_ASS_HEADER =
    "[Script Info]\n"
    "ScriptType: v4.00+\n"
    "PlayResX: 1920\n"
    "PlayResY: 1080\n"
    "ScaledBorderAndShadow: yes\n"
    "[V4+ Styles]\n"
    "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
    "Style: Default,Roboto,56,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,3.0,0,2,96,96,54,1\n"
    "[Events]\n"
    "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n";

static void ass_silent_msg_cb(int level, const char *fmt, va_list va, void *data) {
    (void)level;
    (void)fmt;
    (void)va;
    (void)data;
}

static bool has_font_suffix(const char *name) {
    size_t len = strlen(name);
    if (len < 4) {
        return false;
    }
    const char *ext = name + len - 4;
    return strcasecmp(ext, ".ttf") == 0 ||
           strcasecmp(ext, ".otf") == 0 ||
           strcasecmp(ext, ".ttc") == 0;
}

static void register_fonts_from_dir(EnchronAssRenderer *r, const char *dir_path) {
    DIR *dir = opendir(dir_path);
    if (!dir) {
        return;
    }
    struct dirent *ent;
    int registered = 0;
    while ((ent = readdir(dir)) != NULL && registered < 64) {
        if (!has_font_suffix(ent->d_name)) {
            continue;
        }
        char full[512];
        snprintf(full, sizeof(full), "%s/%s", dir_path, ent->d_name);
        struct stat st;
        if (stat(full, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size <= 0 || st.st_size > 64 * 1024 * 1024) {
            continue;
        }
        if (r->fallback_font_path[0] == '\0') {
            if (strstr(ent->d_name, "NotoSansCJK") || strstr(ent->d_name, "Roboto-Regular") || strstr(ent->d_name, "DroidSans")) {
                snprintf(r->fallback_font_path, sizeof(r->fallback_font_path), "%s", full);
            }
        }
        if (strstr(ent->d_name, "NotoSansCJK") ||
            strstr(ent->d_name, "Roboto") ||
            strstr(ent->d_name, "DroidSans") ||
            strstr(ent->d_name, "NotoSerif")) {
            FILE *fp = fopen(full, "rb");
            if (fp) {
                char *buf = (char *)malloc((size_t)st.st_size);
                if (buf) {
                    if (fread(buf, 1, (size_t)st.st_size, fp) == (size_t)st.st_size) {
                        ass_add_font(r->library, ent->d_name, buf, (int)st.st_size);
                        registered++;
                    }
                    free(buf);
                }
                fclose(fp);
            }
        }
    }
    closedir(dir);
}

static void refresh_ass_fonts(EnchronAssRenderer *r) {
    const char *fallback = r->fallback_font_path[0] != '\0' ? r->fallback_font_path : NULL;
    ass_set_fonts(r->renderer, fallback, "sans-serif", ASS_FONTPROVIDER_NONE, NULL, 0);
}

static int64_t parse_srt_timestamp_ms(const char *s) {
    int h = 0, m = 0, sec = 0, ms = 0;
    if (sscanf(s, "%d:%d:%d,%d", &h, &m, &sec, &ms) == 4 ||
        sscanf(s, "%d:%d:%d.%d", &h, &m, &sec, &ms) == 4) {
        return (((int64_t)h * 3600LL + (int64_t)m * 60LL + (int64_t)sec) * 1000LL) + ms;
    }
    if (sscanf(s, "%d:%d.%d", &m, &sec, &ms) == 3) {
        return (((int64_t)m * 60LL + (int64_t)sec) * 1000LL) + ms;
    }
    return -1;
}

static void format_ass_time(int64_t ms, char *out, size_t cap) {
    if (ms < 0) ms = 0;
    int cs = (int)((ms / 10) % 100);
    int sec = (int)((ms / 1000) % 60);
    int min = (int)((ms / 60000) % 60);
    int hr = (int)(ms / 3600000);
    snprintf(out, cap, "%d:%02d:%02d.%02d", hr, min, sec, cs);
}

static void ingest_srt_or_vtt_text(ASS_Track *track, const char *input, size_t len) {
    char *copy = (char *)malloc(len + 1);
    if (!copy) {
        return;
    }
    memcpy(copy, input, len);
    copy[len] = '\0';

    char *p = copy;
    while (*p) {
        char *line_end = strchr(p, '\n');
        if (line_end) *line_end = '\0';
        char *arrow = strstr(p, "-->");
        if (arrow) {
            int64_t start_ms = parse_srt_timestamp_ms(p);
            int64_t end_ms = parse_srt_timestamp_ms(arrow + 3);
            if (start_ms >= 0 && end_ms > start_ms) {
                EnchronStrBuf text_sb;
                enchron_sb_init(&text_sb);
                p = line_end ? line_end + 1 : p + strlen(p);
                while (*p) {
                    char *next_nl = strchr(p, '\n');
                    if (next_nl) *next_nl = '\0';
                    size_t l = strlen(p);
                    while (l > 0 && (p[l - 1] == '\r' || p[l - 1] == ' ')) {
                        p[--l] = '\0';
                    }
                    if (l == 0) {
                        p = next_nl ? next_nl + 1 : p + strlen(p);
                        break;
                    }
                    if (text_sb.len > 0) {
                        enchron_sb_append(&text_sb, "\\N");
                    }
                    enchron_sb_append(&text_sb, p);
                    p = next_nl ? next_nl + 1 : p + strlen(p);
                }
                if (text_sb.len > 0) {
                    char t0[32], t1[32];
                    format_ass_time(start_ms, t0, sizeof(t0));
                    format_ass_time(end_ms, t1, sizeof(t1));
                    EnchronStrBuf evt;
                    enchron_sb_init(&evt);
                    enchron_sb_append_fmt(&evt, "Dialogue: 0,%s,%s,Default,,0,0,0,,%s\n", t0, t1, text_sb.data);
                    ass_process_data(track, evt.data, (int)evt.len);
                    enchron_sb_free(&evt);
                }
                enchron_sb_free(&text_sb);
                continue;
            }
        }
        p = line_end ? line_end + 1 : p + strlen(p);
    }
    free(copy);
}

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
    EnchronAssRenderer *r = (EnchronAssRenderer *)calloc(1, sizeof(EnchronAssRenderer));
    if (!r) {
        return 0;
    }
    r->width = width > 0 ? width : 1920;
    r->height = height > 0 ? height : 1080;
    r->library = ass_library_init();
    if (!r->library) {
        free(r);
        return 0;
    }
    ass_set_message_cb(r->library, ass_silent_msg_cb, NULL);
    ass_set_extract_fonts(r->library, 1);
    register_fonts_from_dir(r, "/system/fonts");
    if (extraFontDir) {
        const char *dir = (*env)->GetStringUTFChars(env, extraFontDir, NULL);
        if (dir) {
            register_fonts_from_dir(r, dir);
            (*env)->ReleaseStringUTFChars(env, extraFontDir, dir);
        }
    }
    r->renderer = ass_renderer_init(r->library);
    if (!r->renderer) {
        ass_library_done(r->library);
        free(r);
        return 0;
    }
    ass_set_frame_size(r->renderer, r->width, r->height);
    ass_set_storage_size(r->renderer, r->width, r->height);
    refresh_ass_fonts(r);

    r->track = ass_new_track(r->library);
    if (headerBytes) {
        jsize len = (*env)->GetArrayLength(env, headerBytes);
        if (len > 0) {
            jbyte *buf = (*env)->GetByteArrayElements(env, headerBytes, NULL);
            if (buf) {
                ass_process_codec_private(r->track, (char *)buf, (int)len);
                (*env)->ReleaseByteArrayElements(env, headerBytes, buf, JNI_ABORT);
            }
        }
    } else {
        ass_process_codec_private(r->track, (char *)ENCHRON_DEFAULT_ASS_HEADER, (int)strlen(ENCHRON_DEFAULT_ASS_HEADER));
    }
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
    if (!r || !r->library || !jname || !data) {
        return;
    }
    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    jsize len = (*env)->GetArrayLength(env, data);
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (name && bytes && len > 0) {
        ass_add_font(r->library, name, (const char *)bytes, (int)len);
        refresh_ass_fonts(r);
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
    if (!r || !r->library || !data) {
        return;
    }
    const char *fmt = jformat ? (*env)->GetStringUTFChars(env, jformat, NULL) : NULL;
    jsize len = (*env)->GetArrayLength(env, data);
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (bytes && len > 0) {
        if (fmt && (strcasecmp(fmt, "ass") == 0 || strcasecmp(fmt, "ssa") == 0)) {
            if (r->track) {
                ass_free_track(r->track);
            }
            r->track = ass_read_memory(r->library, (char *)bytes, (size_t)len, NULL);
            if (!r->track) {
                r->track = ass_new_track(r->library);
            }
        } else {
            if (r->track) {
                ass_flush_events(r->track);
            }
            ingest_srt_or_vtt_text(r->track, (const char *)bytes, (size_t)len);
        }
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
    if (!r || !r->track || !data) {
        return;
    }
    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0) {
        return;
    }
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) {
        return;
    }
    int64_t start_ms = ptsUs / 1000LL;
    int64_t dur_ms = durationUs > 0 ? (durationUs / 1000LL) : 3000LL;
    if (isPlainText) {
        char t0[32], t1[32];
        format_ass_time(start_ms, t0, sizeof(t0));
        format_ass_time(start_ms + dur_ms, t1, sizeof(t1));
        EnchronStrBuf evt;
        enchron_sb_init(&evt);
        enchron_sb_append_fmt(&evt, "Dialogue: 0,%s,%s,Default,,0,0,0,,", t0, t1);
        for (jsize i = 0; i < len; ++i) {
            char c = (char)bytes[i];
            if (c == '\r') continue;
            if (c == '\n') {
                enchron_sb_append(&evt, "\\N");
            } else {
                enchron_sb_append_n(&evt, &c, 1);
            }
        }
        enchron_sb_append(&evt, "\n");
        ass_process_data(r->track, evt.data, (int)evt.len);
        enchron_sb_free(&evt);
    } else {
        ass_process_chunk(r->track, (char *)bytes, (int)len, (long long)start_ms, (long long)dur_ms);
    }
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeFlushAssEvents(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    EnchronAssRenderer *r = (EnchronAssRenderer *)(intptr_t)handle;
    if (r && r->track) {
        ass_flush_events(r->track);
    }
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
    if (!r || !r->renderer || !r->track || !rgbaDirectBuffer || !infoOut) {
        return -1;
    }
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, rgbaDirectBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, rgbaDirectBuffer);
    jlong needed = (jlong)r->width * (jlong)r->height * 4LL;
    if (!dst || cap < needed) {
        return -2;
    }
    int detect_change = 0;
    ASS_Image *img = ass_render_frame(r->renderer, r->track, (long long)timeMs, &detect_change);
    jint info[8] = {0, detect_change, 0, 0, 0, 0, r->width, r->height};
    if (!img) {
        (*env)->SetIntArrayRegion(env, infoOut, 0, 8, info);
        return 0;
    }
    memset(dst, 0, (size_t)needed);
    int min_x = r->width, min_y = r->height, max_x = 0, max_y = 0;
    for (ASS_Image *cur = img; cur != NULL; cur = cur->next) {
        if (cur->w <= 0 || cur->h <= 0 || !cur->bitmap) {
            continue;
        }
        uint8_t cr = (uint8_t)((cur->color >> 24) & 0xff);
        uint8_t cg = (uint8_t)((cur->color >> 16) & 0xff);
        uint8_t cb = (uint8_t)((cur->color >> 8) & 0xff);
        uint8_t ca = (uint8_t)(255 - (cur->color & 0xff));
        if (ca == 0) {
            continue;
        }
        for (int y = 0; y < cur->h; ++y) {
            int dy = cur->dst_y + y;
            if (dy < 0 || dy >= r->height) continue;
            const uint8_t *src_row = cur->bitmap + y * cur->stride;
            uint8_t *dst_row = dst + ((size_t)dy * (size_t)r->width) * 4;
            for (int x = 0; x < cur->w; ++x) {
                int dx = cur->dst_x + x;
                if (dx < 0 || dx >= r->width) continue;
                uint32_t k = ((uint32_t)src_row[x] * (uint32_t)ca) / 255U;
                if (k == 0) continue;
                uint8_t *px = dst_row + (size_t)dx * 4;
                uint32_t inv_k = 255U - k;
                px[0] = (uint8_t)((cr * k + px[0] * inv_k) / 255U);
                px[1] = (uint8_t)((cg * k + px[1] * inv_k) / 255U);
                px[2] = (uint8_t)((cb * k + px[2] * inv_k) / 255U);
                px[3] = (uint8_t)(k + (px[3] * inv_k) / 255U);
                if (dx < min_x) min_x = dx;
                if (dy < min_y) min_y = dy;
                if (dx + 1 > max_x) max_x = dx + 1;
                if (dy + 1 > max_y) max_y = dy + 1;
            }
        }
    }
    if (max_x > min_x && max_y > min_y) {
        if (detect_change != 0) {
            r->change_id++;
        }
        info[0] = 1;
        info[1] = detect_change;
        info[2] = min_x;
        info[3] = min_y;
        info[4] = max_x - min_x;
        info[5] = max_y - min_y;
    }
    (*env)->SetIntArrayRegion(env, infoOut, 0, 8, info);
    return info[0];
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeDestroyAssRenderer(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    EnchronAssRenderer *r = (EnchronAssRenderer *)(intptr_t)handle;
    if (!r) {
        return;
    }
    if (r->track) ass_free_track(r->track);
    if (r->renderer) ass_renderer_done(r->renderer);
    if (r->library) ass_library_done(r->library);
    free(r);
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
    const AVCodec *codec = avcodec_find_decoder((enum AVCodecID)codecId);
    if (!codec) {
        return 0;
    }
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    if (!ctx) {
        return 0;
    }
    ctx->width = width > 0 ? width : 1920;
    ctx->height = height > 0 ? height : 1080;
    if (extradata) {
        jsize len = (*env)->GetArrayLength(env, extradata);
        if (len > 0) {
            ctx->extradata = (uint8_t *)av_mallocz((size_t)len + AV_INPUT_BUFFER_PADDING_SIZE);
            if (ctx->extradata) {
                (*env)->GetByteArrayRegion(env, extradata, 0, len, (jbyte *)ctx->extradata);
                ctx->extradata_size = len;
            }
        }
    }
    if (avcodec_open2(ctx, codec, NULL) < 0) {
        avcodec_free_context(&ctx);
        return 0;
    }
    EnchronBitmapDecoder *d = (EnchronBitmapDecoder *)calloc(1, sizeof(EnchronBitmapDecoder));
    if (!d) {
        avcodec_free_context(&ctx);
        return 0;
    }
    d->decoder = ctx;
    d->canvas_width = ctx->width;
    d->canvas_height = ctx->height;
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
    if (!d || !d->decoder || !packetData || !rgbaDirectBuffer || !infoOut) {
        return -1;
    }
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, rgbaDirectBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, rgbaDirectBuffer);
    jlong needed = (jlong)d->canvas_width * (jlong)d->canvas_height * 4LL;
    if (!dst || cap < needed) {
        return -2;
    }
    jsize len = (*env)->GetArrayLength(env, packetData);
    AVPacket *pkt = av_packet_alloc();
    if (!pkt || av_new_packet(pkt, len) < 0) {
        if (pkt) av_packet_free(&pkt);
        return -1;
    }
    (*env)->GetByteArrayRegion(env, packetData, 0, len, (jbyte *)pkt->data);
    pkt->pts = ptsUs;
    pkt->duration = durationUs;

    AVSubtitle sub;
    memset(&sub, 0, sizeof(sub));
    int got_sub = 0;
    int ret = avcodec_decode_subtitle2(d->decoder, &sub, &got_sub, pkt);
    av_packet_free(&pkt);

    jint info[9] = {0, 0, 0, 0, 0, 0, 0, d->canvas_width, d->canvas_height};
    if (ret < 0 || !got_sub) {
        (*env)->SetIntArrayRegion(env, infoOut, 0, 9, info);
        return 0;
    }
    memset(dst, 0, (size_t)needed);
    int min_x = d->canvas_width, min_y = d->canvas_height, max_x = 0, max_y = 0;
    for (unsigned int i = 0; i < sub.num_rects; ++i) {
        AVSubtitleRect *rect = sub.rects[i];
        if (!rect || rect->type != SUBTITLE_BITMAP || !rect->data[0] || !rect->data[1]) {
            continue;
        }
        const uint32_t *palette = (const uint32_t *)rect->data[1];
        for (int y = 0; y < rect->h; ++y) {
            int dy = rect->y + y;
            if (dy < 0 || dy >= d->canvas_height) continue;
            const uint8_t *src_row = rect->data[0] + y * rect->linesize[0];
            uint8_t *dst_row = dst + ((size_t)dy * (size_t)d->canvas_width) * 4;
            for (int x = 0; x < rect->w; ++x) {
                int dx = rect->x + x;
                if (dx < 0 || dx >= d->canvas_width) continue;
                uint32_t argb = palette[src_row[x]];
                uint8_t a = (uint8_t)((argb >> 24) & 0xff);
                if (a == 0) continue;
                uint8_t *px = dst_row + (size_t)dx * 4;
                px[0] = (uint8_t)((argb >> 16) & 0xff);
                px[1] = (uint8_t)((argb >> 8) & 0xff);
                px[2] = (uint8_t)(argb & 0xff);
                px[3] = a;
                if (dx < min_x) min_x = dx;
                if (dy < min_y) min_y = dy;
                if (dx + 1 > max_x) max_x = dx + 1;
                if (dy + 1 > max_y) max_y = dy + 1;
            }
        }
    }
    int64_t base_ms = ptsUs / 1000LL;
    info[1] = (jint)(base_ms + (int64_t)sub.start_display_time);
    info[2] = (jint)(base_ms + (int64_t)(sub.end_display_time > sub.start_display_time ? sub.end_display_time : (durationUs > 0 ? durationUs / 1000LL : 4000LL)));
    if (max_x > min_x && max_y > min_y) {
        info[0] = 1;
        info[3] = min_x;
        info[4] = min_y;
        info[5] = max_x - min_x;
        info[6] = max_y - min_y;
    } else {
        info[0] = 2;
    }
    avsubtitle_free(&sub);
    (*env)->SetIntArrayRegion(env, infoOut, 0, 9, info);
    return info[0];
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSubtitleBridge_nativeDestroyBitmapDecoder(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    EnchronBitmapDecoder *d = (EnchronBitmapDecoder *)(intptr_t)handle;
    if (!d) {
        return;
    }
    if (d->decoder) {
        avcodec_free_context(&d->decoder);
    }
    free(d);
}
