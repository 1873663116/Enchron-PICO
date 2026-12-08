#include "enchron_ffmpeg_core.h"
#include "enchron_subtitle_core.h"

#include <ass/ass.h>
#include <dirent.h>
#include <math.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define BENCH_SAMPLES 7
#define BENCH_WARMUP 2
#define ASS_WIDTH 1920
#define ASS_HEIGHT 1080
#define ASS_STEADY_TICKS 100
#define DEDUP_PACKET_COUNT 2048
#define DEDUP_BUCKETS 4096

static double now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec * 1e3 + (double)ts.tv_nsec * 1e-6;
}

static int cmp_double(const void *a, const void *b) {
    double da = *(const double *)a;
    double db = *(const double *)b;
    return (da > db) - (da < db);
}

typedef struct BenchStats {
    double median_ms;
    double min_ms;
    double max_ms;
} BenchStats;

static BenchStats compute_stats(const double *samples, int n) {
    double sorted[32];
    memcpy(sorted, samples, (size_t)n * sizeof(double));
    qsort(sorted, (size_t)n, sizeof(double), cmp_double);
    BenchStats st;
    st.median_ms = sorted[n / 2];
    st.min_ms = sorted[0];
    st.max_ms = sorted[n - 1];
    return st;
}

static void ass_silent_cb(int level, const char *fmt, va_list va, void *data) {
    (void)level;
    (void)fmt;
    (void)va;
    (void)data;
}

typedef struct LegacyAssCtx {
    ASS_Library *library;
    ASS_Renderer *renderer;
    ASS_Track *track;
    int width;
    int height;
    char fallback_font[512];
} LegacyAssCtx;

static bool has_font_ext(const char *name) {
    size_t len = strlen(name);
    if (len < 4) return false;
    const char *ext = name + len - 4;
    return strcasecmp(ext, ".ttf") == 0 || strcasecmp(ext, ".otf") == 0 || strcasecmp(ext, ".ttc") == 0;
}

static void legacy_register_fonts(LegacyAssCtx *c, const char *dir_path) {
    DIR *dir = opendir(dir_path);
    if (!dir) return;
    struct dirent *ent;
    int registered = 0;
    while ((ent = readdir(dir)) != NULL && registered < 64) {
        if (!has_font_ext(ent->d_name)) continue;
        char full[512];
        snprintf(full, sizeof(full), "%s/%s", dir_path, ent->d_name);
        struct stat st;
        if (stat(full, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size <= 0 || st.st_size > 64 * 1024 * 1024) {
            continue;
        }
        if (c->fallback_font[0] == '\0') {
            if (strstr(ent->d_name, "NotoSansCJK") || strstr(ent->d_name, "Roboto-Regular") ||
                strstr(ent->d_name, "DroidSans") || strstr(ent->d_name, "Helvetica") ||
                strstr(ent->d_name, "Arial")) {
                snprintf(c->fallback_font, sizeof(c->fallback_font), "%s", full);
            }
        }
        if (strstr(ent->d_name, "NotoSansCJK") || strstr(ent->d_name, "Roboto") ||
            strstr(ent->d_name, "DroidSans") || strstr(ent->d_name, "NotoSerif") ||
            strstr(ent->d_name, "Helvetica") || strstr(ent->d_name, "Arial")) {
            FILE *fp = fopen(full, "rb");
            if (fp) {
                char *buf = (char *)malloc((size_t)st.st_size);
                if (buf) {
                    if (fread(buf, 1, (size_t)st.st_size, fp) == (size_t)st.st_size) {
                        ass_add_font(c->library, ent->d_name, buf, (int)st.st_size);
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

static const char *BENCH_ASS_SCRIPT =
    "[Script Info]\n"
    "ScriptType: v4.00+\n"
    "PlayResX: 1920\n"
    "PlayResY: 1080\n"
    "ScaledBorderAndShadow: yes\n"
    "[V4+ Styles]\n"
    "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
    "Style: Default,Helvetica,56,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,3.0,0,2,96,96,54,1\n"
    "[Events]\n"
    "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
    "Dialogue: 0,0:00:01.00,0:00:20.00,Default,,0,0,0,,Enchron Spatial Subtitle Performance Benchmark\\NSteady 10Hz 1080p Overlay Tick\n";

static LegacyAssCtx *legacy_ass_create(void) {
    LegacyAssCtx *c = (LegacyAssCtx *)calloc(1, sizeof(LegacyAssCtx));
    if (!c) return NULL;
    c->width = ASS_WIDTH;
    c->height = ASS_HEIGHT;
    c->library = ass_library_init();
    if (!c->library) {
        free(c);
        return NULL;
    }
    ass_set_message_cb(c->library, ass_silent_cb, NULL);
    ass_set_extract_fonts(c->library, 1);
    legacy_register_fonts(c, "/System/Library/Fonts");
    c->renderer = ass_renderer_init(c->library);
    if (!c->renderer) {
        ass_library_done(c->library);
        free(c);
        return NULL;
    }
    ass_set_frame_size(c->renderer, c->width, c->height);
    ass_set_storage_size(c->renderer, c->width, c->height);
    ass_set_fonts(c->renderer, c->fallback_font[0] ? c->fallback_font : NULL, "sans-serif", ASS_FONTPROVIDER_NONE, NULL, 0);
    c->track = ass_read_memory(c->library, (char *)BENCH_ASS_SCRIPT, strlen(BENCH_ASS_SCRIPT), NULL);
    if (!c->track) {
        ass_renderer_done(c->renderer);
        ass_library_done(c->library);
        free(c);
        return NULL;
    }
    return c;
}

static void legacy_ass_destroy(LegacyAssCtx *c) {
    if (!c) return;
    if (c->track) ass_free_track(c->track);
    if (c->renderer) ass_renderer_done(c->renderer);
    if (c->library) ass_library_done(c->library);
    free(c);
}

static int legacy_ass_render_full_clear(
    LegacyAssCtx *c,
    int64_t time_ms,
    uint8_t *rgba_dst,
    size_t rgba_cap,
    EnchronAssFrameInfo *info_out
) {
    size_t needed = (size_t)c->width * (size_t)c->height * 4U;
    if (rgba_cap < needed) return -2;
    memset(rgba_dst, 0, needed);
    int detect_change = 0;
    ASS_Image *img = ass_render_frame(c->renderer, c->track, (long long)time_ms, &detect_change);
    EnchronAssFrameInfo info;
    memset(&info, 0, sizeof(info));
    info.detect_change = detect_change;
    info.canvas_width = c->width;
    info.canvas_height = c->height;
    if (!img) {
        *info_out = info;
        return 0;
    }
    int min_x = c->width, min_y = c->height, max_x = 0, max_y = 0;
    for (ASS_Image *cur = img; cur != NULL; cur = cur->next) {
        if (cur->w <= 0 || cur->h <= 0 || !cur->bitmap) continue;
        uint8_t cr = (uint8_t)((cur->color >> 24) & 0xff);
        uint8_t cg = (uint8_t)((cur->color >> 16) & 0xff);
        uint8_t cb = (uint8_t)((cur->color >> 8) & 0xff);
        uint8_t ca = (uint8_t)(255 - (cur->color & 0xff));
        if (ca == 0) continue;
        int x_start = cur->dst_x < 0 ? -cur->dst_x : 0;
        int x_end = (cur->dst_x + cur->w > c->width) ? (c->width - cur->dst_x) : cur->w;
        int y_start = cur->dst_y < 0 ? -cur->dst_y : 0;
        int y_end = (cur->dst_y + cur->h > c->height) ? (c->height - cur->dst_y) : cur->h;
        if (x_start >= x_end || y_start >= y_end) continue;
        for (int y = y_start; y < y_end; ++y) {
            int dy = cur->dst_y + y;
            const uint8_t *src_row = cur->bitmap + y * cur->stride;
            uint8_t *dst_row = rgba_dst + ((size_t)dy * (size_t)c->width) * 4U;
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
        info.has_frame = 1;
        info.content_x = min_x;
        info.content_y = min_y;
        info.content_width = max_x - min_x;
        info.content_height = max_y - min_y;
    }
    *info_out = info;
    return info.has_frame;
}

static uint64_t sample_rgba_checksum(const uint8_t *buf, const EnchronAssFrameInfo *info) {
    if (!info->has_frame || info->content_width <= 0 || info->content_height <= 0) {
        return 0;
    }
    int cx = info->content_x + info->content_width / 2;
    int cy = info->content_y + info->content_height / 2;
    size_t idx = ((size_t)cy * (size_t)info->canvas_width + (size_t)cx) * 4U;
    uint64_t h = (uint64_t)info->content_width * 1315423911ULL ^ (uint64_t)info->content_height;
    h ^= ((uint64_t)buf[idx] << 24) | ((uint64_t)buf[idx + 1] << 16) | ((uint64_t)buf[idx + 2] << 8) | buf[idx + 3];
    return h;
}

static int run_bench_ass_steady_ticks(void) {
    LegacyAssCtx *legacy = legacy_ass_create();
    EnchronAssRenderer *opt = enchron_ass_create(ASS_WIDTH, ASS_HEIGHT, NULL, 0, "/System/Library/Fonts");
    if (!legacy || !opt) {
        fprintf(stderr, "BENCH1_ERROR: failed to initialize ASS renderers\n");
        legacy_ass_destroy(legacy);
        enchron_ass_destroy(opt);
        return 1;
    }
    enchron_ass_load_external_script(opt, "ass", (const uint8_t *)BENCH_ASS_SCRIPT, strlen(BENCH_ASS_SCRIPT));

    size_t cap = (size_t)ASS_WIDTH * (size_t)ASS_HEIGHT * 4U;
    uint8_t *buf_before = (uint8_t *)calloc(1, cap);
    uint8_t *buf_after = (uint8_t *)calloc(1, cap);
    if (!buf_before || !buf_after) {
        fprintf(stderr, "BENCH1_ERROR: failed to allocate 1080p RGBA buffers\n");
        free(buf_before);
        free(buf_after);
        legacy_ass_destroy(legacy);
        enchron_ass_destroy(opt);
        return 1;
    }

    EnchronAssFrameInfo init_before, init_after;
    int rcb = legacy_ass_render_full_clear(legacy, 1500, buf_before, cap, &init_before);
    int rca = enchron_ass_render_frame(opt, 1500, buf_after, cap, &init_after);
    if (rcb != 1 || rca != 1 || init_before.content_width <= 0 || init_after.content_width <= 0) {
        fprintf(stderr, "BENCH1_ERROR: initial cue draw failed (before=%d after=%d)\n", rcb, rca);
        free(buf_before);
        free(buf_after);
        legacy_ass_destroy(legacy);
        enchron_ass_destroy(opt);
        return 1;
    }
    if (memcmp(buf_before, buf_after, cap) != 0) {
        fprintf(stderr, "BENCH1_ERROR: initial 1080p pixel output mismatch between legacy and optimized\n");
        free(buf_before);
        free(buf_after);
        legacy_ass_destroy(legacy);
        enchron_ass_destroy(opt);
        return 1;
    }

    double samples_before[BENCH_SAMPLES];
    double samples_after[BENCH_SAMPLES];
    uint64_t csum_before = 0;
    uint64_t csum_after = 0;
    int unchanged_ticks = 0;
    int errors = 0;

    for (int iter = -BENCH_WARMUP; iter < BENCH_SAMPLES; ++iter) {
        uint64_t cb = 1469598103934665603ULL;
        double t0 = now_ms();
        for (int tick = 0; tick < ASS_STEADY_TICKS; ++tick) {
            EnchronAssFrameInfo info;
            int rc = legacy_ass_render_full_clear(legacy, 2000 + tick * 100, buf_before, cap, &info);
            if (rc != 1) errors++;
            cb = cb * 1099511628211ULL ^ sample_rgba_checksum(buf_before, &info);
        }
        double dt_before = now_ms() - t0;

        uint64_t ca = 1469598103934665603ULL;
        int iter_unchanged = 0;
        double t1 = now_ms();
        for (int tick = 0; tick < ASS_STEADY_TICKS; ++tick) {
            EnchronAssFrameInfo info;
            int rc = enchron_ass_render_frame(opt, 2000 + tick * 100, buf_after, cap, &info);
            if (rc != 1) errors++;
            if (info.detect_change == 0) iter_unchanged++;
            ca = ca * 1099511628211ULL ^ sample_rgba_checksum(buf_after, &info);
        }
        double dt_after = now_ms() - t1;

        if (iter >= 0) {
            samples_before[iter] = dt_before;
            samples_after[iter] = dt_after;
            csum_before = csum_before * 31ULL + cb;
            csum_after = csum_after * 31ULL + ca;
            unchanged_ticks = iter_unchanged;
        }
    }

    if (memcmp(buf_before, buf_after, cap) != 0 || csum_before != csum_after || errors != 0 || unchanged_ticks != ASS_STEADY_TICKS) {
        fprintf(
            stderr,
            "BENCH1_ERROR: verification failed (errors=%d unchanged=%d csum_before=%llu csum_after=%llu)\n",
            errors,
            unchanged_ticks,
            (unsigned long long)csum_before,
            (unsigned long long)csum_after
        );
        free(buf_before);
        free(buf_after);
        legacy_ass_destroy(legacy);
        enchron_ass_destroy(opt);
        return 1;
    }

    BenchStats sb = compute_stats(samples_before, BENCH_SAMPLES);
    BenchStats sa = compute_stats(samples_after, BENCH_SAMPLES);
    double speedup = sa.median_ms > 0.0 ? (sb.median_ms / sa.median_ms) : 0.0;
    printf(
        "BENCH1_ASS_1080P_STEADY_100TICKS n=%d errors=%d unchanged_ticks=%d/%d rect=%dx%d "
        "before_med_ms=%.3f before_range=%.3f..%.3f "
        "after_med_ms=%.4f after_range=%.4f..%.4f "
        "speedup=%.1fx checksum=0x%016llx\n",
        BENCH_SAMPLES,
        errors,
        unchanged_ticks,
        ASS_STEADY_TICKS,
        init_after.content_width,
        init_after.content_height,
        sb.median_ms,
        sb.min_ms,
        sb.max_ms,
        sa.median_ms,
        sa.min_ms,
        sa.max_ms,
        speedup,
        (unsigned long long)csum_after
    );

    free(buf_before);
    free(buf_after);
    legacy_ass_destroy(legacy);
    enchron_ass_destroy(opt);
    return 0;
}

typedef struct BenchDedupNode {
    int64_t pts_us;
    int64_t dts_us;
    int64_t file_pos;
    int pkt_size;
    struct BenchDedupNode *next;
    struct BenchDedupNode *hash_next;
} BenchDedupNode;

static uint32_t bench_subtitle_key_bucket(int64_t pts_us, int64_t dts_us, int size) {
    uint64_t h = (uint64_t)pts_us * 11400714819323198485ULL;
    h ^= (uint64_t)dts_us * 14029467366897019727ULL;
    h ^= (uint64_t)(uint32_t)size * 1609587929392839161ULL;
    h ^= h >> 33;
    return (uint32_t)(h & (DEDUP_BUCKETS - 1));
}

static uint64_t run_dedup_legacy_once(
    const int64_t *pts,
    const int64_t *dts,
    const int64_t *pos,
    const int *sizes,
    int n,
    int *inserted_out,
    int *dups_out
) {
    BenchDedupNode *head = NULL;
    BenchDedupNode *tail = NULL;
    int inserted = 0;
    int dups = 0;
    uint64_t acc = 0;

    for (int pass = 0; pass < 2; ++pass) {
        for (int i = 0; i < n; ++i) {
            bool found = false;
            for (BenchDedupNode *cur = head; cur != NULL; cur = cur->next) {
                if (cur->pts_us == pts[i] && cur->dts_us == dts[i] &&
                    cur->pkt_size == sizes[i] && (pos[i] < 0 || cur->file_pos == pos[i])) {
                    found = true;
                    break;
                }
            }
            if (found) {
                dups++;
                acc ^= (uint64_t)pts[i];
                continue;
            }
            BenchDedupNode *node = (BenchDedupNode *)calloc(1, sizeof(BenchDedupNode));
            if (!node) continue;
            node->pts_us = pts[i];
            node->dts_us = dts[i];
            node->file_pos = pos[i];
            node->pkt_size = sizes[i];
            if (tail) tail->next = node;
            else head = node;
            tail = node;
            inserted++;
            acc += (uint64_t)sizes[i];
        }
    }

    BenchDedupNode *cur = head;
    while (cur) {
        BenchDedupNode *next = cur->next;
        free(cur);
        cur = next;
    }
    *inserted_out = inserted;
    *dups_out = dups;
    return acc;
}

static uint64_t run_dedup_hash_once(
    const int64_t *pts,
    const int64_t *dts,
    const int64_t *pos,
    const int *sizes,
    int n,
    int *inserted_out,
    int *dups_out
) {
    BenchDedupNode *head = NULL;
    BenchDedupNode *tail = NULL;
    BenchDedupNode **buckets = (BenchDedupNode **)calloc(DEDUP_BUCKETS, sizeof(BenchDedupNode *));
    int inserted = 0;
    int dups = 0;
    uint64_t acc = 0;

    for (int pass = 0; pass < 2; ++pass) {
        for (int i = 0; i < n; ++i) {
            uint32_t bucket = bench_subtitle_key_bucket(pts[i], dts[i], sizes[i]);
            bool found = false;
            for (BenchDedupNode *cur = buckets[bucket]; cur != NULL; cur = cur->hash_next) {
                if (cur->pts_us == pts[i] && cur->dts_us == dts[i] &&
                    cur->pkt_size == sizes[i] && (pos[i] < 0 || cur->file_pos == pos[i])) {
                    found = true;
                    break;
                }
            }
            if (found) {
                dups++;
                acc ^= (uint64_t)pts[i];
                continue;
            }
            BenchDedupNode *node = (BenchDedupNode *)calloc(1, sizeof(BenchDedupNode));
            if (!node) continue;
            node->pts_us = pts[i];
            node->dts_us = dts[i];
            node->file_pos = pos[i];
            node->pkt_size = sizes[i];
            if (tail) tail->next = node;
            else head = node;
            tail = node;
            node->hash_next = buckets[bucket];
            buckets[bucket] = node;
            inserted++;
            acc += (uint64_t)sizes[i];
        }
    }

    BenchDedupNode *cur = head;
    while (cur) {
        BenchDedupNode *next = cur->next;
        free(cur);
        cur = next;
    }
    free(buckets);
    *inserted_out = inserted;
    *dups_out = dups;
    return acc;
}

static int run_bench_subtitle_dedup(void) {
    int64_t pts[DEDUP_PACKET_COUNT];
    int64_t dts[DEDUP_PACKET_COUNT];
    int64_t pos[DEDUP_PACKET_COUNT];
    int sizes[DEDUP_PACKET_COUNT];
    for (int i = 0; i < DEDUP_PACKET_COUNT; ++i) {
        pts[i] = (int64_t)i * 41667LL;
        dts[i] = pts[i];
        pos[i] = (int64_t)i * 1024LL + 4096LL;
        sizes[i] = 64 + (i % 192);
    }

    double samples_before[BENCH_SAMPLES];
    double samples_after[BENCH_SAMPLES];
    uint64_t csum_before = 0;
    uint64_t csum_after = 0;
    int errors = 0;

    for (int iter = -BENCH_WARMUP; iter < BENCH_SAMPLES; ++iter) {
        int ins_b = 0, dup_b = 0;
        double t0 = now_ms();
        uint64_t cb = run_dedup_legacy_once(pts, dts, pos, sizes, DEDUP_PACKET_COUNT, &ins_b, &dup_b);
        double dt_b = now_ms() - t0;

        int ins_a = 0, dup_a = 0;
        double t1 = now_ms();
        uint64_t ca = run_dedup_hash_once(pts, dts, pos, sizes, DEDUP_PACKET_COUNT, &ins_a, &dup_a);
        double dt_a = now_ms() - t1;

        if (ins_b != DEDUP_PACKET_COUNT || dup_b != DEDUP_PACKET_COUNT ||
            ins_a != DEDUP_PACKET_COUNT || dup_a != DEDUP_PACKET_COUNT || cb != ca) {
            errors++;
        }
        if (iter >= 0) {
            samples_before[iter] = dt_b;
            samples_after[iter] = dt_a;
            csum_before ^= cb;
            csum_after ^= ca;
        }
    }

    if (errors != 0 || csum_before != csum_after) {
        fprintf(stderr, "BENCH2_ERROR: dedup mismatch (errors=%d)\n", errors);
        return 1;
    }

    BenchStats sb = compute_stats(samples_before, BENCH_SAMPLES);
    BenchStats sa = compute_stats(samples_after, BENCH_SAMPLES);
    double speedup = sa.median_ms > 0.0 ? (sb.median_ms / sa.median_ms) : 0.0;
    printf(
        "BENCH2_SUBTITLE_DEDUP_2048PKTS n=%d errors=%d ops=%d "
        "before_med_ms=%.3f before_range=%.3f..%.3f "
        "after_med_ms=%.4f after_range=%.4f..%.4f "
        "speedup=%.1fx checksum=0x%016llx\n",
        BENCH_SAMPLES,
        errors,
        DEDUP_PACKET_COUNT * 2,
        sb.median_ms,
        sb.min_ms,
        sb.max_ms,
        sa.median_ms,
        sa.min_ms,
        sa.max_ms,
        speedup,
        (unsigned long long)csum_after
    );
    return 0;
}

static const char *resolve_bench_mp4(void) {
    static const char *candidates[] = {
        "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/TestVectors/Enchron/PlaybackBehavior/pq-hevc-10bit-avsync-10s.mp4",
        NULL
    };
    const char *env_path = getenv("ENCHRON_HOST_TEST_MP4");
    if (env_path && access(env_path, R_OK) == 0) {
        return env_path;
    }
    for (int i = 0; candidates[i] != NULL; ++i) {
        if (access(candidates[i], R_OK) == 0) {
            return candidates[i];
        }
    }
    return NULL;
}

static int run_bench_mp4_demux_and_audio(void) {
    const char *mp4 = resolve_bench_mp4();
    if (!mp4) {
        printf("BENCH3_MP4_SKIPPED reason=no_sample_mp4\n");
        return 0;
    }

    size_t buf_cap = 2U * 1024U * 1024U;
    uint8_t *buf = (uint8_t *)malloc(buf_cap);
    if (!buf) {
        fprintf(stderr, "BENCH3_ERROR: malloc failed\n");
        return 1;
    }

    double video_samples[BENCH_SAMPLES];
    double audio_samples[BENCH_SAMPLES];
    uint64_t video_pkts_last = 0;
    uint64_t video_bytes_last = 0;
    uint64_t video_csum = 0;
    uint64_t audio_frames_last = 0;
    uint64_t audio_pcm_bytes_last = 0;
    uint64_t audio_csum = 0;
    int audio_rate = 0;
    int audio_ch = 0;
    int errors = 0;

    for (int iter = -1; iter < BENCH_SAMPLES; ++iter) {
        EnchronDemuxSession *vs = enchron_demux_open_path(mp4);
        if (!vs || !enchron_demux_select_video_stream(vs, 0)) {
            errors++;
            if (vs) enchron_demux_close(vs);
            break;
        }
        uint64_t vpkts = 0;
        uint64_t vbytes = 0;
        uint64_t vcs = 0;
        double tv0 = now_ms();
        while (true) {
            int64_t vmeta[7] = {0};
            int rc = enchron_demux_read_video_packet(vs, buf, buf_cap, vmeta);
            if (rc == 1) break;
            if (rc != 0 || vmeta[0] <= 0) {
                errors++;
                break;
            }
            vpkts++;
            vbytes += (uint64_t)vmeta[0];
            vcs ^= ((uint64_t)buf[0] << 16) | ((uint64_t)buf[vmeta[0] / 2] << 8) | buf[vmeta[0] - 1];
        }
        double dtv = now_ms() - tv0;
        enchron_demux_close(vs);

        EnchronDemuxSession *as = enchron_demux_open_path(mp4);
        if (!as) {
            errors++;
            break;
        }
        uint64_t atoken = enchron_demux_select_audio_stream(as, 1, 8, -1);
        if (atoken == 0) {
            errors++;
            enchron_demux_close(as);
            break;
        }
        int ainfo[3] = {0};
        enchron_demux_audio_output_info(as, ainfo);
        audio_rate = ainfo[0];
        audio_ch = ainfo[1];

        uint64_t aframes = 0;
        uint64_t abytes = 0;
        uint64_t acs = 0;
        double ta0 = now_ms();
        while (true) {
            int64_t ameta[6] = {0};
            int rc = enchron_demux_decode_audio_frame(as, buf, buf_cap, ameta);
            if (rc == 1) break;
            if (rc != 0 || ameta[0] < 0) {
                errors++;
                break;
            }
            aframes++;
            abytes += (uint64_t)ameta[0];
            if (ameta[0] >= 4) {
                uint32_t word = 0;
                memcpy(&word, buf, sizeof(word));
                acs ^= (uint64_t)word;
            }
        }
        double dta = now_ms() - ta0;
        enchron_demux_release_stream(as, 1, atoken);
        enchron_demux_close(as);

        if (iter >= 0) {
            video_samples[iter] = dtv;
            audio_samples[iter] = dta;
            video_pkts_last = vpkts;
            video_bytes_last = vbytes;
            video_csum = vcs;
            audio_frames_last = aframes;
            audio_pcm_bytes_last = abytes;
            audio_csum = acs;
        }
    }

    free(buf);
    if (errors != 0 || video_pkts_last == 0 || audio_frames_last == 0) {
        fprintf(stderr, "BENCH3_ERROR: mp4 benchmark failed (errors=%d vpkts=%llu aframes=%llu)\n",
                errors, (unsigned long long)video_pkts_last, (unsigned long long)audio_frames_last);
        return 1;
    }

    BenchStats sv = compute_stats(video_samples, BENCH_SAMPLES);
    BenchStats sa = compute_stats(audio_samples, BENCH_SAMPLES);
    double v_ops_sec = (double)video_pkts_last / (sv.median_ms * 1e-3);
    double v_us_pkt = (sv.median_ms * 1e3) / (double)video_pkts_last;
    double v_mb_sec = ((double)video_bytes_last / (1024.0 * 1024.0)) / (sv.median_ms * 1e-3);
    double a_ops_sec = (double)audio_frames_last / (sa.median_ms * 1e-3);
    double a_us_frame = (sa.median_ms * 1e3) / (double)audio_frames_last;
    double a_dur_sec = (audio_rate > 0 && audio_ch > 0)
        ? ((double)audio_pcm_bytes_last / ((double)audio_rate * (double)audio_ch * sizeof(float)))
        : 0.0;
    double a_rt_factor = (sa.median_ms > 0.0) ? (a_dur_sec / (sa.median_ms * 1e-3)) : 0.0;

    printf(
        "BENCH3A_VIDEO_DEMUX_ANNEXB n=%d errors=%d packets=%llu bytes=%llu "
        "med_ms=%.3f range=%.3f..%.3f ops_per_sec=%.0f us_per_pkt=%.2f mb_per_sec=%.1f checksum=0x%016llx\n",
        BENCH_SAMPLES,
        errors,
        (unsigned long long)video_pkts_last,
        (unsigned long long)video_bytes_last,
        sv.median_ms,
        sv.min_ms,
        sv.max_ms,
        v_ops_sec,
        v_us_pkt,
        v_mb_sec,
        (unsigned long long)video_csum
    );
    printf(
        "BENCH3B_AUDIO_DECODE_F32PCM n=%d errors=%d frames=%llu pcm_bytes=%llu rate=%d ch=%d "
        "med_ms=%.3f range=%.3f..%.3f ops_per_sec=%.0f us_per_frame=%.2f realtime=%.1fx checksum=0x%016llx\n",
        BENCH_SAMPLES,
        errors,
        (unsigned long long)audio_frames_last,
        (unsigned long long)audio_pcm_bytes_last,
        audio_rate,
        audio_ch,
        sa.median_ms,
        sa.min_ms,
        sa.max_ms,
        a_ops_sec,
        a_us_frame,
        a_rt_factor,
        (unsigned long long)audio_csum
    );
    return 0;
}

int main(void) {
    if (run_bench_ass_steady_ticks() != 0) return 1;
    if (run_bench_subtitle_dedup() != 0) return 1;
    if (run_bench_mp4_demux_and_audio() != 0) return 1;
    return 0;
}
