#include "enchron_subtitle_core.h"
#include "enchron_strbuf.h"

#include <ctype.h>
#include <dirent.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/stat.h>

#include <ass/ass.h>
#include <libavcodec/avcodec.h>

struct EnchronAssRenderer {
    ASS_Library *library;
    ASS_Renderer *renderer;
    ASS_Track *track;
    int width;
    int height;
    uint64_t change_id;
    int last_has_frame;
    int last_min_x;
    int last_min_y;
    int last_max_x;
    int last_max_y;
    int valid_interval_ready;
    int64_t valid_interval_start_ms;
    int64_t valid_interval_end_ms;
    const uint8_t *last_rgba_dst;
    char fallback_font_path[512];
};

struct EnchronBitmapDecoder {
    AVCodecContext *decoder;
    int canvas_width;
    int canvas_height;
};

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
            if (strstr(ent->d_name, "NotoSansCJK") || strstr(ent->d_name, "Roboto-Regular") ||
                strstr(ent->d_name, "DroidSans") || strstr(ent->d_name, "Helvetica") ||
                strstr(ent->d_name, "Arial")) {
                snprintf(r->fallback_font_path, sizeof(r->fallback_font_path), "%s", full);
            }
        }
        if (strstr(ent->d_name, "NotoSansCJK") ||
            strstr(ent->d_name, "Roboto") ||
            strstr(ent->d_name, "DroidSans") ||
            strstr(ent->d_name, "NotoSerif") ||
            strstr(ent->d_name, "Helvetica") ||
            strstr(ent->d_name, "Arial")) {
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

int64_t enchron_parse_srt_timestamp_ms(const char *s) {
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
            int64_t start_ms = enchron_parse_srt_timestamp_ms(p);
            int64_t end_ms = enchron_parse_srt_timestamp_ms(arrow + 3);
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

static void clear_rgba_rect(uint8_t *dst, int stride_px, int min_x, int min_y, int max_x, int max_y) {
    if (max_x <= min_x || max_y <= min_y) {
        return;
    }
    size_t row_bytes = (size_t)(max_x - min_x) * 4U;
    for (int y = min_y; y < max_y; ++y) {
        memset(dst + ((size_t)y * (size_t)stride_px + (size_t)min_x) * 4U, 0, row_bytes);
    }
}

static void ass_invalidate_cache(EnchronAssRenderer *r) {
    if (!r) {
        return;
    }
    r->valid_interval_ready = 0;
    r->valid_interval_start_ms = 0;
    r->valid_interval_end_ms = 0;
    r->last_rgba_dst = NULL;
}

static bool ass_event_has_time_animation(const ASS_Event *ev) {
    if (!ev) {
        return false;
    }
    if (ev->Effect && ev->Effect[0] != '\0') {
        return true;
    }
    const char *p = ev->Text;
    if (!p) {
        return false;
    }
    bool in_tag = false;
    while (*p) {
        if (*p == '{') {
            in_tag = true;
            p++;
            continue;
        }
        if (*p == '}') {
            in_tag = false;
            p++;
            continue;
        }
        if (in_tag && *p == '\\') {
            p++;
            char c = (char)tolower((unsigned char)*p);
            if (c == 'k') {
                return true;
            }
            if (c == 't' && (p[1] == '(' || p[1] == ' ' || p[1] == '\t' || p[1] == '\\' || p[1] == '}')) {
                return true;
            }
            if (strncasecmp(p, "move", 4) == 0 && (p[4] == '(' || p[4] == ' ' || p[4] == '\t')) {
                return true;
            }
            if (strncasecmp(p, "fad", 3) == 0 &&
                (p[3] == '(' || tolower((unsigned char)p[3]) == 'e' || p[3] == ' ' || p[3] == '\t')) {
                return true;
            }
            continue;
        }
        p++;
    }
    return false;
}

static void ass_compute_static_interval(EnchronAssRenderer *r, int64_t time_ms) {
    r->valid_interval_ready = 0;
    if (!r || !r->track) {
        return;
    }
    int64_t lo = INT64_MIN;
    int64_t hi = INT64_MAX;
    for (int i = 0; i < r->track->n_events; ++i) {
        const ASS_Event *ev = &r->track->events[i];
        int64_t start = (int64_t)ev->Start;
        int64_t dur = (int64_t)ev->Duration;
        if (dur <= 0) {
            continue;
        }
        int64_t end = start + dur;
        if (start <= time_ms && time_ms < end) {
            if (ass_event_has_time_animation(ev)) {
                return;
            }
            if (start > lo) lo = start;
            if (end < hi) hi = end;
        } else if (end <= time_ms) {
            if (end > lo) lo = end;
        } else {
            if (start < hi) hi = start;
        }
    }
    if (lo <= time_ms && time_ms < hi) {
        r->valid_interval_start_ms = lo;
        r->valid_interval_end_ms = hi;
        r->valid_interval_ready = 1;
    }
}

EnchronAssRenderer *enchron_ass_create(
    int width,
    int height,
    const uint8_t *header_bytes,
    size_t header_len,
    const char *extra_font_dir
) {
    EnchronAssRenderer *r = (EnchronAssRenderer *)calloc(1, sizeof(EnchronAssRenderer));
    if (!r) {
        return NULL;
    }
    r->width = width > 0 ? width : 1920;
    r->height = height > 0 ? height : 1080;
    r->library = ass_library_init();
    if (!r->library) {
        free(r);
        return NULL;
    }
    ass_set_message_cb(r->library, ass_silent_msg_cb, NULL);
    ass_set_extract_fonts(r->library, 1);
    register_fonts_from_dir(r, "/system/fonts");
    if (extra_font_dir && extra_font_dir[0] != '\0') {
        register_fonts_from_dir(r, extra_font_dir);
    }
    r->renderer = ass_renderer_init(r->library);
    if (!r->renderer) {
        ass_library_done(r->library);
        free(r);
        return NULL;
    }
    ass_set_frame_size(r->renderer, r->width, r->height);
    ass_set_storage_size(r->renderer, r->width, r->height);
    refresh_ass_fonts(r);

    r->track = ass_new_track(r->library);
    if (header_bytes && header_len > 0) {
        ass_process_codec_private(r->track, (char *)header_bytes, (int)header_len);
    } else {
        ass_process_codec_private(r->track, (char *)ENCHRON_DEFAULT_ASS_HEADER, (int)strlen(ENCHRON_DEFAULT_ASS_HEADER));
    }
    return r;
}

void enchron_ass_add_font(EnchronAssRenderer *r, const char *name, const uint8_t *data, size_t len) {
    if (!r || !r->library || !name || !data || len == 0) {
        return;
    }
    ass_add_font(r->library, name, (const char *)data, (int)len);
    refresh_ass_fonts(r);
    ass_invalidate_cache(r);
}

void enchron_ass_load_external_script(EnchronAssRenderer *r, const char *format, const uint8_t *data, size_t len) {
    if (!r || !r->library || !data || len == 0) {
        return;
    }
    if (format && (strcasecmp(format, "ass") == 0 || strcasecmp(format, "ssa") == 0)) {
        if (r->track) {
            ass_free_track(r->track);
        }
        r->track = ass_read_memory(r->library, (char *)data, len, NULL);
        if (!r->track) {
            r->track = ass_new_track(r->library);
        }
    } else {
        if (r->track) {
            ass_flush_events(r->track);
        }
        ingest_srt_or_vtt_text(r->track, (const char *)data, len);
    }
    r->last_has_frame = 0;
    ass_invalidate_cache(r);
}

void enchron_ass_ingest_packet(
    EnchronAssRenderer *r,
    const uint8_t *data,
    size_t len,
    int64_t pts_us,
    int64_t duration_us,
    bool is_plain_text
) {
    if (!r || !r->track || !data || len == 0) {
        return;
    }
    int64_t start_ms = pts_us / 1000LL;
    int64_t dur_ms = duration_us > 0 ? (duration_us / 1000LL) : 3000LL;
    if (is_plain_text) {
        char t0[32], t1[32];
        format_ass_time(start_ms, t0, sizeof(t0));
        format_ass_time(start_ms + dur_ms, t1, sizeof(t1));
        EnchronStrBuf evt;
        enchron_sb_init(&evt);
        enchron_sb_append_fmt(&evt, "Dialogue: 0,%s,%s,Default,,0,0,0,,", t0, t1);
        for (size_t i = 0; i < len; ++i) {
            char c = (char)data[i];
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
        ass_process_chunk(r->track, (char *)data, (int)len, (long long)start_ms, (long long)dur_ms);
    }
    ass_invalidate_cache(r);
}

void enchron_ass_flush_events(EnchronAssRenderer *r) {
    if (r && r->track) {
        ass_flush_events(r->track);
        r->last_has_frame = 0;
        ass_invalidate_cache(r);
    }
}

int enchron_ass_render_frame(
    EnchronAssRenderer *r,
    int64_t time_ms,
    uint8_t *rgba_dst,
    size_t rgba_cap,
    EnchronAssFrameInfo *info_out
) {
    if (!r || !r->renderer || !r->track || !rgba_dst || !info_out) {
        return -1;
    }
    size_t needed = (size_t)r->width * (size_t)r->height * 4U;
    if (rgba_cap < needed) {
        return -2;
    }
    if (r->valid_interval_ready &&
        r->last_rgba_dst == rgba_dst &&
        time_ms >= r->valid_interval_start_ms &&
        time_ms < r->valid_interval_end_ms) {
        EnchronAssFrameInfo cached;
        memset(&cached, 0, sizeof(cached));
        cached.detect_change = 0;
        cached.canvas_width = r->width;
        cached.canvas_height = r->height;
        if (r->last_has_frame) {
            cached.has_frame = 1;
            cached.content_x = r->last_min_x;
            cached.content_y = r->last_min_y;
            cached.content_width = r->last_max_x - r->last_min_x;
            cached.content_height = r->last_max_y - r->last_min_y;
        }
        *info_out = cached;
        return cached.has_frame;
    }
    bool same_dst = (r->last_rgba_dst == rgba_dst);
    int detect_change = 0;
    ASS_Image *img = ass_render_frame(r->renderer, r->track, (long long)time_ms, &detect_change);
    EnchronAssFrameInfo info;
    memset(&info, 0, sizeof(info));
    info.detect_change = detect_change;
    info.canvas_width = r->width;
    info.canvas_height = r->height;
    if (!img) {
        if (r->last_has_frame && same_dst) {
            clear_rgba_rect(rgba_dst, r->width, r->last_min_x, r->last_min_y, r->last_max_x, r->last_max_y);
        }
        r->last_has_frame = 0;
        r->last_min_x = r->last_min_y = r->last_max_x = r->last_max_y = 0;
        r->last_rgba_dst = rgba_dst;
        ass_compute_static_interval(r, time_ms);
        *info_out = info;
        return 0;
    }
    if (detect_change == 0 && r->last_has_frame && same_dst) {
        info.has_frame = 1;
        info.content_x = r->last_min_x;
        info.content_y = r->last_min_y;
        info.content_width = r->last_max_x - r->last_min_x;
        info.content_height = r->last_max_y - r->last_min_y;
        ass_compute_static_interval(r, time_ms);
        *info_out = info;
        return 1;
    }
    if (r->last_has_frame && same_dst) {
        clear_rgba_rect(rgba_dst, r->width, r->last_min_x, r->last_min_y, r->last_max_x, r->last_max_y);
    } else {
        int img_min_x = r->width, img_min_y = r->height, img_max_x = 0, img_max_y = 0;
        for (ASS_Image *cur = img; cur != NULL; cur = cur->next) {
            if (cur->w <= 0 || cur->h <= 0 || !cur->bitmap) continue;
            int x0 = cur->dst_x < 0 ? 0 : cur->dst_x;
            int y0 = cur->dst_y < 0 ? 0 : cur->dst_y;
            int x1 = cur->dst_x + cur->w > r->width ? r->width : cur->dst_x + cur->w;
            int y1 = cur->dst_y + cur->h > r->height ? r->height : cur->dst_y + cur->h;
            if (x0 < img_min_x) img_min_x = x0;
            if (y0 < img_min_y) img_min_y = y0;
            if (x1 > img_max_x) img_max_x = x1;
            if (y1 > img_max_y) img_max_y = y1;
        }
        clear_rgba_rect(rgba_dst, r->width, img_min_x, img_min_y, img_max_x, img_max_y);
    }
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
        int x_start = cur->dst_x < 0 ? -cur->dst_x : 0;
        int x_end = (cur->dst_x + cur->w > r->width) ? (r->width - cur->dst_x) : cur->w;
        int y_start = cur->dst_y < 0 ? -cur->dst_y : 0;
        int y_end = (cur->dst_y + cur->h > r->height) ? (r->height - cur->dst_y) : cur->h;
        if (x_start >= x_end || y_start >= y_end) {
            continue;
        }
        for (int y = y_start; y < y_end; ++y) {
            int dy = cur->dst_y + y;
            const uint8_t *src_row = cur->bitmap + y * cur->stride;
            uint8_t *dst_row = rgba_dst + ((size_t)dy * (size_t)r->width) * 4U;
            for (int x = x_start; x < x_end; ++x) {
                uint32_t s = src_row[x];
                if (s == 0) continue;
                uint32_t k = (s * (uint32_t)ca + 127U) / 255U;
                if (k == 0) continue;
                int dx = cur->dst_x + x;
                uint8_t *px = dst_row + (size_t)dx * 4U;
                uint32_t inv_k = 255U - k;
                px[0] = (uint8_t)((cr * k + px[0] * inv_k + 127U) / 255U);
                px[1] = (uint8_t)((cg * k + px[1] * inv_k + 127U) / 255U);
                px[2] = (uint8_t)((cb * k + px[2] * inv_k + 127U) / 255U);
                px[3] = (uint8_t)(k + (px[3] * inv_k + 127U) / 255U);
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
        r->last_has_frame = 1;
        r->last_min_x = min_x;
        r->last_min_y = min_y;
        r->last_max_x = max_x;
        r->last_max_y = max_y;
        info.has_frame = 1;
        info.content_x = min_x;
        info.content_y = min_y;
        info.content_width = max_x - min_x;
        info.content_height = max_y - min_y;
    } else {
        r->last_has_frame = 0;
        r->last_min_x = r->last_min_y = r->last_max_x = r->last_max_y = 0;
    }
    r->last_rgba_dst = rgba_dst;
    ass_compute_static_interval(r, time_ms);
    *info_out = info;
    return info.has_frame;
}

void enchron_ass_destroy(EnchronAssRenderer *r) {
    if (!r) {
        return;
    }
    if (r->track) ass_free_track(r->track);
    if (r->renderer) ass_renderer_done(r->renderer);
    if (r->library) ass_library_done(r->library);
    free(r);
}

EnchronBitmapDecoder *enchron_bitmap_sub_create(
    int codec_id,
    const uint8_t *extradata,
    size_t extradata_len,
    int width,
    int height
) {
    const AVCodec *codec = avcodec_find_decoder((enum AVCodecID)codec_id);
    if (!codec) {
        return NULL;
    }
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    if (!ctx) {
        return NULL;
    }
    ctx->width = width > 0 ? width : 1920;
    ctx->height = height > 0 ? height : 1080;
    if (extradata && extradata_len > 0) {
        ctx->extradata = (uint8_t *)av_mallocz(extradata_len + AV_INPUT_BUFFER_PADDING_SIZE);
        if (ctx->extradata) {
            memcpy(ctx->extradata, extradata, extradata_len);
            ctx->extradata_size = (int)extradata_len;
        }
    }
    if (avcodec_open2(ctx, codec, NULL) < 0) {
        avcodec_free_context(&ctx);
        return NULL;
    }
    EnchronBitmapDecoder *d = (EnchronBitmapDecoder *)calloc(1, sizeof(EnchronBitmapDecoder));
    if (!d) {
        avcodec_free_context(&ctx);
        return NULL;
    }
    d->decoder = ctx;
    d->canvas_width = ctx->width;
    d->canvas_height = ctx->height;
    return d;
}

int enchron_bitmap_sub_decode(
    EnchronBitmapDecoder *d,
    const uint8_t *packet_data,
    size_t packet_len,
    int64_t pts_us,
    int64_t duration_us,
    uint8_t *rgba_dst,
    size_t rgba_cap,
    EnchronBitmapFrameInfo *info_out
) {
    if (!d || !d->decoder || !packet_data || !rgba_dst || !info_out) {
        return -1;
    }
    size_t needed = (size_t)d->canvas_width * (size_t)d->canvas_height * 4U;
    if (rgba_cap < needed) {
        return -2;
    }
    AVPacket *pkt = av_packet_alloc();
    if (!pkt || av_new_packet(pkt, (int)packet_len) < 0) {
        if (pkt) av_packet_free(&pkt);
        return -1;
    }
    memcpy(pkt->data, packet_data, packet_len);
    pkt->pts = pts_us;
    pkt->duration = duration_us;

    AVSubtitle sub;
    memset(&sub, 0, sizeof(sub));
    int got_sub = 0;
    int ret = avcodec_decode_subtitle2(d->decoder, &sub, &got_sub, pkt);
    av_packet_free(&pkt);

    EnchronBitmapFrameInfo info;
    memset(&info, 0, sizeof(info));
    info.canvas_width = d->canvas_width;
    info.canvas_height = d->canvas_height;
    if (ret < 0 || !got_sub) {
        *info_out = info;
        return 0;
    }
    memset(rgba_dst, 0, needed);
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
            uint8_t *dst_row = rgba_dst + ((size_t)dy * (size_t)d->canvas_width) * 4U;
            for (int x = 0; x < rect->w; ++x) {
                int dx = rect->x + x;
                if (dx < 0 || dx >= d->canvas_width) continue;
                uint32_t argb = palette[src_row[x]];
                uint8_t a = (uint8_t)((argb >> 24) & 0xff);
                if (a == 0) continue;
                uint8_t *px = dst_row + (size_t)dx * 4U;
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
    int64_t base_ms = pts_us / 1000LL;
    info.start_ms = (int)(base_ms + (int64_t)sub.start_display_time);
    info.end_ms = (int)(base_ms + (int64_t)(sub.end_display_time > sub.start_display_time ? sub.end_display_time : (duration_us > 0 ? duration_us / 1000LL : 4000LL)));
    if (max_x > min_x && max_y > min_y) {
        info.event_code = 1;
        info.content_x = min_x;
        info.content_y = min_y;
        info.content_width = max_x - min_x;
        info.content_height = max_y - min_y;
    } else {
        info.event_code = 2;
    }
    avsubtitle_free(&sub);
    *info_out = info;
    return info.event_code;
}

void enchron_bitmap_sub_destroy(EnchronBitmapDecoder *d) {
    if (!d) {
        return;
    }
    if (d->decoder) {
        avcodec_free_context(&d->decoder);
    }
    free(d);
}
