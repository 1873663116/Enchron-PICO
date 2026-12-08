#include "BluRayDiscBridge.h"
#include "enchron_ffmpeg_core.h"
#include "enchron_strbuf.h"
#include "enchron_subtitle_core.h"

#include <libavcodec/codec_id.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

typedef struct TestCaseResult {
    const char *name;
    bool passed;
    double elapsed_sec;
    char failure[256];
} TestCaseResult;

static TestCaseResult g_results[128];
static int g_result_count = 0;
static const char *g_current_failure = NULL;
static char g_failure_buf[256];

#define CHECK(cond, msg) do { \
    if (!(cond)) { \
        snprintf(g_failure_buf, sizeof(g_failure_buf), "%s (line %d)", (msg), __LINE__); \
        g_current_failure = g_failure_buf; \
        return; \
    } \
} while (0)

static double now_sec(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static void run_case(const char *name, void (*fn)(void)) {
    g_current_failure = NULL;
    g_failure_buf[0] = '\0';
    double t0 = now_sec();
    fn();
    double dt = now_sec() - t0;
    TestCaseResult *r = &g_results[g_result_count++];
    r->name = name;
    r->passed = (g_current_failure == NULL);
    r->elapsed_sec = dt;
    snprintf(r->failure, sizeof(r->failure), "%s", g_current_failure ? g_current_failure : "");
    if (!r->passed) {
        fprintf(stderr, "FAIL %s: %s\n", name, r->failure);
    }
}

static const char *resolve_sample_mp4(void) {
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

typedef struct BlurayMockContext {
    int close_calls;
    bool cancelled;
    bool interrupted;
    int read_calls;
} BlurayMockContext;

static int64_t mock_bd_image_read(void *ctx, int64_t offset, uint8_t *buf, int64_t count) {
    (void)offset;
    (void)buf;
    (void)count;
    BlurayMockContext *m = (BlurayMockContext *)ctx;
    m->read_calls++;
    return 0;
}

static bool mock_bd_is_cancelled(void *ctx) {
    return ((BlurayMockContext *)ctx)->cancelled;
}

static void mock_bd_set_interrupted(void *ctx, bool interrupted) {
    ((BlurayMockContext *)ctx)->interrupted = interrupted;
}

static void mock_bd_context_close(void *ctx) {
    ((BlurayMockContext *)ctx)->close_calls++;
}

static void test_strbuf_json_escaping(void) {
    EnchronStrBuf sb;
    enchron_sb_init(&sb);
    enchron_sb_append_json_str(&sb, "a\"b\\c\n\t\r");
    CHECK(sb.data != NULL && strcmp(sb.data, "\"a\\\"b\\\\c\\n\\t\\r\"") == 0, "json string escape mismatch");
    enchron_sb_free(&sb);
}

static void test_adts_header_synthesis(void) {
    uint8_t hdr[7];
    int n = enchron_synthesize_adts_header(hdr, 2, 48000, 2, 256);
    CHECK(n == 7, "expected 7-byte ADTS header");
    CHECK(hdr[0] == 0xFF && (hdr[1] & 0xF0) == 0xF0, "missing ADTS syncword");
    int frame_len = ((hdr[3] & 0x03) << 11) | (hdr[4] << 3) | ((hdr[5] >> 5) & 0x07);
    CHECK(frame_len == 263, "ADTS frame length mismatch");
    CHECK(enchron_synthesize_adts_header(hdr, 2, 12345, 2, 256) == -1, "invalid sample rate must fail");
    CHECK(enchron_synthesize_adts_header(hdr, 2, 48000, 0, 256) == -1, "zero channels must fail");
    CHECK(enchron_synthesize_adts_header(hdr, 2, 48000, 2, 0) == -1, "zero payload must fail");
}

static void test_bluray_open_invalid_path_returns_error(void) {
    char err[256] = {0};
    PBBlurayCatalog *cat = PBBlurayCatalogOpen("/nonexistent/enchron/bluray/path.iso", err, sizeof(err));
    CHECK(cat == NULL, "invalid bluray path must return NULL");
    CHECK(err[0] != '\0', "expected non-empty bluray error message");
    PBBlurayReader *reader = PBBlurayOpen("/nonexistent/enchron/bluray/path.iso", 0, err, sizeof(err));
    CHECK(reader == NULL, "invalid bluray reader open must return NULL");
}

static void test_bluray_io_context_close_once_on_failure(void) {
    BlurayMockContext ctx;
    memset(&ctx, 0, sizeof(ctx));
    PBBlurayIOCallbacks io;
    memset(&io, 0, sizeof(io));
    io.context = &ctx;
    io.imageReadAt = mock_bd_image_read;
    io.isCancelled = mock_bd_is_cancelled;
    io.setInterrupted = mock_bd_set_interrupted;
    io.contextClose = mock_bd_context_close;

    char err[256] = {0};
    PBBlurayCatalog *cat = PBBlurayCatalogOpenWithIO(PBBlurayAccessImage, &io, err, sizeof(err));
    CHECK(cat == NULL, "empty mock image must fail catalog open");
    CHECK(ctx.close_calls == 1, "contextClose must be invoked exactly once on open failure");
}

static void test_bluray_reader_io_cancelled_fails_cleanly(void) {
    BlurayMockContext ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.cancelled = true;
    PBBlurayIOCallbacks io;
    memset(&io, 0, sizeof(io));
    io.context = &ctx;
    io.imageReadAt = mock_bd_image_read;
    io.isCancelled = mock_bd_is_cancelled;
    io.setInterrupted = mock_bd_set_interrupted;
    io.contextClose = mock_bd_context_close;

    char err[256] = {0};
    PBBlurayReader *r = PBBlurayOpenWithIO(PBBlurayAccessImage, &io, 0, err, sizeof(err));
    CHECK(r == NULL, "cancelled bluray open must return NULL");
    CHECK(ctx.close_calls == 1, "contextClose must be called once when cancelled");
}

static void test_subtitle_srt_parsing_and_ass_render_caching(void) {
    CHECK(enchron_parse_srt_timestamp_ms("00:01:02,345") == 62345, "SRT timestamp parse failed");
    CHECK(enchron_parse_srt_timestamp_ms("01:02.500") == 62500, "VTT short timestamp parse failed");
    CHECK(enchron_parse_srt_timestamp_ms("bad") == -1, "invalid timestamp must return -1");

    EnchronAssRenderer *r = enchron_ass_create(640, 360, NULL, 0, "/System/Library/Fonts");
    CHECK(r != NULL, "failed to create libass renderer");
    const char *srt = "1\n00:00:01,000 --> 00:00:03,000\nHello Enchron\n\n";
    enchron_ass_load_external_script(r, "srt", (const uint8_t *)srt, strlen(srt));

    size_t cap = 640U * 360U * 4U;
    uint8_t *buf = (uint8_t *)calloc(1, cap);
    CHECK(buf != NULL, "alloc rgba buffer failed");

    EnchronAssFrameInfo info;
    int rc0 = enchron_ass_render_frame(r, 100, buf, cap, &info);
    CHECK(rc0 == 0 && info.has_frame == 0, "expected empty frame before subtitle start");

    int rc1 = enchron_ass_render_frame(r, 1500, buf, cap, &info);
    CHECK(rc1 >= 0 && info.canvas_width == 640 && info.canvas_height == 360, "render at 1500ms failed");

    EnchronAssFrameInfo info2;
    int rc2 = enchron_ass_render_frame(r, 1550, buf, cap, &info2);
    CHECK(rc2 == rc1, "unchanged subtitle frame status mismatch");

    enchron_ass_flush_events(r);
    int rc3 = enchron_ass_render_frame(r, 1500, buf, cap, &info2);
    CHECK(rc3 == 0 && info2.has_frame == 0, "flush must clear active subtitle events");

    free(buf);
    enchron_ass_destroy(r);
}

static void test_bitmap_subtitle_pgs_decoder_lifecycle(void) {
    EnchronBitmapDecoder *d = enchron_bitmap_sub_create((int)AV_CODEC_ID_HDMV_PGS_SUBTITLE, NULL, 0, 1920, 1080);
    CHECK(d != NULL, "failed to create PGS bitmap subtitle decoder");
    enchron_bitmap_sub_destroy(d);
}

typedef struct MemFileCtx {
    uint8_t *data;
    int64_t size;
    bool cancelled;
    int reads;
} MemFileCtx;

static int mem_read_at(void *opaque, int64_t pos, uint8_t *dst, int count) {
    MemFileCtx *m = (MemFileCtx *)opaque;
    m->reads++;
    if (pos < 0 || pos >= m->size) return 0;
    int64_t avail = m->size - pos;
    int to_read = (int)(avail < count ? avail : count);
    memcpy(dst, m->data + pos, (size_t)to_read);
    return to_read;
}

static bool mem_is_cancelled(void *opaque) {
    return ((MemFileCtx *)opaque)->cancelled;
}

static void mem_destroy(void *opaque) {
    MemFileCtx *m = (MemFileCtx *)opaque;
    free(m->data);
    free(m);
}

static void test_ffmpeg_probe_demux_audio_seek_and_custom_io(void) {
    const char *mp4 = resolve_sample_mp4();
    if (!mp4) {
        return;
    }

    EnchronDemuxSession *s = enchron_demux_open_path(mp4);
    CHECK(s != NULL, "failed to open real MP4 sample");
    CHECK(enchron_demux_get_lane_count(s) >= 2, "expected at least video + audio lanes");

    char *probe = enchron_demux_probe_json_alloc(s);
    CHECK(probe != NULL && strstr(probe, "\"VIDEO\"") != NULL && strstr(probe, "\"AUDIO\"") != NULL, "probe json missing VIDEO/AUDIO streams");
    free(probe);

    CHECK(enchron_demux_select_video_stream(s, 0), "select video stream 0 failed");
    int csd_size = 0;
    uint8_t *csd = enchron_demux_copy_video_annexb_csd_alloc(s, &csd_size);
    CHECK(csd != NULL && csd_size > 4 && csd[0] == 0 && csd[1] == 0 && csd[2] == 0 && csd[3] == 1, "expected valid Annex-B CSD");
    free(csd);

    uint8_t *pkt_buf = (uint8_t *)malloc(2 * 1024 * 1024);
    CHECK(pkt_buf != NULL, "alloc pkt_buf failed");
    int64_t vmeta[7] = {0};
    int vrc = enchron_demux_read_video_packet(s, pkt_buf, 2 * 1024 * 1024, vmeta);
    CHECK(vrc == 0 && vmeta[0] > 0 && vmeta[5] == 1, "first video packet read failed");

    uint64_t atoken = enchron_demux_select_audio_stream(s, 1, 8, -1);
    CHECK(atoken > 0, "select audio stream 1 failed");
    int ainfo[3] = {0};
    enchron_demux_audio_output_info(s, ainfo);
    CHECK(ainfo[0] >= 8000 && ainfo[1] >= 1 && ainfo[2] == 1, "audio output info invalid");

    int64_t ameta[6] = {0};
    int arc = enchron_demux_decode_audio_frame(s, pkt_buf, 2 * 1024 * 1024, ameta);
    CHECK(arc == 0 && ameta[0] > 0 && ameta[2] == ainfo[0], "audio PCM decode failed");

    CHECK(enchron_demux_seek(s, 5000000LL, 2), "seek to 5s failed");
    CHECK(enchron_demux_get_epoch(s) == 2 && enchron_demux_get_seek_count(s) == 1, "seek epoch/count mismatch");
    int vrc2 = enchron_demux_read_video_packet(s, pkt_buf, 2 * 1024 * 1024, vmeta);
    CHECK(vrc2 == 0 && vmeta[5] == 2, "post-seek video packet must carry new epoch 2");

    enchron_demux_release_stream(s, 1, atoken);
    enchron_demux_audio_output_info(s, ainfo);
    CHECK(ainfo[2] == -1, "released audio stream must clear audio_stream_index");
    enchron_demux_close(s);

    int fd = open(mp4, O_RDONLY);
    CHECK(fd >= 0, "open fd failed");
    struct stat st;
    CHECK(fstat(fd, &st) == 0 && st.st_size > 0, "fstat failed");
    EnchronDemuxSession *s_fd = enchron_demux_open_fd(fd, (int64_t)st.st_size);
    close(fd);
    CHECK(s_fd != NULL && enchron_demux_get_lane_count(s_fd) >= 2, "open_fd failed");
    enchron_demux_close(s_fd);

    FILE *fp = fopen(mp4, "rb");
    CHECK(fp != NULL, "fopen sample failed");
    uint8_t *raw = (uint8_t *)malloc((size_t)st.st_size);
    CHECK(raw != NULL && fread(raw, 1, (size_t)st.st_size, fp) == (size_t)st.st_size, "read sample into memory failed");
    fclose(fp);
    MemFileCtx *mc = (MemFileCtx *)calloc(1, sizeof(MemFileCtx));
    mc->data = raw;
    mc->size = (int64_t)st.st_size;
    EnchronByteSourceVTable vt = { .ctx = mc, .read_at = mem_read_at, .is_cancelled = mem_is_cancelled, .destroy = mem_destroy };
    EnchronDemuxSession *s_mem = enchron_demux_open_custom(vt, (int64_t)st.st_size);
    CHECK(s_mem != NULL && enchron_demux_get_lane_count(s_mem) >= 2 && mc->reads > 0, "custom byte source open failed");
    enchron_demux_close(s_mem);
    free(pkt_buf);
}

static void write_junit_xml(const char *path) {
    FILE *fp = fopen(path, "w");
    if (!fp) {
        return;
    }
    int failures = 0;
    double total_time = 0.0;
    for (int i = 0; i < g_result_count; ++i) {
        if (!g_results[i].passed) failures++;
        total_time += g_results[i].elapsed_sec;
    }
    fprintf(fp, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    fprintf(fp, "<testsuite name=\"NativeMediaHostTests\" tests=\"%d\" failures=\"%d\" errors=\"0\" skipped=\"0\" time=\"%.6f\">\n",
            g_result_count, failures, total_time);
    for (int i = 0; i < g_result_count; ++i) {
        const TestCaseResult *r = &g_results[i];
        if (r->passed) {
            fprintf(fp, "  <testcase classname=\"NativeMediaHostTests\" name=\"%s\" time=\"%.6f\"/>\n",
                    r->name, r->elapsed_sec);
        } else {
            fprintf(fp, "  <testcase classname=\"NativeMediaHostTests\" name=\"%s\" time=\"%.6f\">\n",
                    r->name, r->elapsed_sec);
            fprintf(fp, "    <failure message=\"%s\"/>\n", r->failure);
            fprintf(fp, "  </testcase>\n");
        }
    }
    fprintf(fp, "</testsuite>\n");
    fclose(fp);
}

int main(int argc, char **argv) {
    const char *junit_out = (argc > 1 && argv[1][0] != '\0') ? argv[1] : NULL;

    run_case("test_strbuf_json_escaping", test_strbuf_json_escaping);
    run_case("test_adts_header_synthesis", test_adts_header_synthesis);
    run_case("test_bluray_open_invalid_path_returns_error", test_bluray_open_invalid_path_returns_error);
    run_case("test_bluray_io_context_close_once_on_failure", test_bluray_io_context_close_once_on_failure);
    run_case("test_bluray_reader_io_cancelled_fails_cleanly", test_bluray_reader_io_cancelled_fails_cleanly);
    run_case("test_subtitle_srt_parsing_and_ass_render_caching", test_subtitle_srt_parsing_and_ass_render_caching);
    run_case("test_bitmap_subtitle_pgs_decoder_lifecycle", test_bitmap_subtitle_pgs_decoder_lifecycle);
    run_case("test_ffmpeg_probe_demux_audio_seek_and_custom_io", test_ffmpeg_probe_demux_audio_seek_and_custom_io);

    if (junit_out) {
        write_junit_xml(junit_out);
    }

    int failed = 0;
    for (int i = 0; i < g_result_count; ++i) {
        if (!g_results[i].passed) failed++;
    }
    if (failed > 0) {
        fprintf(stderr, "FAIL native_host_c (%d/%d passed)\n", g_result_count - failed, g_result_count);
        return 1;
    }
    printf("PASS native_host_c (%d/%d)\n", g_result_count, g_result_count);
    return 0;
}
