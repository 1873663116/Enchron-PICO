#include "enchron_subtitle_core.h"
#include "enchron_strbuf.h"
#include "enchron_trace.h"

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
    char default_font_family[128];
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
    "Style: Default,Noto Sans CJK SC,54,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,3.24,0,2,96,96,54,1\n"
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

static bool is_readable_regular_font(const char *path, size_t *size_out) {
    struct stat st;
    if (!path || path[0] == '\0' || stat(path, &st) != 0 || !S_ISREG(st.st_mode)) {
        return false;
    }
    if (st.st_size <= 0 || st.st_size > 64 * 1024 * 1024) {
        return false;
    }
    if (size_out) {
        *size_out = (size_t)st.st_size;
    }
    return true;
}

static bool add_font_file_to_library(ASS_Library *library, const char *full_path) {
    size_t file_size = 0;
    if (!library || !is_readable_regular_font(full_path, &file_size)) {
        return false;
    }
    FILE *fp = fopen(full_path, "rb");
    if (!fp) {
        return false;
    }
    char *buf = (char *)malloc(file_size);
    if (!buf) {
        fclose(fp);
        return false;
    }
    bool ok = false;
    if (fread(buf, 1, file_size, fp) == file_size) {
        const char *base = strrchr(full_path, '/');
        const char *name = base ? (base + 1) : full_path;
        ass_add_font(library, name, buf, (int)file_size);
        ok = true;
    }
    free(buf);
    fclose(fp);
    return ok;
}

static int font_fallback_priority(const char *name) {
    if (!name) return 0;
    if (strstr(name, "NotoSansCJK")) return 100;
    if (strstr(name, "SourceHanSans")) return 95;
    if (strstr(name, "PingFang")) return 92;
    if (strstr(name, "Hiragino Sans GB")) return 90;
    if (strstr(name, "STHeiti")) return 88;
    if (strstr(name, "NotoSerifCJK")) return 85;
    if (strstr(name, "DroidSansFallback")) return 80;
    if (strstr(name, "Arial Unicode")) return 75;
    if (strstr(name, "Roboto-Regular")) return 40;
    if (strstr(name, "Helvetica")) return 35;
    if (strstr(name, "DroidSans")) return 25;
    return 0;
}

static void infer_default_family_from_path(const char *path, char *out, size_t cap) {
    if (!out || cap == 0) return;
    if (path && strstr(path, "NotoSansCJK")) {
        snprintf(out, cap, "%s", "Noto Sans CJK SC");
    } else if (path && strstr(path, "NotoSerifCJK")) {
        snprintf(out, cap, "%s", "Noto Serif CJK SC");
    } else if (path && strstr(path, "PingFang")) {
        snprintf(out, cap, "%s", "PingFang SC");
    } else if (path && strstr(path, "Hiragino Sans GB")) {
        snprintf(out, cap, "%s", "Hiragino Sans GB");
    } else if (path && strstr(path, "STHeiti")) {
        snprintf(out, cap, "%s", "STHeiti");
    } else if (path && strstr(path, "Arial Unicode")) {
        snprintf(out, cap, "%s", "Arial Unicode MS");
    } else {
        snprintf(out, cap, "%s", "sans-serif");
    }
}

static void register_system_fallback_fonts(EnchronAssRenderer *r, const char *extra_font_dir) {
    static const char *const PRIORITY_FALLBACKS[] = {
        "/system/fonts/NotoSansCJK-Regular.ttc",
        "/product/fonts/NotoSansCJK-Regular.ttc",
        "/system_ext/fonts/NotoSansCJK-Regular.ttc",
        "/system/fonts/NotoSerifCJK-Regular.ttc",
        "/system/fonts/DroidSansFallback.ttf",
        "/System/Library/Fonts/PingFang.ttc",
        "/System/Library/Fonts/STHeiti Medium.ttc",
        "/System/Library/Fonts/Hiragino Sans GB.ttc",
        "/System/Library/Fonts/Supplemental/Arial Unicode.ttf",
        "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
        "/system/fonts/Roboto-Regular.ttf",
        "/System/Library/Fonts/Helvetica.ttc"
    };
    static const char *const LATIN_COMPANIONS[] = {
        "/system/fonts/Roboto-Regular.ttf",
        "/system/fonts/Roboto-Bold.ttf",
        "/system/fonts/Roboto-Italic.ttf",
        "/system/fonts/Roboto-BoldItalic.ttf"
    };

    int best_priority = 0;
    for (size_t i = 0; i < sizeof(PRIORITY_FALLBACKS) / sizeof(PRIORITY_FALLBACKS[0]); ++i) {
        const char *candidate = PRIORITY_FALLBACKS[i];
        if (is_readable_regular_font(candidate, NULL)) {
            int pri = font_fallback_priority(candidate);
            if (pri > best_priority) {
                best_priority = pri;
                snprintf(r->fallback_font_path, sizeof(r->fallback_font_path), "%s", candidate);
            }
            if (pri >= 80) {
                break;
            }
        }
    }

    if (r->fallback_font_path[0] != '\0') {
        add_font_file_to_library(r->library, r->fallback_font_path);
    }

    for (size_t i = 0; i < sizeof(LATIN_COMPANIONS) / sizeof(LATIN_COMPANIONS[0]); ++i) {
        if (strcmp(r->fallback_font_path, LATIN_COMPANIONS[i]) != 0) {
            add_font_file_to_library(r->library, LATIN_COMPANIONS[i]);
        }
    }

    if (extra_font_dir && extra_font_dir[0] != '\0') {
        DIR *dir = opendir(extra_font_dir);
        if (dir) {
            struct dirent *ent;
            int registered = 0;
            while ((ent = readdir(dir)) != NULL && registered < 32) {
                if (!has_font_suffix(ent->d_name)) {
                    continue;
                }
                char full[512];
                snprintf(full, sizeof(full), "%s/%s", extra_font_dir, ent->d_name);
                if (!is_readable_regular_font(full, NULL)) {
                    continue;
                }
                int pri = font_fallback_priority(ent->d_name);
                if (pri > best_priority || best_priority == 0) {
                    best_priority = pri > 0 ? pri : 10;
                    snprintf(r->fallback_font_path, sizeof(r->fallback_font_path), "%s", full);
                }
                if (add_font_file_to_library(r->library, full)) {
                    registered++;
                }
            }
            closedir(dir);
        }
    }

    infer_default_family_from_path(r->fallback_font_path, r->default_font_family, sizeof(r->default_font_family));
}

static void refresh_ass_fonts(EnchronAssRenderer *r) {
    const char *fallback = r->fallback_font_path[0] != '\0' ? r->fallback_font_path : NULL;
    const char *family = r->default_font_family[0] != '\0' ? r->default_font_family : "sans-serif";
    ass_set_fonts(r->renderer, fallback, family, ASS_FONTPROVIDER_NONE, NULL, 0);
}

static void strip_utf8_bom(const char **data, size_t *len) {
    if (*len >= 3 &&
        (uint8_t)(*data)[0] == 0xEF &&
        (uint8_t)(*data)[1] == 0xBB &&
        (uint8_t)(*data)[2] == 0xBF) {
        *data += 3;
        *len -= 3;
    }
}

static void append_sanitized_cue_text(EnchronStrBuf *dst, const char *src, size_t len) {
    strip_utf8_bom(&src, &len);
    size_t i = 0;
    while (i < len) {
        unsigned char c = (unsigned char)src[i];
        if (c == '\0' || c == '\r') {
            i++;
            continue;
        }
        if (c == '\n') {
            enchron_sb_append(dst, "\\N");
            i++;
            continue;
        }
        if (c == '<') {
            size_t close = i + 1;
            while (close < len && src[close] != '>' && src[close] != '\n' && (close - i) < 96) {
                close++;
            }
            if (close < len && src[close] == '>') {
                size_t tlen = close - i - 1;
                const char *tag = src + i + 1;
                if (tlen == 1 && (tag[0] == 'i' || tag[0] == 'I')) {
                    enchron_sb_append(dst, "{\\i1}");
                } else if (tlen == 2 && tag[0] == '/' && (tag[1] == 'i' || tag[1] == 'I')) {
                    enchron_sb_append(dst, "{\\i0}");
                } else if (tlen == 1 && (tag[0] == 'b' || tag[0] == 'B')) {
                    enchron_sb_append(dst, "{\\b1}");
                } else if (tlen == 2 && tag[0] == '/' && (tag[1] == 'b' || tag[1] == 'B')) {
                    enchron_sb_append(dst, "{\\b0}");
                } else if (tlen == 1 && (tag[0] == 'u' || tag[0] == 'U')) {
                    enchron_sb_append(dst, "{\\u1}");
                } else if (tlen == 2 && tag[0] == '/' && (tag[1] == 'u' || tag[1] == 'U')) {
                    enchron_sb_append(dst, "{\\u0}");
                } else if ((tlen == 2 && strncasecmp(tag, "br", 2) == 0) ||
                           (tlen == 3 && strncasecmp(tag, "br/", 3) == 0) ||
                           (tlen == 4 && strncasecmp(tag, "br /", 4) == 0)) {
                    enchron_sb_append(dst, "\\N");
                }
                i = close + 1;
                continue;
            }
        }
        if (c == '&') {
            if (i + 5 <= len && strncasecmp(src + i, "&amp;", 5) == 0) {
                enchron_sb_append_n(dst, "&", 1);
                i += 5;
                continue;
            }
            if (i + 4 <= len && strncasecmp(src + i, "&lt;", 4) == 0) {
                enchron_sb_append_n(dst, "<", 1);
                i += 4;
                continue;
            }
            if (i + 4 <= len && strncasecmp(src + i, "&gt;", 4) == 0) {
                enchron_sb_append_n(dst, ">", 1);
                i += 4;
                continue;
            }
            if (i + 6 <= len && strncasecmp(src + i, "&nbsp;", 6) == 0) {
                enchron_sb_append_n(dst, " ", 1);
                i += 6;
                continue;
            }
            if (i + 6 <= len && strncasecmp(src + i, "&quot;", 6) == 0) {
                enchron_sb_append_n(dst, "\"", 1);
                i += 6;
                continue;
            }
            if (i + 5 <= len && strncmp(src + i, "&#39;", 5) == 0) {
                enchron_sb_append_n(dst, "'", 1);
                i += 5;
                continue;
            }
            if (i + 6 <= len && strncasecmp(src + i, "&apos;", 6) == 0) {
                enchron_sb_append_n(dst, "'", 1);
                i += 6;
                continue;
            }
        }
        enchron_sb_append_n(dst, src + i, 1);
        i++;
    }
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
    strip_utf8_bom(&input, &len);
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
        size_t cur_len = strlen(p);
        while (cur_len > 0 && p[cur_len - 1] == '\r') {
            p[--cur_len] = '\0';
        }
        if (strncmp(p, "NOTE", 4) == 0 || strncmp(p, "STYLE", 5) == 0 || strncmp(p, "REGION", 6) == 0) {
            p = line_end ? line_end + 1 : p + cur_len;
            while (*p) {
                char *skip_nl = strchr(p, '\n');
                if (skip_nl) *skip_nl = '\0';
                size_t sl = strlen(p);
                while (sl > 0 && (p[sl - 1] == '\r' || p[sl - 1] == ' ')) {
                    p[--sl] = '\0';
                }
                p = skip_nl ? skip_nl + 1 : p + sl;
                if (sl == 0) break;
            }
            continue;
        }
        char *arrow = strstr(p, "-->");
        if (arrow) {
            int64_t start_ms = enchron_parse_srt_timestamp_ms(p);
            int64_t end_ms = enchron_parse_srt_timestamp_ms(arrow + 3);
            if (start_ms >= 0 && end_ms > start_ms) {
                EnchronStrBuf text_sb;
                enchron_sb_init(&text_sb);
                p = line_end ? line_end + 1 : p + cur_len;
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
                    append_sanitized_cue_text(&text_sb, p, l);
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
        p = line_end ? line_end + 1 : p + cur_len;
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
    register_system_fallback_fonts(r, extra_font_dir);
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
        const char *hdr = (const char *)header_bytes;
        size_t hdr_len = header_len;
        strip_utf8_bom(&hdr, &hdr_len);
        ass_process_codec_private(r->track, (char *)hdr, (int)hdr_len);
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
        const char *script = (const char *)data;
        size_t script_len = len;
        strip_utf8_bom(&script, &script_len);
        r->track = ass_read_memory(r->library, (char *)script, script_len, "UTF-8");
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
        EnchronStrBuf text_sb;
        enchron_sb_init(&text_sb);
        append_sanitized_cue_text(&text_sb, (const char *)data, len);
        if (text_sb.len == 0) {
            enchron_sb_free(&text_sb);
            return;
        }
        for (int i = r->track->n_events - 1; i >= 0; --i) {
            const ASS_Event *ev = &r->track->events[i];
            int64_t ev_start = (int64_t)ev->Start;
            int64_t ev_dur = (int64_t)ev->Duration;
            int64_t ds = ev_start - start_ms;
            int64_t dd = ev_dur - dur_ms;
            if (ds >= -15 && ds <= 15 && dd >= -15 && dd <= 15 &&
                ev->Text && strcmp(ev->Text, text_sb.data) == 0) {
                enchron_sb_free(&text_sb);
                return;
            }
        }
        char t0[32], t1[32];
        format_ass_time(start_ms, t0, sizeof(t0));
        format_ass_time(start_ms + dur_ms, t1, sizeof(t1));
        EnchronStrBuf evt;
        enchron_sb_init(&evt);
        enchron_sb_append_fmt(&evt, "Dialogue: 0,%s,%s,Default,,0,0,0,,%s\n", t0, t1, text_sb.data);
        ass_process_data(r->track, evt.data, (int)evt.len);
        enchron_sb_free(&evt);
        enchron_sb_free(&text_sb);
    } else if (len >= 9 && strncasecmp((const char *)data, "Dialogue:", 9) == 0) {
        ass_process_data(r->track, (char *)data, (int)len);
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
    enchron_trace_begin("enchron.sub.assRender");
    bool same_dst = (r->last_rgba_dst == rgba_dst);
    int detect_change = 0;
    ASS_Image *img = ass_render_frame(r->renderer, r->track, (long long)time_ms, &detect_change);
    EnchronAssFrameInfo info;
    memset(&info, 0, sizeof(info));
    info.detect_change = detect_change;
    info.canvas_width = r->width;
    info.canvas_height = r->height;
    if (!img) {
        if (!same_dst) {
            memset(rgba_dst, 0, needed);
        } else if (r->last_has_frame) {
            clear_rgba_rect(rgba_dst, r->width, r->last_min_x, r->last_min_y, r->last_max_x, r->last_max_y);
        }
        r->last_has_frame = 0;
        r->last_min_x = r->last_min_y = r->last_max_x = r->last_max_y = 0;
        r->last_rgba_dst = rgba_dst;
        ass_compute_static_interval(r, time_ms);
        *info_out = info;
        enchron_trace_end();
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
        enchron_trace_end();
        return 1;
    }
    if (!same_dst) {
        memset(rgba_dst, 0, needed);
        info.detect_change = 1;
    } else if (r->last_has_frame) {
        clear_rgba_rect(rgba_dst, r->width, r->last_min_x, r->last_min_y, r->last_max_x, r->last_max_y);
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
    enchron_trace_end();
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
    ctx->width = 0;
    ctx->height = 0;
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
    d->canvas_width = width > 0 ? width : 1920;
    d->canvas_height = height > 0 ? height : 1080;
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
    enchron_trace_begin("enchron.sub.assRender");
    AVPacket *pkt = av_packet_alloc();
    if (!pkt || av_new_packet(pkt, (int)packet_len) < 0) {
        if (pkt) av_packet_free(&pkt);
        enchron_trace_end();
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
        enchron_trace_end();
        return 0;
    }
    memset(rgba_dst, 0, needed);
    int src_w = d->decoder->width;
    int src_h = d->decoder->height;
    if (src_w <= 0 || src_h <= 0) {
        if (d->decoder->codec_id == AV_CODEC_ID_DVD_SUBTITLE) {
            src_w = 720;
            src_h = 480;
        } else if (d->decoder->codec_id == AV_CODEC_ID_DVB_SUBTITLE) {
            src_w = 720;
            src_h = 576;
        } else {
            src_w = d->canvas_width;
            src_h = d->canvas_height;
        }
    }
    for (unsigned int i = 0; i < sub.num_rects; ++i) {
        AVSubtitleRect *rect = sub.rects[i];
        if (!rect || rect->type != SUBTITLE_BITMAP || !rect->data[0] || !rect->data[1]) {
            continue;
        }
        if (rect->x + rect->w > src_w) src_w = rect->x + rect->w;
        if (rect->y + rect->h > src_h) src_h = rect->y + rect->h;
    }
    int min_x = d->canvas_width, min_y = d->canvas_height, max_x = 0, max_y = 0;
    for (unsigned int i = 0; i < sub.num_rects; ++i) {
        AVSubtitleRect *rect = sub.rects[i];
        if (!rect || rect->type != SUBTITLE_BITMAP || !rect->data[0] || !rect->data[1] || rect->w <= 0 || rect->h <= 0) {
            continue;
        }
        const uint32_t *palette = (const uint32_t *)rect->data[1];
        if (src_w == d->canvas_width && src_h == d->canvas_height) {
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
        } else {
            int dst_x0 = (int)((int64_t)rect->x * d->canvas_width / src_w);
            int dst_y0 = (int)((int64_t)rect->y * d->canvas_height / src_h);
            int dst_x1 = (int)(((int64_t)(rect->x + rect->w) * d->canvas_width + src_w - 1) / src_w);
            int dst_y1 = (int)(((int64_t)(rect->y + rect->h) * d->canvas_height + src_h - 1) / src_h);
            if (dst_x0 < 0) dst_x0 = 0;
            if (dst_y0 < 0) dst_y0 = 0;
            if (dst_x1 > d->canvas_width) dst_x1 = d->canvas_width;
            if (dst_y1 > d->canvas_height) dst_y1 = d->canvas_height;
            int dw = dst_x1 - dst_x0;
            int dh = dst_y1 - dst_y0;
            if (dw <= 0 || dh <= 0) continue;
            for (int dy = dst_y0; dy < dst_y1; ++dy) {
                int sy = (int)((int64_t)(dy - dst_y0) * rect->h / dh);
                if (sy >= rect->h) sy = rect->h - 1;
                const uint8_t *src_row = rect->data[0] + sy * rect->linesize[0];
                uint8_t *dst_row = rgba_dst + ((size_t)dy * (size_t)d->canvas_width) * 4U;
                for (int dx = dst_x0; dx < dst_x1; ++dx) {
                    int sx = (int)((int64_t)(dx - dst_x0) * rect->w / dw);
                    if (sx >= rect->w) sx = rect->w - 1;
                    uint32_t argb = palette[src_row[sx]];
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
    }
    int64_t base_ms = pts_us / 1000LL;
    int64_t start_ms = base_ms + (int64_t)sub.start_display_time;
    int64_t end_ms;
    if (sub.end_display_time != UINT32_MAX && sub.end_display_time > sub.start_display_time) {
        end_ms = base_ms + (int64_t)sub.end_display_time;
    } else if (duration_us > 0) {
        end_ms = start_ms + (duration_us / 1000LL);
    } else if (sub.end_display_time == UINT32_MAX) {
        end_ms = start_ms;
    } else {
        end_ms = start_ms + 4000LL;
    }
    if (start_ms < 0) start_ms = 0;
    if (start_ms > INT32_MAX) start_ms = INT32_MAX;
    if (end_ms < 0) end_ms = 0;
    if (end_ms > INT32_MAX) end_ms = INT32_MAX;
    info.start_ms = (int)start_ms;
    info.end_ms = (int)end_ms;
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
    enchron_trace_end();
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
