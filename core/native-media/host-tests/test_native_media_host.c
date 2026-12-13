#include "BluRayDiscBridge.h"
#include "bluray_host_helpers.h"
#include "enchron_ffmpeg_core.h"
#include "enchron_strbuf.h"
#include "enchron_subtitle_core.h"

#include <libavcodec/codec_id.h>
#include <fcntl.h>
#include <limits.h>
#include <math.h>
#include <pthread.h>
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

typedef struct BlockedReadThreadArgs {
    PBBlurayReader *reader;
    uint8_t buf[192];
    int result;
} BlockedReadThreadArgs;

static void *blocked_read_thread_fn(void *arg) {
    BlockedReadThreadArgs *a = (BlockedReadThreadArgs *)arg;
    a->result = PBBlurayRead(a->reader, a->buf, (int)sizeof(a->buf));
    return NULL;
}

static void test_bluray_interrupt_unblocks_remote_callback_and_allows_fresh_operation(void) {
    const char *corpus = bluray_resolve_corpus_root();
    char synth_dir[PATH_MAX] = {0};
    int close_calls = 0;
    PBBlurayIOCallbacks io;
    PBBlurayReader *reader = NULL;
    char err[256] = {0};
    BlurayLocalImageCtx *img_ctx = NULL;
    BlurayLocalTreeCtx *tree_ctx = NULL;

    if (corpus) {
        char image_path[PATH_MAX];
        snprintf(image_path, sizeof(image_path), "%s/DolbyVision-Profile7-FEL/FEL_test_for_AVS.iso", corpus);
        img_ctx = bluray_local_image_ctx_create(image_path, &close_calls, &io);
        CHECK(img_ctx != NULL, "failed to create local image IO context");
        reader = PBBlurayOpenWithIO(PBBlurayAccessImage, &io, 0, err, sizeof(err));
        CHECK(reader != NULL, "failed to open FEL ISO reader with IO callbacks");
    } else {
        CHECK(bluray_create_synthetic_bdmv(synth_dir, sizeof(synth_dir)), "failed to create synthetic BDMV");
        tree_ctx = bluray_local_tree_ctx_create(synth_dir, NULL, 0, false, &close_calls, &io);
        CHECK(tree_ctx != NULL, "failed to create synthetic tree IO context");
        reader = PBBlurayOpenWithIO(PBBlurayAccessFiles, &io, 0, err, sizeof(err));
        CHECK(reader != NULL, "failed to open synthetic BDMV reader with IO callbacks");
    }

    pthread_mutex_t *mu = img_ctx ? &img_ctx->mu : &tree_ctx->mu;
    pthread_cond_t *entered_cond = img_ctx ? &img_ctx->entered_cond : &tree_ctx->entered_cond;
    bool *block_flag = img_ctx ? &img_ctx->block_next_read : &tree_ctx->block_next_read;
    bool *entered_flag = img_ctx ? &img_ctx->read_entered : &tree_ctx->read_entered;

    pthread_mutex_lock(mu);
    *block_flag = true;
    *entered_flag = false;
    pthread_mutex_unlock(mu);

    BlockedReadThreadArgs targs;
    memset(&targs, 0, sizeof(targs));
    targs.reader = reader;
    targs.result = 999;

    double t_start = now_sec();
    pthread_t th;
    CHECK(pthread_create(&th, NULL, blocked_read_thread_fn, &targs) == 0, "pthread_create failed");

    pthread_mutex_lock(mu);
    struct timespec wait_deadline;
    clock_gettime(CLOCK_REALTIME, &wait_deadline);
    wait_deadline.tv_sec += 2;
    while (!*entered_flag) {
        if (pthread_cond_timedwait(entered_cond, mu, &wait_deadline) != 0) {
            break;
        }
    }
    bool did_enter = *entered_flag;
    pthread_mutex_unlock(mu);
    CHECK(did_enter, "remote read callback never entered blocking wait");

    PBBlurayReaderSetInterrupted(reader, true);
    pthread_join(th, NULL);
    double elapsed = now_sec() - t_start;
    CHECK(targs.result <= 0, "interrupted PBBlurayRead must fail or return <= 0");
    CHECK(elapsed < 2.0, "PBBlurayReaderSetInterrupted must unblock remote callback well under 2s");

    PBBlurayReaderSetInterrupted(reader, false);
    int64_t sought = PBBluraySeekBytes(reader, 0);
    CHECK(sought == 0, "fresh seek after clearing interrupt must succeed");

    uint8_t fresh_buf[192];
    memset(fresh_buf, 0, sizeof(fresh_buf));
    int got = PBBlurayRead(reader, fresh_buf, (int)sizeof(fresh_buf));
    CHECK(got == 192, "fresh PBBlurayRead after clearing interrupt must read 192 bytes");
    CHECK(fresh_buf[4] == 0x47, "fresh read packet must contain MPEG-TS sync byte 0x47");

    PBBlurayClose(reader);
    CHECK(close_calls == 1, "contextClose must be called exactly once on PBBlurayClose");
    if (synth_dir[0] != '\0') {
        bluray_remove_tree(synth_dir);
    }
}

static void test_bluray_fel_iso_and_directory_expose_same_selected_title(void) {
    const char *corpus = bluray_resolve_corpus_root();
    if (!corpus) {
        char synth_dir[PATH_MAX] = {0};
        CHECK(bluray_create_synthetic_bdmv(synth_dir, sizeof(synth_dir)), "failed to create synthetic BDMV");
        char bdmv_dir[PATH_MAX];
        snprintf(bdmv_dir, sizeof(bdmv_dir), "%s/BDMV", synth_dir);
        char err[256] = {0};
        PBBlurayCatalog *root_cat = PBBlurayCatalogOpen(synth_dir, err, sizeof(err));
        CHECK(root_cat != NULL, "synthetic root catalog open failed");
        PBBlurayCatalog *bdmv_cat = PBBlurayCatalogOpen(bdmv_dir, err, sizeof(err));
        CHECK(bdmv_cat != NULL, "synthetic BDMV subdir catalog open failed");
        CHECK(bluray_catalogs_equal(root_cat, bdmv_cat), "root and BDMV catalog must match");
        CHECK(PBBlurayCatalogCount(root_cat) == 1, "expected 1 synthetic title");
        PBBlurayCatalogClose(root_cat);
        PBBlurayCatalogClose(bdmv_cat);
        bluray_remove_tree(synth_dir);
        return;
    }

    char folder_bdmv[PATH_MAX];
    char image_path[PATH_MAX];
    snprintf(folder_bdmv, sizeof(folder_bdmv), "%s/DolbyVision-Profile7-FEL/FEL_test_for_AVS/BDMV", corpus);
    snprintf(image_path, sizeof(image_path), "%s/DolbyVision-Profile7-FEL/FEL_test_for_AVS.iso", corpus);

    char err[256] = {0};
    PBBlurayCatalog *image_cat = PBBlurayCatalogOpen(image_path, err, sizeof(err));
    CHECK(image_cat != NULL, "FEL ISO catalog open failed");
    PBBlurayCatalog *dir_cat = PBBlurayCatalogOpen(folder_bdmv, err, sizeof(err));
    CHECK(dir_cat != NULL, "FEL BDMV directory catalog open failed");

    int io_close_calls = 0;
    PBBlurayIOCallbacks io;
    BlurayLocalImageCtx *img_ctx = bluray_local_image_ctx_create(image_path, &io_close_calls, &io);
    CHECK(img_ctx != NULL, "failed to create ranged image IO context");
    PBBlurayCatalog *ranged_cat = PBBlurayCatalogOpenWithIO(PBBlurayAccessImage, &io, err, sizeof(err));
    CHECK(ranged_cat != NULL, "FEL ranged image IO catalog open failed");

    CHECK(bluray_catalogs_equal(image_cat, dir_cat), "FEL ISO and BDMV directory catalogs must be identical");
    CHECK(bluray_catalogs_equal(image_cat, ranged_cat), "FEL ISO and ranged image IO catalogs must be identical");

    int64_t xml_size = -1;
    const uint8_t *xml = PBBlurayCatalogMetadataXML(image_cat, &xml_size);
    CHECK(xml == NULL && xml_size == 0, "FEL disc must have no metadata XML");
    CHECK(PBBlurayCatalogCount(image_cat) == 1, "FEL disc must expose exactly 1 title");

    PBBlurayTitleInfo title;
    CHECK(PBBlurayCatalogTitleAt(image_cat, 0, &title), "failed to fetch FEL title 0");
    CHECK(title.playlistID == 0, "FEL title playlistID must be 0");
    CHECK(title.isMain, "FEL title must be marked isMain");
    CHECK(title.chapterCount == 1, "FEL title chapterCount must be 1");
    CHECK(fabs((double)title.duration90k / 90000.0 - 119.911444444) < 0.000001, "FEL duration mismatch");
    CHECK(title.clipCount == 1, "FEL title clipCount must be 1");

    PBBlurayClipInfo clip;
    CHECK(PBBlurayCatalogClipAt(image_cat, 0, 0, &clip), "failed to fetch FEL clip 0");
    CHECK(strcmp(clip.clipID, "00000") == 0, "FEL clipID must be 00000");
    CHECK(clip.startTime90k == 0, "FEL clip startTime90k must be 0");
    CHECK(clip.inTime90k == 4200ULL * 90000ULL, "FEL clip inTime90k must be 4200s");
    CHECK(fabs((double)clip.outTime90k / 90000.0 - 4319.911444444) < 0.000001, "FEL clip outTime mismatch");
    CHECK(clip.byteStart == 0, "FEL clip byteStart must be 0");
    CHECK(clip.byteEnd == 169881600ULL, "FEL clip byteEnd must be 169881600");
    CHECK(clip.stillMode == 0 && clip.stillTime == 0, "FEL clip stillMode/stillTime must be 0");
    CHECK(!clip.hasInteractiveGraphics, "FEL clip must not have interactive graphics");
    CHECK(clip.streamCount == 1, "FEL clip streamCount must be 1");

    PBBlurayStreamInfo stream;
    CHECK(PBBlurayCatalogStreamAt(image_cat, 0, 0, 0, &stream), "failed to fetch FEL stream 0");
    CHECK(stream.format == 8, "FEL stream format must be 8");
    CHECK(stream.rate == 1, "FEL stream rate must be 1");

    PBBlurayCatalogClose(image_cat);
    PBBlurayCatalogClose(dir_cat);
    PBBlurayCatalogClose(ranged_cat);
    CHECK(io_close_calls == 1, "ranged image contextClose must be called once");

    PBBlurayReader *reader = PBBlurayOpen(image_path, title.playlistID, err, sizeof(err));
    CHECK(reader != NULL, "FEL ISO reader open failed");
    uint8_t bytes[192];
    memset(bytes, 0, sizeof(bytes));
    CHECK(PBBlurayRead(reader, bytes, (int)sizeof(bytes)) == 192, "FEL ISO read 192 bytes failed");
    const uint8_t expected_prefix[5] = { 0x26, 0x5c, 0x57, 0xbc, 0x47 };
    CHECK(memcmp(bytes, expected_prefix, 5) == 0, "FEL ISO first 5 bytes mismatch");
    CHECK(PBBluraySize(reader) == 169881600ULL, "FEL ISO reader size mismatch");
    CHECK(PBBlurayTell(reader) == 192ULL, "FEL ISO reader tell mismatch");
    CHECK(PBBluraySeekBytes(reader, 0) == 0, "FEL ISO seek to 0 failed");
    memset(bytes, 0, sizeof(bytes));
    CHECK(PBBlurayRead(reader, bytes, (int)sizeof(bytes)) == 192, "FEL ISO re-read after seek failed");
    CHECK(memcmp(bytes, expected_prefix, 5) == 0, "FEL ISO re-read bytes mismatch");
    PBBlurayClose(reader);
}

static void test_bluray_avs_catalog_keeps_stable_playlist_ids_across_iso_and_directory(void) {
    const char *corpus = bluray_resolve_corpus_root();
    if (!corpus) {
        char synth_dir[PATH_MAX] = {0};
        CHECK(bluray_create_synthetic_bdmv(synth_dir, sizeof(synth_dir)), "failed to create synthetic BDMV");
        char err[256] = {0};
        PBBlurayReader *reader = PBBlurayOpen(synth_dir, 0, err, sizeof(err));
        CHECK(reader != NULL, "synthetic reader open failed");
        CHECK(PBBlurayReaderClipCount(reader) == 1, "expected 1 synthetic clip");
        CHECK(PBBluraySeekTime(reader, 0) >= 0, "synthetic seek time failed");
        uint8_t pkt[192] = {0};
        CHECK(PBBlurayRead(reader, pkt, 192) == 192 && pkt[4] == 0x47, "synthetic read packet failed");
        PBBlurayClose(reader);
        bluray_remove_tree(synth_dir);
        return;
    }

    char folder[PATH_MAX];
    char image_path[PATH_MAX];
    snprintf(folder, sizeof(folder), "%s/AVS-HD-709/HDMV-2d", corpus);
    snprintf(image_path, sizeof(image_path), "%s/AVS-HD-709/HDMV-2d.iso", corpus);

    char err[256] = {0};
    PBBlurayCatalog *image_cat = PBBlurayCatalogOpen(image_path, err, sizeof(err));
    CHECK(image_cat != NULL, "AVS ISO catalog open failed");
    PBBlurayCatalog *dir_cat = PBBlurayCatalogOpen(folder, err, sizeof(err));
    CHECK(dir_cat != NULL, "AVS directory catalog open failed");

    CHECK(bluray_catalogs_equal(image_cat, dir_cat), "AVS ISO and directory catalogs must match exactly");
    CHECK(PBBlurayCatalogCount(image_cat) == 110, "AVS catalog must expose 110 titles");

    for (uint32_t expected_id = 0; expected_id < 3; ++expected_id) {
        PBBlurayTitleInfo ti;
        CHECK(PBBlurayCatalogTitleAt(image_cat, expected_id, &ti), "AVS prefix title lookup failed");
        CHECK(ti.playlistID == expected_id, "AVS first 3 playlistIDs must be 0, 1, 2");
    }

    uint32_t idx_pl2 = UINT32_MAX;
    uint32_t idx_pl99 = UINT32_MAX;
    uint32_t total = PBBlurayCatalogCount(image_cat);
    for (uint32_t i = 0; i < total; ++i) {
        PBBlurayTitleInfo ti;
        if (PBBlurayCatalogTitleAt(image_cat, i, &ti)) {
            if (ti.playlistID == 2) idx_pl2 = i;
            if (ti.playlistID == 99) idx_pl99 = i;
        }
    }
    CHECK(idx_pl2 != UINT32_MAX, "AVS playlist 2 not found");
    CHECK(idx_pl99 != UINT32_MAX, "AVS playlist 99 not found");

    PBBlurayTitleInfo pl2;
    PBBlurayClipInfo pl2_clip;
    CHECK(PBBlurayCatalogTitleAt(image_cat, idx_pl2, &pl2), "fetch AVS playlist 2 failed");
    CHECK(pl2.duration90k == 324324000ULL, "AVS playlist 2 duration must be 3603.6s");
    CHECK(PBBlurayCatalogClipAt(image_cat, idx_pl2, 0, &pl2_clip), "fetch AVS playlist 2 clip 0 failed");
    CHECK(strcmp(pl2_clip.clipID, "00004") == 0, "AVS playlist 2 clipID must be 00004");
    CHECK(pl2_clip.inTime90k == 600ULL * 90000ULL, "AVS playlist 2 inTime must be 600s");
    CHECK(pl2_clip.outTime90k == 378324000ULL, "AVS playlist 2 outTime must be 4203.6s");
    CHECK(pl2_clip.byteStart == 0, "AVS playlist 2 byteStart must be 0");
    CHECK(pl2_clip.byteEnd == 58841088ULL, "AVS playlist 2 byteEnd must be 58841088");

    PBBlurayTitleInfo pl99;
    PBBlurayClipInfo pl99_clip;
    CHECK(PBBlurayCatalogTitleAt(image_cat, idx_pl99, &pl99), "fetch AVS playlist 99 failed");
    CHECK(pl99.chapterCount == 2, "AVS playlist 99 chapterCount must be 2");
    CHECK(PBBlurayCatalogClipAt(image_cat, idx_pl99, 0, &pl99_clip), "fetch AVS playlist 99 clip 0 failed");
    CHECK(pl99_clip.stillMode == 0 && pl99_clip.stillTime == 0, "AVS playlist 99 stillMode/stillTime must be 0");
    CHECK(pl99_clip.hasInteractiveGraphics, "AVS playlist 99 clip 0 must have interactive graphics");

    PBBlurayCatalogClose(image_cat);
    PBBlurayCatalogClose(dir_cat);

    PBBlurayReader *reader = PBBlurayOpen(image_path, 99, err, sizeof(err));
    CHECK(reader != NULL, "AVS ISO reader open playlist 99 failed");
    CHECK(PBBlurayReaderClipCount(reader) == 30, "AVS playlist 99 clipCount must be 30");
    PBBlurayClipInfo middle;
    CHECK(PBBlurayReaderClipAt(reader, 10, &middle), "AVS playlist 99 clip 10 lookup failed");
    CHECK(middle.byteStart == 208128ULL, "AVS playlist 99 clip 10 byteStart mismatch");
    CHECK(middle.startTime90k == 900900ULL, "AVS playlist 99 clip 10 startTime90k mismatch");

    int64_t sought = PBBluraySeekTime(reader, 900900ULL);
    CHECK(sought >= 0, "AVS playlist 99 PBBluraySeekTime failed");
    CHECK((uint64_t)sought < PBBluraySize(reader), "AVS playlist 99 seek position must be within title size");
    uint8_t packet[192];
    memset(packet, 0, sizeof(packet));
    CHECK(PBBlurayRead(reader, packet, (int)sizeof(packet)) == 192, "AVS playlist 99 post-seek read failed");
    CHECK(packet[4] == 0x47, "AVS playlist 99 post-seek packet missing 0x47 sync byte");
    PBBlurayClose(reader);
}

static void test_bluray_directory_callbacks_read_real_remote_shape(void) {
    const char *corpus = bluray_resolve_corpus_root();
    char synth_dir[PATH_MAX] = {0};
    char folder[PATH_MAX];
    if (corpus) {
        snprintf(folder, sizeof(folder), "%s/DolbyVision-Profile7-FEL/FEL_test_for_AVS", corpus);
    } else {
        CHECK(bluray_create_synthetic_bdmv(synth_dir, sizeof(synth_dir)), "failed to create synthetic BDMV");
        strcpy(folder, synth_dir);
    }

    int cat_close_calls = 0;
    PBBlurayIOCallbacks io;
    BlurayLocalTreeCtx *cat_ctx = bluray_local_tree_ctx_create(folder, NULL, 0, false, &cat_close_calls, &io);
    CHECK(cat_ctx != NULL, "failed to create directory callback context");
    char err[256] = {0};
    PBBlurayCatalog *catalog = PBBlurayCatalogOpenWithIO(PBBlurayAccessFiles, &io, err, sizeof(err));
    CHECK(catalog != NULL, "PBBlurayCatalogOpenWithIO(PBBlurayAccessFiles) failed");
    CHECK(PBBlurayCatalogCount(catalog) == 1, "expected 1 title from directory callbacks");
    PBBlurayTitleInfo ti;
    PBBlurayClipInfo ci;
    CHECK(PBBlurayCatalogTitleAt(catalog, 0, &ti) && ti.playlistID == 0, "expected playlistID 0");
    CHECK(PBBlurayCatalogClipAt(catalog, 0, 0, &ci), "expected clip 0");
    if (corpus) {
        CHECK(ci.byteEnd == 169881600ULL, "FEL directory callback clip byteEnd mismatch");
    } else {
        CHECK(ci.byteEnd == 6144ULL, "synthetic directory callback clip byteEnd mismatch");
    }
    int f_open = cat_ctx->file_open_calls;
    int f_close = cat_ctx->file_close_calls;
    int d_open = cat_ctx->dir_open_calls;
    int d_close = cat_ctx->dir_close_calls;
    PBBlurayCatalogClose(catalog);
    CHECK(cat_close_calls == 1, "catalog directory contextClose must be called once");
    CHECK(f_open > 0 && d_open > 0, "directory callbacks must have been exercised");
    CHECK(f_open >= f_close && d_open >= d_close, "handle tracking sanity");

    int rdr_close_calls = 0;
    PBBlurayIOCallbacks rio;
    BlurayLocalTreeCtx *rdr_ctx = bluray_local_tree_ctx_create(folder, NULL, 0, false, &rdr_close_calls, &rio);
    CHECK(rdr_ctx != NULL, "failed to create reader directory callback context");
    PBBlurayReader *reader = PBBlurayOpenWithIO(PBBlurayAccessFiles, &rio, 0, err, sizeof(err));
    CHECK(reader != NULL, "PBBlurayOpenWithIO(PBBlurayAccessFiles) failed");
    uint8_t bytes[192];
    memset(bytes, 0, sizeof(bytes));
    CHECK(PBBlurayRead(reader, bytes, (int)sizeof(bytes)) == 192, "directory callback reader read failed");
    if (corpus) {
        const uint8_t expected_prefix[5] = { 0x26, 0x5c, 0x57, 0xbc, 0x47 };
        CHECK(memcmp(bytes, expected_prefix, 5) == 0, "FEL directory callback first 5 bytes mismatch");
    } else {
        CHECK(bytes[4] == 0x47, "synthetic directory callback packet sync mismatch");
    }
    PBBlurayClose(reader);
    CHECK(rdr_close_calls == 1, "reader directory contextClose must be called once");

    if (synth_dir[0] != '\0') {
        bluray_remove_tree(synth_dir);
    }
}

static void test_bluray_callback_catalog_reads_authoritative_disc_name(void) {
    const char *corpus = bluray_resolve_corpus_root();
    char synth_dir[PATH_MAX] = {0};
    char folder[PATH_MAX];
    if (corpus) {
        snprintf(folder, sizeof(folder), "%s/DolbyVision-Profile7-FEL/FEL_test_for_AVS", corpus);
    } else {
        CHECK(bluray_create_synthetic_bdmv(synth_dir, sizeof(synth_dir)), "failed to create synthetic BDMV");
        strcpy(folder, synth_dir);
    }

    const char *xml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        "<disclib xmlns=\"urn:BDA:bdmv;disclib\"\n"
        "         xmlns:di=\"urn:BDA:bdmv;discinfo\">\n"
        "  <di:discinfo><di:title><di:name>Injected Authoritative Name</di:name></di:title></di:discinfo>\n"
        "</disclib>\n";

    int close_calls = 0;
    PBBlurayIOCallbacks io;
    BlurayLocalTreeCtx *ctx = bluray_local_tree_ctx_create(
        folder,
        (const uint8_t *)xml,
        strlen(xml),
        false,
        &close_calls,
        &io
    );
    CHECK(ctx != NULL, "failed to create metadata overlay tree context");

    char err[256] = {0};
    PBBlurayCatalog *catalog = PBBlurayCatalogOpenWithIO(PBBlurayAccessFiles, &io, err, sizeof(err));
    CHECK(catalog != NULL, "metadata overlay catalog open failed");

    int64_t xml_size = 0;
    const uint8_t *xml_bytes = PBBlurayCatalogMetadataXML(catalog, &xml_size);
    CHECK(xml_bytes != NULL && xml_size == (int64_t)strlen(xml), "PBBlurayCatalogMetadataXML did not return injected XML");
    CHECK(memcmp(xml_bytes, xml, (size_t)xml_size) == 0, "returned metadata XML bytes mismatch");

    char disc_name[256] = {0};
    CHECK(bluray_parse_disc_name_xml(xml_bytes, (size_t)xml_size, disc_name, sizeof(disc_name)), "disc name XML parse failed");
    CHECK(strcmp(disc_name, "Injected Authoritative Name") == 0, "authoritative disc name mismatch");

    PBBlurayCatalogClose(catalog);
    CHECK(close_calls == 1, "metadata overlay contextClose must be called once");
    if (synth_dir[0] != '\0') {
        bluray_remove_tree(synth_dir);
    }
}

static void test_bluray_metadata_parser_reads_only_standard_disc_name_path(void) {
    const char *xml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        "<disclib xmlns=\"urn:BDA:bdmv;disclib\"\n"
        "         xmlns:di=\"urn:BDA:bdmv;discinfo\">\n"
        "  <di:discinfo>\n"
        "    <di:title><di:name>  Sintel Blu-ray  </di:name></di:title>\n"
        "    <di:toc><di:title di:title_number=\"7\"><di:name>Not a disc name</di:name></di:title></di:toc>\n"
        "  </di:discinfo>\n"
        "</disclib>\n";
    char name[256] = {0};
    CHECK(bluray_parse_disc_name_xml((const uint8_t *)xml, strlen(xml), name, sizeof(name)), "valid metadata XML must parse");
    CHECK(strcmp(name, "Sintel Blu-ray") == 0, "trimmed disc name must equal Sintel Blu-ray");
}

static void test_bluray_metadata_parser_rejects_malformed_xml_and_wrong_name_path(void) {
    const char *malformed = "<disclib><discinfo><title>";
    const char *wrong_path =
        "<disclib xmlns=\"urn:BDA:bdmv;disclib\"\n"
        "         xmlns:di=\"urn:BDA:bdmv;discinfo\">\n"
        "  <di:discinfo><di:toc><di:title><di:name>Playlist label</di:name></di:title></di:toc></di:discinfo>\n"
        "</disclib>\n";
    char name[256] = {0};
    CHECK(!bluray_parse_disc_name_xml((const uint8_t *)malformed, strlen(malformed), name, sizeof(name)), "malformed XML must be rejected");
    CHECK(!bluray_parse_disc_name_xml((const uint8_t *)wrong_path, strlen(wrong_path), name, sizeof(name)), "wrong disc name path must be rejected");
}

static void test_bluray_metadata_parser_rejects_external_entities(void) {
    const char *xxe =
        "<?xml version=\"1.0\"?>\n"
        "<!DOCTYPE disclib [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>\n"
        "<disclib xmlns=\"urn:BDA:bdmv;disclib\"\n"
        "         xmlns:di=\"urn:BDA:bdmv;discinfo\">\n"
        "  <di:discinfo><di:title><di:name>&xxe;</di:name></di:title></di:discinfo>\n"
        "</disclib>\n";
    char name[256] = {0};
    CHECK(!bluray_parse_disc_name_xml((const uint8_t *)xxe, strlen(xxe), name, sizeof(name)), "external entity XML must be rejected");
}

static void test_bluray_raw_m2ts_not_misidentified_as_image(void) {
    const char *corpus = bluray_resolve_corpus_root();
    char temp_m2ts[PATH_MAX] = {0};
    char file_path[PATH_MAX];
    if (corpus) {
        snprintf(file_path, sizeof(file_path), "%s/DolbyVision-Profile7-FEL/FEL_test_for_AVS/BDMV/STREAM/00000.m2ts", corpus);
    } else {
        char tmpl[] = "/tmp/enchron-raw-m2ts-XXXXXX";
        int fd = mkstemp(tmpl);
        CHECK(fd >= 0, "failed to create temp raw M2TS file");
        uint8_t buf[32 * 192];
        memset(buf, 0, sizeof(buf));
        for (int i = 0; i < 32; ++i) {
            buf[i * 192 + 4] = 0x47;
        }
        CHECK(write(fd, buf, sizeof(buf)) == (ssize_t)sizeof(buf), "failed to write temp raw M2TS");
        close(fd);
        strcpy(temp_m2ts, tmpl);
        strcpy(file_path, tmpl);
    }

    char err[256] = {0};
    PBBlurayCatalog *catalog = PBBlurayCatalogOpen(file_path, err, sizeof(err));
    CHECK(catalog == NULL, "raw M2TS must not open as Blu-ray catalog");
    CHECK(strncmp(err, "unsupported:", 12) == 0, "raw M2TS must be classified as unsupported");
    if (temp_m2ts[0] != '\0') {
        unlink(temp_m2ts);
    }
}

static void test_bluray_encrypted_disc_rejected_even_when_playlist_readable(void) {
    const char *corpus = bluray_resolve_corpus_root();
    char synth_dir[PATH_MAX] = {0};
    char folder[PATH_MAX];
    if (corpus) {
        snprintf(folder, sizeof(folder), "%s/DolbyVision-Profile7-FEL/FEL_test_for_AVS", corpus);
    } else {
        CHECK(bluray_create_synthetic_bdmv(synth_dir, sizeof(synth_dir)), "failed to create synthetic BDMV");
        strcpy(folder, synth_dir);
    }

    int close_calls = 0;
    PBBlurayIOCallbacks io;
    BlurayLocalTreeCtx *ctx = bluray_local_tree_ctx_create(folder, NULL, 0, true, &close_calls, &io);
    CHECK(ctx != NULL, "failed to create encrypted overlay tree context");

    char err[256] = {0};
    PBBlurayCatalog *catalog = PBBlurayCatalogOpenWithIO(PBBlurayAccessFiles, &io, err, sizeof(err));
    CHECK(catalog == NULL, "encrypted disc must be rejected");
    CHECK(strncmp(err, "encrypted:", 10) == 0, "encrypted disc error must carry encrypted: prefix");
    CHECK(close_calls == 1, "encrypted disc contextClose must be called once on rejection");

    if (synth_dir[0] != '\0') {
        bluray_remove_tree(synth_dir);
    }
}

static void test_bluray_malformed_bdmv_index_reported_as_corrupt(void) {
    char tmpl[] = "/tmp/enchron-corrupt-bluray-XXXXXX";
    char *folder = mkdtemp(tmpl);
    CHECK(folder != NULL, "mkdtemp failed");
    char bdmv_dir[PATH_MAX];
    char index_file[PATH_MAX];
    snprintf(bdmv_dir, sizeof(bdmv_dir), "%s/BDMV", folder);
    snprintf(index_file, sizeof(index_file), "%s/BDMV/index.bdmv", folder);
    CHECK(mkdir(bdmv_dir, 0755) == 0, "mkdir BDMV failed");
    FILE *fp = fopen(index_file, "wb");
    CHECK(fp != NULL, "fopen index.bdmv failed");
    const uint8_t bad_bytes[3] = { 0x00, 0x01, 0x02 };
    CHECK(fwrite(bad_bytes, 1, sizeof(bad_bytes), fp) == sizeof(bad_bytes), "fwrite index.bdmv failed");
    fclose(fp);

    char err[256] = {0};
    PBBlurayCatalog *catalog = PBBlurayCatalogOpen(folder, err, sizeof(err));
    CHECK(catalog == NULL, "malformed BDMV index must fail catalog open");
    CHECK(strncmp(err, "corrupt:", 8) == 0, "malformed BDMV/index.bdmv must be classified as corrupt");

    bluray_remove_tree(folder);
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

    const char *anim_ass =
        "[Script Info]\n"
        "ScriptType: v4.00+\n"
        "PlayResX: 640\n"
        "PlayResY: 360\n"
        "[V4+ Styles]\n"
        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
        "Style: Default,Helvetica,40,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,0,2,20,20,20,1\n"
        "[Events]\n"
        "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
        "Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\\move(120,280,520,120)}Moving Cue\n";
    enchron_ass_load_external_script(r, "ass", (const uint8_t *)anim_ass, strlen(anim_ass));
    EnchronAssFrameInfo a1, a2;
    int ra1 = enchron_ass_render_frame(r, 1200, buf, cap, &a1);
    int ra2 = enchron_ass_render_frame(r, 3800, buf, cap, &a2);
    CHECK(ra1 == 1 && ra2 == 1, "animated ASS cue must render at both timestamps");
    CHECK(a1.content_x != a2.content_x || a1.content_y != a2.content_y, "animated \\move cue must not be frozen by static interval cache");

    free(buf);
    enchron_ass_destroy(r);
}

static uint64_t fnv1a_rgba_hash(const uint8_t *buf, size_t len) {
    uint64_t h = 14695981039346656037ULL;
    for (size_t i = 0; i < len; ++i) {
        h ^= (uint64_t)buf[i];
        h *= 1099511628211ULL;
    }
    return h;
}

static size_t count_opaque_pixels_outside(
    const uint8_t *buf,
    int w,
    int h,
    int x0,
    int y0,
    int x1,
    int y1
) {
    size_t count = 0;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            if (x >= x0 && x < x1 && y >= y0 && y < y1) continue;
            if (buf[((size_t)y * (size_t)w + (size_t)x) * 4U + 3U] != 0) {
                count++;
            }
        }
    }
    return count;
}

static void test_subtitle_cjk_ideographic_all_text_formats(void) {
    const int W = 640;
    const int H = 360;
    const size_t cap = (size_t)W * (size_t)H * 4U;
    uint8_t *buf = (uint8_t *)calloc(1, cap);
    CHECK(buf != NULL, "alloc rgba buffer failed");

    EnchronAssRenderer *r_srt = enchron_ass_create(W, H, NULL, 0, NULL);
    CHECK(r_srt != NULL, "create SRT renderer failed");
    const char *srt_bom =
        "\xEF\xBB\xBF"
        "1\r\n"
        "00:00:01,000 --> 00:00:03,000\r\n"
        "<i>\xE4\xBD\xA0\xE5\xA5\xBD\xE4\xB8\x96\xE7\x95\x8C</i> &amp; \xE6\x97\xA5\xE6\x9C\xAC\xE8\xAA\x9E\r\n\r\n"
        "2\r\n"
        "00:00:04,000 --> 00:00:06,000\r\n"
        "<i>\xE5\xA4\xA9\xE5\x9C\xB0\xE7\x8E\x84\xE9\xBB\x84</i> &amp; \xED\x95\x9C\xEA\xB5\xAD\xEC\x96\xB4\r\n\r\n";
    enchron_ass_load_external_script(r_srt, "srt", (const uint8_t *)srt_bom, strlen(srt_bom));
    EnchronAssFrameInfo info1, info2;
    CHECK(enchron_ass_render_frame(r_srt, 1500, buf, cap, &info1) == 1 && info1.content_width > 20, "SRT CJK cue 1 must render");
    uint64_t srt_hash_1 = fnv1a_rgba_hash(buf, cap);
    CHECK(enchron_ass_render_frame(r_srt, 4500, buf, cap, &info2) == 1 && info2.content_width > 20, "SRT CJK cue 2 must render");
    uint64_t srt_hash_2 = fnv1a_rgba_hash(buf, cap);
    CHECK(srt_hash_1 != srt_hash_2, "SRT distinct equal-length CJK strings must not render identical tofu glyphs");
    enchron_ass_destroy(r_srt);

    EnchronAssRenderer *r_vtt = enchron_ass_create(W, H, NULL, 0, NULL);
    CHECK(r_vtt != NULL, "create VTT renderer failed");
    const char *vtt_script =
        "\xEF\xBB\xBF"
        "WEBVTT\n\n"
        "NOTE\n"
        "00:00.100 --> 00:00.900\n"
        "Should not render\n\n"
        "STYLE\n"
        "::cue { color: white; }\n\n"
        "00:01.000 --> 00:03.000\n"
        "<c.zh>\xE4\xBD\xA0\xE5\xA5\xBD\xE4\xB8\x96\xE7\x95\x8C</c>\n\n"
        "00:04.000 --> 00:06.000\n"
        "<v speaker>\xE5\xA4\xA9\xE5\x9C\xB0\xE7\x8E\x84\xE9\xBB\x84</v>\n\n";
    enchron_ass_load_external_script(r_vtt, "vtt", (const uint8_t *)vtt_script, strlen(vtt_script));
    EnchronAssFrameInfo v0, v1, v2;
    CHECK(enchron_ass_render_frame(r_vtt, 500, buf, cap, &v0) == 0 && v0.has_frame == 0, "WebVTT NOTE block must be skipped");
    CHECK(enchron_ass_render_frame(r_vtt, 1500, buf, cap, &v1) == 1 && v1.content_width > 20, "WebVTT CJK cue 1 must render");
    uint64_t vtt_hash_1 = fnv1a_rgba_hash(buf, cap);
    CHECK(enchron_ass_render_frame(r_vtt, 4500, buf, cap, &v2) == 1 && v2.content_width > 20, "WebVTT CJK cue 2 must render");
    uint64_t vtt_hash_2 = fnv1a_rgba_hash(buf, cap);
    CHECK(vtt_hash_1 != vtt_hash_2, "WebVTT distinct equal-length CJK strings must not render identical tofu glyphs");
    enchron_ass_destroy(r_vtt);

    EnchronAssRenderer *r_ass = enchron_ass_create(W, H, NULL, 0, NULL);
    CHECK(r_ass != NULL, "create ASS renderer failed");
    const char *ass_script =
        "\xEF\xBB\xBF"
        "[Script Info]\n"
        "ScriptType: v4.00+\n"
        "PlayResX: 640\n"
        "PlayResY: 360\n"
        "[V4+ Styles]\n"
        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
        "Style: Default,Microsoft YaHei,36,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,0,2,20,20,20,1\n"
        "[Events]\n"
        "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
        "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,\xE4\xBD\xA0\xE5\xA5\xBD\xE4\xB8\x96\xE7\x95\x8C\n"
        "Dialogue: 0,0:00:04.00,0:00:06.00,Default,,0,0,0,,\xE5\xA4\xA9\xE5\x9C\xB0\xE7\x8E\x84\xE9\xBB\x84\n";
    enchron_ass_load_external_script(r_ass, "ass", (const uint8_t *)ass_script, strlen(ass_script));
    EnchronAssFrameInfo a1, a2;
    CHECK(enchron_ass_render_frame(r_ass, 1500, buf, cap, &a1) == 1 && a1.content_width > 20, "ASS CJK cue 1 with missing font fallback must render");
    uint64_t ass_hash_1 = fnv1a_rgba_hash(buf, cap);
    CHECK(enchron_ass_render_frame(r_ass, 4500, buf, cap, &a2) == 1 && a2.content_width > 20, "ASS CJK cue 2 with missing font fallback must render");
    uint64_t ass_hash_2 = fnv1a_rgba_hash(buf, cap);
    CHECK(ass_hash_1 != ass_hash_2, "ASS distinct CJK strings must produce distinct non-tofu glyph bitmaps");
    enchron_ass_destroy(r_ass);

    EnchronAssRenderer *r_ssa = enchron_ass_create(W, H, NULL, 0, NULL);
    CHECK(r_ssa != NULL, "create SSA renderer failed");
    const char *ssa_script =
        "[Script Info]\n"
        "ScriptType: v4.00\n"
        "PlayResX: 640\n"
        "PlayResY: 360\n"
        "[V4 Styles]\n"
        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, TertiaryColour, BackColour, Bold, Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, AlphaLevel, Encoding\n"
        "Style: Default,SimHei,36,16777215,65535,65535,0,0,0,1,2,0,2,20,20,20,0,1\n"
        "[Events]\n"
        "Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
        "Dialogue: Marked=0,0:00:01.00,0:00:03.00,Default,,0,0,0,,\xE7\xB9\x81\xE9\xAB\x94\xE4\xB8\xAD\xE6\x96\x87\n"
        "Dialogue: Marked=0,0:00:04.00,0:00:06.00,Default,,0,0,0,,\xE6\x97\xA5\xE6\x9C\xAC\xE8\xAA\x9E\xE5\xAD\x97\n";
    enchron_ass_load_external_script(r_ssa, "ssa", (const uint8_t *)ssa_script, strlen(ssa_script));
    EnchronAssFrameInfo s1, s2;
    CHECK(enchron_ass_render_frame(r_ssa, 1500, buf, cap, &s1) == 1 && s1.content_width > 20, "SSA CJK cue 1 must render");
    uint64_t ssa_hash_1 = fnv1a_rgba_hash(buf, cap);
    CHECK(enchron_ass_render_frame(r_ssa, 4500, buf, cap, &s2) == 1 && s2.content_width > 20, "SSA CJK cue 2 must render");
    uint64_t ssa_hash_2 = fnv1a_rgba_hash(buf, cap);
    CHECK(ssa_hash_1 != ssa_hash_2, "SSA distinct CJK strings must produce distinct non-tofu glyph bitmaps");
    enchron_ass_destroy(r_ssa);

    const char *emb_hdr =
        "[Script Info]\n"
        "ScriptType: v4.00+\n"
        "PlayResX: 640\n"
        "PlayResY: 360\n"
        "[V4+ Styles]\n"
        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
        "Style: Default,SimSun,36,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,0,2,20,20,20,1\n"
        "[Events]\n"
        "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n";
    EnchronAssRenderer *r_emb = enchron_ass_create(W, H, (const uint8_t *)emb_hdr, strlen(emb_hdr), NULL);
    CHECK(r_emb != NULL, "create embedded ASS renderer failed");
    const char *chunk1 = "1,0,Default,,0,0,0,,\xE4\xBD\xA0\xE5\xA5\xBD\xE4\xB8\x96\xE7\x95\x8C";
    const char *chunk2 = "2,0,Default,,0,0,0,,\xE5\xA4\xA9\xE5\x9C\xB0\xE7\x8E\x84\xE9\xBB\x84";
    enchron_ass_ingest_packet(r_emb, (const uint8_t *)chunk1, strlen(chunk1), 1000000LL, 2000000LL, false);
    enchron_ass_ingest_packet(r_emb, (const uint8_t *)chunk2, strlen(chunk2), 4000000LL, 2000000LL, false);
    EnchronAssFrameInfo e1, e2;
    CHECK(enchron_ass_render_frame(r_emb, 1500, buf, cap, &e1) == 1 && e1.content_width > 20, "embedded ASS chunk 1 must render");
    uint64_t emb_hash_1 = fnv1a_rgba_hash(buf, cap);
    CHECK(enchron_ass_render_frame(r_emb, 4500, buf, cap, &e2) == 1 && e2.content_width > 20, "embedded ASS chunk 2 must render");
    uint64_t emb_hash_2 = fnv1a_rgba_hash(buf, cap);
    CHECK(emb_hash_1 != emb_hash_2, "embedded ASS distinct CJK chunks must produce distinct non-tofu glyph bitmaps");

    EnchronAssRenderer *r_plain = enchron_ass_create(W, H, NULL, 0, NULL);
    CHECK(r_plain != NULL, "create plain packet renderer failed");
    const char *dup_pkt = "\xE4\xBD\xA0\xE5\xA5\xBD\xE4\xB8\x96\xE7\x95\x8C";
    enchron_ass_ingest_packet(r_plain, (const uint8_t *)dup_pkt, strlen(dup_pkt), 1000000LL, 2000000LL, true);
    EnchronAssFrameInfo p_once, p_twice;
    CHECK(enchron_ass_render_frame(r_plain, 1500, buf, cap, &p_once) == 1, "single plain cue must render");
    uint64_t plain_once_hash = fnv1a_rgba_hash(buf, cap);
    enchron_ass_ingest_packet(r_plain, (const uint8_t *)dup_pkt, strlen(dup_pkt), 1000000LL, 2000000LL, true);
    CHECK(enchron_ass_render_frame(r_plain, 1500, buf, cap, &p_twice) == 1, "duplicate plain cue must render");
    uint64_t plain_twice_hash = fnv1a_rgba_hash(buf, cap);
    CHECK(plain_once_hash == plain_twice_hash && p_once.content_height == p_twice.content_height, "duplicate plain-text subtitle packets must be deduplicated");
    enchron_ass_flush_events(r_plain);

    const char *wide_pkt = "AAAAAAAAAAAAAAAAAAAA Wide Track One Subtitle AAAAAAAAAAAAAAAAAAAA";
    enchron_ass_ingest_packet(r_plain, (const uint8_t *)wide_pkt, strlen(wide_pkt), 1000000LL, 2000000LL, true);
    EnchronAssFrameInfo p_wide;
    CHECK(enchron_ass_render_frame(r_plain, 1500, buf, cap, &p_wide) == 1, "wide plain cue must render");
    enchron_ass_destroy(r_plain);

    EnchronAssRenderer *r_switched = enchron_ass_create(W, H, NULL, 0, NULL);
    CHECK(r_switched != NULL, "create switched track renderer failed");
    const char *narrow_pkt = "\xE5\xAD\x97";
    enchron_ass_ingest_packet(r_switched, (const uint8_t *)narrow_pkt, strlen(narrow_pkt), 1000000LL, 2000000LL, true);
    EnchronAssFrameInfo p_narrow;
    CHECK(enchron_ass_render_frame(r_switched, 1500, buf, cap, &p_narrow) == 1, "narrow switched cue must render");
    CHECK(p_narrow.content_width < p_wide.content_width, "narrow cue must be narrower than previous track cue");
    size_t leaked = count_opaque_pixels_outside(
        buf,
        W,
        H,
        p_narrow.content_x,
        p_narrow.content_y,
        p_narrow.content_x + p_narrow.content_width,
        p_narrow.content_y + p_narrow.content_height
    );
    CHECK(leaked == 0, "switching subtitle renderer on reused rgba buffer must leave zero ghost pixels");

    enchron_ass_destroy(r_switched);
    enchron_ass_destroy(r_emb);
    free(buf);
}

static void test_bitmap_subtitle_pgs_decoder_lifecycle(void) {
    EnchronBitmapDecoder *pgs = enchron_bitmap_sub_create((int)AV_CODEC_ID_HDMV_PGS_SUBTITLE, NULL, 0, 1280, 720);
    CHECK(pgs != NULL, "failed to create PGS bitmap subtitle decoder");
    EnchronBitmapDecoder *dvd = enchron_bitmap_sub_create((int)AV_CODEC_ID_DVD_SUBTITLE, NULL, 0, 1280, 720);
    CHECK(dvd != NULL, "failed to create DVD VobSub bitmap subtitle decoder");
    EnchronBitmapDecoder *dvb = enchron_bitmap_sub_create((int)AV_CODEC_ID_DVB_SUBTITLE, NULL, 0, 1280, 720);
    CHECK(dvb != NULL, "failed to create DVB bitmap subtitle decoder");

    uint8_t pgs_display_set[] = {
        0x16, 0x00, 0x13,
        0x07, 0x80, 0x04, 0x38, 0x10, 0x00, 0x01, 0x80, 0x00, 0x00, 0x01,
        0x00, 0x00, 0x00, 0x00, 0x03, 0x20, 0x03, 0x84,
        0x17, 0x00, 0x0A,
        0x01, 0x00, 0x03, 0x20, 0x03, 0x84, 0x00, 0xA0, 0x00, 0x28,
        0x14, 0x00, 0x07,
        0x00, 0x00, 0x01, 0xEB, 0x80, 0x80, 0xFF,
        0x15, 0x00, 0x23,
        0x00, 0x00, 0x00, 0xC0, 0x00, 0x00, 0x1C, 0x00, 0xA0, 0x00, 0x04,
        0x00, 0xC0, 0xA0, 0x01, 0x00, 0x00,
        0x00, 0xC0, 0xA0, 0x01, 0x00, 0x00,
        0x00, 0xC0, 0xA0, 0x01, 0x00, 0x00,
        0x00, 0xC0, 0xA0, 0x01, 0x00, 0x00,
        0x80, 0x00, 0x00
    };
    size_t cap = 1280U * 720U * 4U;
    uint8_t *rgba = (uint8_t *)calloc(1, cap);
    CHECK(rgba != NULL, "alloc bitmap rgba failed");

    EnchronBitmapFrameInfo binfo;
    int rc = enchron_bitmap_sub_decode(pgs, pgs_display_set, sizeof(pgs_display_set), 2000000LL, 0, rgba, cap, &binfo);
    CHECK(rc == 1 && binfo.event_code == 1, "1080p PGS display set must decode as visible frame on 720p canvas");
    CHECK(binfo.content_width > 50 && binfo.content_height > 0, "scaled PGS bitmap must have visible content");
    CHECK(binfo.content_y >= 580 && binfo.content_y + binfo.content_height <= 720, "1080p PGS y=900 must scale proportionally onto 720p canvas without clipping");
    CHECK(binfo.start_ms == 2000 && binfo.end_ms >= binfo.start_ms, "PGS timestamps must not overflow");

    uint8_t pgs_clear_set[] = {
        0x16, 0x00, 0x0B,
        0x07, 0x80, 0x04, 0x38, 0x10, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00,
        0x80, 0x00, 0x00
    };
    EnchronBitmapFrameInfo cinfo;
    int crc = enchron_bitmap_sub_decode(pgs, pgs_clear_set, sizeof(pgs_clear_set), 5000000LL, 0, rgba, cap, &cinfo);
    CHECK(crc == 2 && cinfo.event_code == 2, "PGS clear display set must emit clear event_code=2");

    free(rgba);
    enchron_bitmap_sub_destroy(dvb);
    enchron_bitmap_sub_destroy(dvd);
    enchron_bitmap_sub_destroy(pgs);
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
    CHECK(strstr(probe, "\"sarNum\":") != NULL && strstr(probe, "\"sarDen\":") != NULL, "probe json missing sarNum/sarDen fields");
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

static const char *resolve_concat_120s_mp4(void) {
    const char *path = "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4";
    if (access(path, R_OK) == 0) {
        return path;
    }
    return resolve_sample_mp4();
}

typedef struct Mp4Buf {
    uint8_t *data;
    size_t len;
    size_t cap;
} Mp4Buf;

static void mp4_reserve(Mp4Buf *b, size_t extra) {
    if (b->len + extra <= b->cap) return;
    size_t ncap = b->cap ? b->cap * 2 : 1024;
    while (ncap < b->len + extra) ncap *= 2;
    b->data = (uint8_t *)realloc(b->data, ncap);
    b->cap = ncap;
}

static void mp4_put_bytes(Mp4Buf *b, const void *src, size_t n) {
    mp4_reserve(b, n);
    memcpy(b->data + b->len, src, n);
    b->len += n;
}

static void mp4_put_zeros(Mp4Buf *b, size_t n) {
    mp4_reserve(b, n);
    memset(b->data + b->len, 0, n);
    b->len += n;
}

static void mp4_put_u16(Mp4Buf *b, uint16_t v) {
    uint8_t tmp[2] = { (uint8_t)(v >> 8), (uint8_t)(v & 0xFF) };
    mp4_put_bytes(b, tmp, 2);
}

static void mp4_put_u32(Mp4Buf *b, uint32_t v) {
    uint8_t tmp[4] = {
        (uint8_t)(v >> 24),
        (uint8_t)((v >> 16) & 0xFF),
        (uint8_t)((v >> 8) & 0xFF),
        (uint8_t)(v & 0xFF)
    };
    mp4_put_bytes(b, tmp, 4);
}

static void mp4_put_tag(Mp4Buf *b, const char tag[4]) {
    mp4_put_bytes(b, tag, 4);
}

static size_t mp4_begin_box(Mp4Buf *b, const char tag[4]) {
    size_t pos = b->len;
    mp4_put_u32(b, 0);
    mp4_put_tag(b, tag);
    return pos;
}

static void mp4_end_box(Mp4Buf *b, size_t pos) {
    uint32_t sz = (uint32_t)(b->len - pos);
    b->data[pos + 0] = (uint8_t)(sz >> 24);
    b->data[pos + 1] = (uint8_t)((sz >> 16) & 0xFF);
    b->data[pos + 2] = (uint8_t)((sz >> 8) & 0xFF);
    b->data[pos + 3] = (uint8_t)(sz & 0xFF);
}

static void append_synthetic_video_trak(
    Mp4Buf *b,
    uint32_t track_id,
    uint32_t tkhd_flags,
    const uint32_t offsets[6],
    const uint32_t *sync_samples,
    uint32_t sync_count
) {
    size_t vtrak = mp4_begin_box(b, "trak");
    size_t vtkhd = mp4_begin_box(b, "tkhd");
    mp4_put_u32(b, tkhd_flags);
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 0);
    mp4_put_u32(b, track_id);
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 6000);
    mp4_put_zeros(b, 8);
    mp4_put_u16(b, 0);
    mp4_put_u16(b, 0);
    mp4_put_u16(b, 0);
    mp4_put_u16(b, 0);
    mp4_put_u32(b, 0x00010000);
    mp4_put_zeros(b, 12);
    mp4_put_u32(b, 0x00010000);
    mp4_put_zeros(b, 12);
    mp4_put_u32(b, 0x40000000);
    mp4_put_u32(b, 320U << 16);
    mp4_put_u32(b, 180U << 16);
    mp4_end_box(b, vtkhd);

    size_t vmdia = mp4_begin_box(b, "mdia");
    size_t vmdhd = mp4_begin_box(b, "mdhd");
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 15360);
    mp4_put_u32(b, 6 * 15360);
    mp4_put_u16(b, 0x55C4);
    mp4_put_u16(b, 0);
    mp4_end_box(b, vmdhd);

    size_t vhdlr = mp4_begin_box(b, "hdlr");
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 0);
    mp4_put_tag(b, "vide");
    mp4_put_zeros(b, 12);
    mp4_put_bytes(b, "Video", 6);
    mp4_end_box(b, vhdlr);

    size_t vminf = mp4_begin_box(b, "minf");
    size_t vvmhd = mp4_begin_box(b, "vmhd");
    mp4_put_u32(b, 1);
    mp4_put_zeros(b, 8);
    mp4_end_box(b, vvmhd);

    size_t vdinf = mp4_begin_box(b, "dinf");
    size_t vdref = mp4_begin_box(b, "dref");
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 1);
    size_t vurl = mp4_begin_box(b, "url ");
    mp4_put_u32(b, 1);
    mp4_end_box(b, vurl);
    mp4_end_box(b, vdref);
    mp4_end_box(b, vdinf);

    size_t vstbl = mp4_begin_box(b, "stbl");
    size_t vstsd = mp4_begin_box(b, "stsd");
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 1);
    size_t vavc1 = mp4_begin_box(b, "avc1");
    mp4_put_zeros(b, 6);
    mp4_put_u16(b, 1);
    mp4_put_zeros(b, 16);
    mp4_put_u16(b, 320);
    mp4_put_u16(b, 180);
    mp4_put_u32(b, 0x00480000);
    mp4_put_u32(b, 0x00480000);
    mp4_put_u32(b, 0);
    mp4_put_u16(b, 1);
    mp4_put_zeros(b, 32);
    mp4_put_u16(b, 0x0018);
    mp4_put_u16(b, 0xFFFF);
    size_t avcc = mp4_begin_box(b, "avcC");
    const uint8_t sps_nal[] = {
        0x67, 0x42, 0xC0, 0x1E, 0xD9, 0x01, 0x41, 0xFB,
        0x01, 0x10, 0x00, 0x00, 0x03, 0x00, 0x10, 0x00,
        0x00, 0x03, 0x03, 0xC0, 0xF1, 0x62, 0xE4, 0x80
    };
    const uint8_t pps_nal[] = { 0x68, 0xCB, 0x8C, 0xB2 };
    const uint8_t avcc_hdr[] = { 0x01, 0x42, 0xC0, 0x1E, 0xFF, 0xE1 };
    mp4_put_bytes(b, avcc_hdr, sizeof(avcc_hdr));
    mp4_put_u16(b, (uint16_t)sizeof(sps_nal));
    mp4_put_bytes(b, sps_nal, sizeof(sps_nal));
    uint8_t num_pps = 1;
    mp4_put_bytes(b, &num_pps, 1);
    mp4_put_u16(b, (uint16_t)sizeof(pps_nal));
    mp4_put_bytes(b, pps_nal, sizeof(pps_nal));
    mp4_end_box(b, avcc);
    mp4_end_box(b, vavc1);
    mp4_end_box(b, vstsd);

    size_t vstts = mp4_begin_box(b, "stts");
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 1);
    mp4_put_u32(b, 6);
    mp4_put_u32(b, 15360);
    mp4_end_box(b, vstts);

    size_t vstss = mp4_begin_box(b, "stss");
    mp4_put_u32(b, 0);
    mp4_put_u32(b, sync_count);
    for (uint32_t i = 0; i < sync_count; ++i) {
        mp4_put_u32(b, sync_samples[i]);
    }
    mp4_end_box(b, vstss);

    size_t vstsc = mp4_begin_box(b, "stsc");
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 1);
    mp4_put_u32(b, 1);
    mp4_put_u32(b, 1);
    mp4_put_u32(b, 1);
    mp4_end_box(b, vstsc);

    size_t vstsz = mp4_begin_box(b, "stsz");
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 10);
    mp4_put_u32(b, 6);
    mp4_end_box(b, vstsz);

    size_t vstco = mp4_begin_box(b, "stco");
    mp4_put_u32(b, 0);
    mp4_put_u32(b, 6);
    for (int i = 0; i < 6; ++i) mp4_put_u32(b, offsets[i]);
    mp4_end_box(b, vstco);
    mp4_end_box(b, vstbl);
    mp4_end_box(b, vminf);
    mp4_end_box(b, vmdia);
    mp4_end_box(b, vtrak);
}

static uint8_t *build_synthetic_mp4_alloc(bool include_video, int64_t *out_size) {
    Mp4Buf b = { NULL, 0, 0 };
    size_t ftyp = mp4_begin_box(&b, "ftyp");
    mp4_put_tag(&b, "isom");
    mp4_put_u32(&b, 0x200);
    mp4_put_tag(&b, "isom");
    mp4_put_tag(&b, "avc1");
    mp4_end_box(&b, ftyp);

    uint32_t audio_offsets[6];
    uint32_t video_offsets[6];
    size_t mdat = mp4_begin_box(&b, "mdat");
    for (int i = 0; i < 6; ++i) {
        audio_offsets[i] = (uint32_t)b.len;
        for (int k = 0; k < 16; ++k) {
            uint8_t pcm_byte = (uint8_t)((i * 17 + k) & 0x7F);
            mp4_put_bytes(&b, &pcm_byte, 1);
        }
        if (include_video) {
            video_offsets[i] = (uint32_t)b.len;
            const uint8_t idr_slice[] = { 0x65, 0x88, 0x84, 0x00, 0x10, 0xFF };
            const uint8_t non_idr_slice[] = { 0x41, 0x9A, 0x24, 0x6C, 0x40, 0xFF };
            const uint8_t *slice = (i % 2 == 0) ? idr_slice : non_idr_slice;
            mp4_put_u32(&b, (uint32_t)sizeof(idr_slice));
            mp4_put_bytes(&b, slice, sizeof(idr_slice));
        }
    }
    mp4_end_box(&b, mdat);

    size_t moov = mp4_begin_box(&b, "moov");
    size_t mvhd = mp4_begin_box(&b, "mvhd");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 1000);
    mp4_put_u32(&b, 6000);
    mp4_put_u32(&b, 0x00010000);
    mp4_put_u16(&b, 0x0100);
    mp4_put_zeros(&b, 10);
    mp4_put_u32(&b, 0x00010000);
    mp4_put_zeros(&b, 12);
    mp4_put_u32(&b, 0x00010000);
    mp4_put_zeros(&b, 12);
    mp4_put_u32(&b, 0x40000000);
    mp4_put_zeros(&b, 24);
    mp4_put_u32(&b, include_video ? 4 : 2);
    mp4_end_box(&b, mvhd);

    size_t atrak = mp4_begin_box(&b, "trak");
    size_t atkhd = mp4_begin_box(&b, "tkhd");
    mp4_put_u32(&b, 0x00000003);
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 1);
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 6000);
    mp4_put_zeros(&b, 8);
    mp4_put_u16(&b, 0);
    mp4_put_u16(&b, 0);
    mp4_put_u16(&b, 0x0100);
    mp4_put_u16(&b, 0);
    mp4_put_u32(&b, 0x00010000);
    mp4_put_zeros(&b, 12);
    mp4_put_u32(&b, 0x00010000);
    mp4_put_zeros(&b, 12);
    mp4_put_u32(&b, 0x40000000);
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 0);
    mp4_end_box(&b, atkhd);

    size_t amdia = mp4_begin_box(&b, "mdia");
    size_t amdhd = mp4_begin_box(&b, "mdhd");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 48000);
    mp4_put_u32(&b, 6 * 48000);
    mp4_put_u16(&b, 0x55C4);
    mp4_put_u16(&b, 0);
    mp4_end_box(&b, amdhd);

    size_t ahdlr = mp4_begin_box(&b, "hdlr");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 0);
    mp4_put_tag(&b, "soun");
    mp4_put_zeros(&b, 12);
    mp4_put_bytes(&b, "Sound", 6);
    mp4_end_box(&b, ahdlr);

    size_t aminf = mp4_begin_box(&b, "minf");
    size_t asmhd = mp4_begin_box(&b, "smhd");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 0);
    mp4_end_box(&b, asmhd);

    size_t adinf = mp4_begin_box(&b, "dinf");
    size_t adref = mp4_begin_box(&b, "dref");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 1);
    size_t aurl = mp4_begin_box(&b, "url ");
    mp4_put_u32(&b, 1);
    mp4_end_box(&b, aurl);
    mp4_end_box(&b, adref);
    mp4_end_box(&b, adinf);

    size_t astbl = mp4_begin_box(&b, "stbl");
    size_t astsd = mp4_begin_box(&b, "stsd");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 1);
    size_t asowt = mp4_begin_box(&b, "sowt");
    mp4_put_zeros(&b, 6);
    mp4_put_u16(&b, 1);
    mp4_put_zeros(&b, 8);
    mp4_put_u16(&b, 2);
    mp4_put_u16(&b, 16);
    mp4_put_u16(&b, 0);
    mp4_put_u16(&b, 0);
    mp4_put_u32(&b, 48000U << 16);
    mp4_end_box(&b, asowt);
    mp4_end_box(&b, astsd);

    size_t astts = mp4_begin_box(&b, "stts");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 1);
    mp4_put_u32(&b, 6);
    mp4_put_u32(&b, 48000);
    mp4_end_box(&b, astts);

    size_t astsc = mp4_begin_box(&b, "stsc");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 1);
    mp4_put_u32(&b, 1);
    mp4_put_u32(&b, 1);
    mp4_put_u32(&b, 1);
    mp4_end_box(&b, astsc);

    size_t astsz = mp4_begin_box(&b, "stsz");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 16);
    mp4_put_u32(&b, 6);
    mp4_end_box(&b, astsz);

    size_t astco = mp4_begin_box(&b, "stco");
    mp4_put_u32(&b, 0);
    mp4_put_u32(&b, 6);
    for (int i = 0; i < 6; ++i) mp4_put_u32(&b, audio_offsets[i]);
    mp4_end_box(&b, astco);
    mp4_end_box(&b, astbl);
    mp4_end_box(&b, aminf);
    mp4_end_box(&b, amdia);
    mp4_end_box(&b, atrak);

    if (include_video) {
        const uint32_t secondary_sync[] = { 1 };
        const uint32_t main_sync[] = { 1, 3, 5 };
        append_synthetic_video_trak(&b, 2, 0x00000003, video_offsets, secondary_sync, 1);
        append_synthetic_video_trak(&b, 3, 0x00000000, video_offsets, main_sync, 3);
    }

    mp4_end_box(&b, moov);
    *out_size = (int64_t)b.len;
    return b.data;
}

static void test_ffmpeg_seek_targets_video_stream_keyframe_and_audio_only_fallback(void) {
    int64_t raw_size = 0;
    uint8_t *raw = build_synthetic_mp4_alloc(true, &raw_size);
    CHECK(raw != NULL && raw_size > 0, "failed to synthesize multi-track MP4");
    MemFileCtx *mc = (MemFileCtx *)calloc(1, sizeof(MemFileCtx));
    CHECK(mc != NULL, "alloc MemFileCtx failed");
    mc->data = raw;
    mc->size = raw_size;
    EnchronByteSourceVTable vt = {
        .ctx = mc,
        .read_at = mem_read_at,
        .is_cancelled = mem_is_cancelled,
        .destroy = mem_destroy
    };
    EnchronDemuxSession *s = enchron_demux_open_custom(vt, raw_size);
    CHECK(s != NULL, "open synthetic multi-track MP4 failed");
    CHECK(enchron_demux_select_video_stream(s, 2), "select video stream 2 failed");

    uint8_t *pkt_buf = (uint8_t *)malloc(2 * 1024 * 1024);
    CHECK(pkt_buf != NULL, "alloc pkt_buf failed");
    int64_t vmeta[7] = {0};

    CHECK(enchron_demux_seek(s, 3500000LL, 2), "seek to 3.5s failed");
    int rc_mid = enchron_demux_read_video_packet(s, pkt_buf, 2 * 1024 * 1024, vmeta);
    CHECK(rc_mid == 0, "post-seek read at 3.5s failed");
    CHECK(vmeta[4] == 1, "seek to 3.5s must land on preceding video keyframe");
    CHECK(vmeta[1] == 2000000LL, "seek to 3.5s must seek selected video stream to 2.0s keyframe");
    CHECK(vmeta[5] == 2, "post-seek packet epoch mismatch");

    CHECK(enchron_demux_seek(s, 4000000LL, 3), "exact keyframe seek to 4.0s failed");
    int rc_exact = enchron_demux_read_video_packet(s, pkt_buf, 2 * 1024 * 1024, vmeta);
    CHECK(rc_exact == 0 && vmeta[4] == 1 && vmeta[1] == 4000000LL && vmeta[5] == 3, "exact keyframe seek to 4.0s landed on wrong GOP");
    enchron_demux_close(s);

    int64_t audio_only_size = 0;
    uint8_t *audio_only_raw = build_synthetic_mp4_alloc(false, &audio_only_size);
    CHECK(audio_only_raw != NULL && audio_only_size > 0, "failed to synthesize audio-only MP4");
    MemFileCtx *amc = (MemFileCtx *)calloc(1, sizeof(MemFileCtx));
    CHECK(amc != NULL, "alloc audio-only MemFileCtx failed");
    amc->data = audio_only_raw;
    amc->size = audio_only_size;
    EnchronByteSourceVTable avt = {
        .ctx = amc,
        .read_at = mem_read_at,
        .is_cancelled = mem_is_cancelled,
        .destroy = mem_destroy
    };
    EnchronDemuxSession *as = enchron_demux_open_custom(avt, audio_only_size);
    CHECK(as != NULL, "open synthetic audio-only MP4 failed");
    uint64_t atok = enchron_demux_select_audio_stream(as, 0, 2, -1);
    CHECK(atok > 0, "select audio-only stream 0 failed");
    CHECK(enchron_demux_seek(as, 3500000LL, 4), "audio-only seek fallback failed");
    int64_t ameta[6] = {0};
    int arc = enchron_demux_decode_audio_frame(as, pkt_buf, 2 * 1024 * 1024, ameta);
    CHECK(arc == 0 && ameta[0] > 0 && ameta[4] == 4, "audio-only post-seek decode failed");
    enchron_demux_close(as);

    const char *concat_mp4 = resolve_concat_120s_mp4();
    if (concat_mp4) {
        EnchronDemuxSession *cs = enchron_demux_open_path(concat_mp4);
        CHECK(cs != NULL, "open concat mp4 failed");
        CHECK(enchron_demux_select_video_stream(cs, 0), "select concat video stream 0 failed");
        const int64_t burst_targets_us[15] = {
            20000000LL, 60000000LL, 60042708LL, 15000000LL, 90060000LL,
            5000000LL, 45000000LL, 30020000LL, 75000000LL, 10000000LL,
            110000000LL, 25000000LL, 60000000LL, 85000000LL, 60042708LL
        };
        for (int i = 0; i < 15; ++i) {
            int64_t ep = (int64_t)(i + 10);
            int64_t target = burst_targets_us[i];
            if (strstr(concat_mp4, "30s.mp4") != NULL && target > 28000000LL) {
                target = target % 28000000LL;
            }
            CHECK(enchron_demux_seek(cs, target, ep), "concat burst seek failed");
            int crc = enchron_demux_read_video_packet(cs, pkt_buf, 2 * 1024 * 1024, vmeta);
            CHECK(crc == 0 && vmeta[0] > 4, "concat post-seek read failed");
            CHECK(vmeta[4] == 1, "concat post-seek first video packet must be a keyframe");
            CHECK(vmeta[5] == ep, "concat post-seek epoch mismatch");
            if (target == 60042708LL && strstr(concat_mp4, "120s.mp4") != NULL) {
                CHECK(vmeta[1] == 60042708LL, "concat exact keyframe seek to 60042708us must land on 60.042708s keyframe");
            }
            CHECK(vmeta[1] <= target + 250000LL, "concat post-seek keyframe landed past target");
        }
        enchron_demux_close(cs);
    }
    free(pkt_buf);
}

static void test_bluray_multi_clip_playlist_ep_map_burst_seek(void) {
    const char *root = bluray_resolve_corpus_root();
    if (!root) {
        return;
    }
    char iso_path[1024];
    snprintf(iso_path, sizeof(iso_path), "%s/Sintel-Editions/Sintel-Editions.iso", root);
    if (access(iso_path, R_OK) != 0) {
        return;
    }
    char err[256] = {0};
    PBBlurayCatalog *cat = PBBlurayCatalogOpen(iso_path, err, sizeof(err));
    CHECK(cat != NULL, "failed to open Sintel-Editions.iso catalog");
    uint32_t title_count = PBBlurayCatalogCount(cat);
    CHECK(title_count >= 1, "expected at least one Blu-ray title");
    uint32_t main_playlist = 0;
    uint64_t main_dur90k = 0;
    for (uint32_t i = 0; i < title_count; ++i) {
        PBBlurayTitleInfo ti;
        if (PBBlurayCatalogTitleAt(cat, i, &ti)) {
            if (ti.isMain || ti.duration90k > main_dur90k) {
                main_playlist = ti.playlistID;
                main_dur90k = ti.duration90k;
                if (ti.isMain) break;
            }
        }
    }
    PBBlurayCatalogClose(cat);
    CHECK(main_dur90k > 90000ULL, "expected positive Blu-ray playlist duration");

    EnchronDemuxSession *bs = enchron_demux_open_bluray_path(iso_path, main_playlist);
    CHECK(bs != NULL, "enchron_demux_open_bluray_path failed");
    char *probe = enchron_demux_probe_json_alloc(bs);
    CHECK(probe != NULL && strstr(probe, "\"startTimeUs\":0") != NULL, "Blu-ray probe startTimeUs must be normalized to 0");
    free(probe);

    int64_t dur_us = (int64_t)((main_dur90k * 1000000ULL) / 90000ULL);
    uint8_t *pkt_buf = (uint8_t *)malloc(2 * 1024 * 1024);
    CHECK(pkt_buf != NULL, "alloc Blu-ray pkt_buf failed");
    int64_t vmeta[7] = {0};
    CHECK(enchron_demux_read_video_packet(bs, pkt_buf, 2 * 1024 * 1024, vmeta) == 0, "initial Blu-ray video packet read failed");

    const double fracs[10] = { 0.15, 0.72, 0.28, 0.85, 0.10, 0.63, 0.35, 0.78, 0.22, 0.50 };
    for (int r = 0; r < 2; ++r) {
        for (int i = 0; i < 10; ++i) {
            int64_t target_us = (int64_t)((double)dur_us * fracs[i]);
            int64_t ep = (int64_t)(r * 10 + i + 2);
            CHECK(enchron_demux_seek(bs, target_us, ep), "Blu-ray ep_map seek failed");
            bool saw_keyframe = false;
            for (int k = 0; k < 48; ++k) {
                int rc = enchron_demux_read_video_packet(bs, pkt_buf, 2 * 1024 * 1024, vmeta);
                CHECK(rc == 0 && vmeta[0] > 0 && vmeta[5] == ep, "Blu-ray post-seek video packet read failed");
                if (vmeta[4] == 1) {
                    saw_keyframe = true;
                    CHECK(vmeta[1] >= 0 && vmeta[1] <= dur_us + 2000000LL, "Blu-ray post-seek normalized PTS out of playlist bounds");
                    break;
                }
            }
            CHECK(saw_keyframe, "Blu-ray post-seek stream must yield a video keyframe across clip boundaries");
        }
    }
    free(pkt_buf);
    enchron_demux_close(bs);
}

static void inspect_hevc_annexb_nalus(
    const uint8_t *buf,
    int len,
    int *base_count_out,
    int *non_base_layer_count_out,
    int *rpu_el_count_out,
    bool *saw_irap_out
) {
    int base_count = 0;
    int non_base_layer_count = 0;
    int rpu_el_count = 0;
    bool saw_irap = false;
    int pos = 0;
    while (pos + 2 < len) {
        int sc_len = 0;
        if (buf[pos] == 0 && buf[pos + 1] == 0 && buf[pos + 2] == 1) {
            sc_len = 3;
        } else if (pos + 3 < len && buf[pos] == 0 && buf[pos + 1] == 0 && buf[pos + 2] == 0 && buf[pos + 3] == 1) {
            sc_len = 4;
        } else {
            pos++;
            continue;
        }
        int hdr = pos + sc_len;
        int next = hdr;
        while (next + 2 < len) {
            if (buf[next] == 0 && buf[next + 1] == 0 &&
                (buf[next + 2] == 1 || (next + 3 < len && buf[next + 2] == 0 && buf[next + 3] == 1))) {
                break;
            }
            next++;
        }
        if (next + 2 >= len) {
            next = len;
        }
        if (next - hdr >= 2) {
            uint8_t h0 = buf[hdr];
            uint8_t h1 = buf[hdr + 1];
            int nal_type = (h0 >> 1) & 0x3F;
            int layer_id = ((h0 & 0x01) << 5) | ((h1 >> 3) & 0x1F);
            if (layer_id > 0) {
                non_base_layer_count++;
            } else if (nal_type == 62 || nal_type == 63) {
                rpu_el_count++;
            } else {
                base_count++;
                if (nal_type >= 16 && nal_type <= 21) {
                    saw_irap = true;
                }
            }
        }
        pos = next;
    }
    if (base_count_out) *base_count_out = base_count;
    if (non_base_layer_count_out) *non_base_layer_count_out = non_base_layer_count;
    if (rpu_el_count_out) *rpu_el_count_out = rpu_el_count;
    if (saw_irap_out) *saw_irap_out = saw_irap;
}

static void verify_hevc_annexb_only_base_layer(const uint8_t *buf, int len, int *nalu_count_out, bool *saw_irap_out) {
    int base_count = 0;
    int non_base_layer_count = 0;
    int rpu_el_count = 0;
    bool saw_irap = false;
    inspect_hevc_annexb_nalus(buf, len, &base_count, &non_base_layer_count, &rpu_el_count, &saw_irap);
    CHECK(non_base_layer_count == 0, "unexpected non-base HEVC nuh_layer_id > 0 after stripping");
    CHECK(rpu_el_count == 0, "unexpected Dolby Vision UNSPEC62/63 NALU after stripping");
    if (nalu_count_out) *nalu_count_out = base_count;
    if (saw_irap_out) *saw_irap_out = saw_irap;
}

static void test_hevc_strip_non_base_annexb(void) {
    const uint8_t mixed[] = {
        0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0xAA, 0xBB,
        0x00, 0x00, 0x01,       0x42, 0x01, 0xCC,
        0x00, 0x00, 0x00, 0x01, 0x44, 0x01, 0xDD,
        0x00, 0x00, 0x01,       0x4E, 0x01, 0xEE,
        0x00, 0x00, 0x00, 0x01, 0x42, 0x09, 0x11, 0x22,
        0x00, 0x00, 0x01,       0x44, 0x09, 0x33,
        0x00, 0x00, 0x00, 0x01, 0x27, 0x01, 0x44, 0x55,
        0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0x66, 0x77, 0x88,
        0x00, 0x00, 0x01,       0x26, 0x09, 0x99, 0xAA,
        0x00, 0x00, 0x00, 0x01, 0x7C, 0x01, 0xBB, 0xCC,
        0x00, 0x00, 0x01,       0x7E, 0x01, 0xDD, 0xEE
    };
    const uint8_t expected_rpu_only[] = {
        0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0xAA, 0xBB,
        0x00, 0x00, 0x01,       0x42, 0x01, 0xCC,
        0x00, 0x00, 0x00, 0x01, 0x44, 0x01, 0xDD,
        0x00, 0x00, 0x01,       0x4E, 0x01, 0xEE,
        0x00, 0x00, 0x00, 0x01, 0x42, 0x09, 0x11, 0x22,
        0x00, 0x00, 0x01,       0x44, 0x09, 0x33,
        0x00, 0x00, 0x00, 0x01, 0x27, 0x01, 0x44, 0x55,
        0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0x66, 0x77, 0x88,
        0x00, 0x00, 0x01,       0x26, 0x09, 0x99, 0xAA
    };
    const uint8_t expected_layers_only[] = {
        0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0xAA, 0xBB,
        0x00, 0x00, 0x01,       0x42, 0x01, 0xCC,
        0x00, 0x00, 0x00, 0x01, 0x44, 0x01, 0xDD,
        0x00, 0x00, 0x01,       0x4E, 0x01, 0xEE,
        0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0x66, 0x77, 0x88,
        0x00, 0x00, 0x00, 0x01, 0x7C, 0x01, 0xBB, 0xCC,
        0x00, 0x00, 0x01,       0x7E, 0x01, 0xDD, 0xEE
    };
    const uint8_t expected_both[] = {
        0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0xAA, 0xBB,
        0x00, 0x00, 0x01,       0x42, 0x01, 0xCC,
        0x00, 0x00, 0x00, 0x01, 0x44, 0x01, 0xDD,
        0x00, 0x00, 0x01,       0x4E, 0x01, 0xEE,
        0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0x66, 0x77, 0x88
    };

    uint8_t work[sizeof(mixed)];

    memcpy(work, mixed, sizeof(mixed));
    int len_none = enchron_strip_hevc_non_base_annexb(work, (int)sizeof(work), false, false);
    CHECK(len_none == (int)sizeof(mixed), "(false, false) must keep exact buffer length");
    CHECK(memcmp(work, mixed, sizeof(mixed)) == 0, "(false, false) must not modify buffer");

    memcpy(work, mixed, sizeof(mixed));
    int len_rpu = enchron_strip_hevc_non_base_annexb(work, (int)sizeof(work), true, false);
    CHECK(len_rpu == (int)sizeof(expected_rpu_only), "(true, false) stripped length mismatch");
    CHECK(memcmp(work, expected_rpu_only, sizeof(expected_rpu_only)) == 0, "(true, false) payload mismatch");

    memcpy(work, mixed, sizeof(mixed));
    int len_layers = enchron_strip_hevc_non_base_annexb(work, (int)sizeof(work), false, true);
    CHECK(len_layers == (int)sizeof(expected_layers_only), "(false, true) stripped length mismatch");
    CHECK(memcmp(work, expected_layers_only, sizeof(expected_layers_only)) == 0, "(false, true) payload mismatch");

    memcpy(work, mixed, sizeof(mixed));
    int len_both = enchron_strip_hevc_non_base_annexb(work, (int)sizeof(work), true, true);
    CHECK(len_both == (int)sizeof(expected_both), "(true, true) stripped length mismatch");
    CHECK(memcmp(work, expected_both, sizeof(expected_both)) == 0, "(true, true) payload mismatch");

    uint8_t rpu_and_el_only[] = {
        0x00, 0x00, 0x00, 0x01, 0x7C, 0x01, 0x01, 0x02,
        0x00, 0x00, 0x01,       0x7E, 0x01, 0x03, 0x04,
        0x00, 0x00, 0x00, 0x01, 0x26, 0x09, 0x05
    };
    CHECK(enchron_strip_hevc_non_base_annexb(rpu_and_el_only, (int)sizeof(rpu_and_el_only), true, true) == 0,
          "RPU/EL/layer-1-only buffer must strip to 0 bytes");

    uint8_t clean_only[] = {
        0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0x10, 0x20, 0x30
    };
    uint8_t clean_copy[sizeof(clean_only)];
    memcpy(clean_copy, clean_only, sizeof(clean_only));
    CHECK(enchron_strip_hevc_non_base_annexb(clean_copy, (int)sizeof(clean_copy), true, true) == (int)sizeof(clean_only),
          "clean base-layer buffer length must stay unchanged");
    CHECK(memcmp(clean_copy, clean_only, sizeof(clean_only)) == 0,
          "clean base-layer buffer bytes must stay unchanged");

    uint8_t non_annexb[] = { 0x12, 0x34, 0x56, 0x78 };
    CHECK(enchron_strip_hevc_non_base_annexb(non_annexb, (int)sizeof(non_annexb), true, true) == (int)sizeof(non_annexb),
          "non-Annex-B buffer must remain untouched");
}

static double parse_first_video_fps(const char *probe) {
    if (!probe) {
        return 0.0;
    }
    const char *v = strstr(probe, "\"category\":\"VIDEO\"");
    if (!v) {
        return 0.0;
    }
    const char *f = strstr(v, "\"fps\":");
    if (!f) {
        return 0.0;
    }
    return strtod(f + 6, NULL);
}

static void test_ffmpeg_dv_dav1_normalization_mvhevc_strip_and_fast_mov_open(void) {
    uint8_t *pkt_buf = (uint8_t *)malloc(4 * 1024 * 1024);
    CHECK(pkt_buf != NULL, "alloc pkt_buf failed");

    const char *dav1_path =
        "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DynamicRange/DolbyVision/Profile10/OfficialDolby/P10.0/media-video-dav1-dav1-1.mp4";
    if (access(dav1_path, R_OK) == 0) {
        EnchronDemuxSession *s = enchron_demux_open_path(dav1_path);
        CHECK(s != NULL, "failed to open DV P10.0 dav1 MP4");
        char *probe = enchron_demux_probe_json_alloc(s);
        CHECK(probe != NULL, "dav1 probe json null");
        CHECK(strstr(probe, "\"codecName\":\"av1\"") != NULL, "dav1 stream must normalize to av1");
        CHECK(strstr(probe, "\"codecTag\":\"dav1\"") != NULL, "dav1 stream must report codecTag dav1");
        CHECK(strstr(probe, "\"dolbyVisionProfile\":10") != NULL, "dav1 stream must report dolbyVisionProfile 10");
        CHECK(strstr(probe, "\"dolbyVisionLevel\":") != NULL && strstr(probe, "\"dolbyVisionLevel\":0") == NULL,
              "dav1 stream must report positive dolbyVisionLevel");
        CHECK(strstr(probe, "\"dolbyVisionRpuPresent\":true") != NULL, "dav1 stream must report dolbyVisionRpuPresent true");
        CHECK(strstr(probe, "\"dolbyVisionBlPresent\":true") != NULL, "dav1 stream must report dolbyVisionBlPresent true");
        CHECK(strstr(probe, "\"colorPrimaries\":\"bt2020\"") != NULL, "dav1 stream must preserve bt2020 primaries");
        CHECK(strstr(probe, "\"colorTransfer\":\"smpte2084\"") != NULL, "dav1 stream must preserve smpte2084 transfer");
        CHECK(fabs(parse_first_video_fps(probe) - 25.0) < 0.1, "dav1 stream must preserve 25 fps");
        free(probe);
        CHECK(enchron_demux_select_video_stream(s, 0), "select dav1 video stream failed");
        int64_t vmeta[7] = {0};
        int rc = enchron_demux_read_video_packet(s, pkt_buf, 4 * 1024 * 1024, vmeta);
        CHECK(rc == 0 && vmeta[0] > 0, "dav1 first video packet read failed");
        enchron_demux_close(s);
    }

    const char *mvhevc_path =
        "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DynamicRange/DolbyVision/Profile20/Apple-Streaming-Examples/3D-example.mp4";
    if (access(mvhevc_path, R_OK) == 0) {
        EnchronDemuxSession *s = enchron_demux_open_path(mvhevc_path);
        CHECK(s != NULL, "failed to open DV P20 MV-HEVC 3D-example.mp4");
        char *probe = enchron_demux_probe_json_alloc(s);
        CHECK(probe != NULL, "3D-example probe json null");
        CHECK(strstr(probe, "\"codecName\":\"hevc\"") != NULL, "3D-example must report hevc video");
        CHECK(strstr(probe, "\"codecTag\":\"dvh1\"") != NULL, "3D-example must report codecTag dvh1");
        CHECK(strstr(probe, "\"bitsPerSample\":10") != NULL, "3D-example must preserve 10-bit depth");
        CHECK(strstr(probe, "\"colorPrimaries\":\"bt2020\"") != NULL, "3D-example must preserve bt2020 primaries");
        CHECK(strstr(probe, "\"colorTransfer\":\"smpte2084\"") != NULL, "3D-example must preserve smpte2084 transfer");
        CHECK(strstr(probe, "\"colorMatrix\":\"ipt-c2\"") != NULL, "3D-example must preserve ipt-c2 matrix");
        CHECK(fabs(parse_first_video_fps(probe) - 24.0) < 0.1, "3D-example must preserve 24 fps");
        free(probe);

        CHECK(enchron_demux_select_video_stream(s, 0), "select 3D-example video stream 0 failed");
        int csd_unstripped_size = 0;
        uint8_t *csd_unstripped = enchron_demux_copy_video_annexb_csd_alloc(s, &csd_unstripped_size);
        CHECK(csd_unstripped != NULL && csd_unstripped_size > 4, "3D-example unstripped Annex-B CSD missing");
        int csd_base = 0;
        int csd_non_base = 0;
        int csd_rpu = 0;
        inspect_hevc_annexb_nalus(csd_unstripped, csd_unstripped_size, &csd_base, &csd_non_base, &csd_rpu, NULL);
        CHECK(csd_base >= 3, "3D-example default CSD must keep base VPS/SPS/PPS");
        free(csd_unstripped);

        int default_non_base_total = 0;
        int default_rpu_total = 0;
        for (int f = 0; f < 5; ++f) {
            int64_t vmeta[7] = {0};
            int rc = enchron_demux_read_video_packet(s, pkt_buf, 4 * 1024 * 1024, vmeta);
            CHECK(rc == 0 && vmeta[0] > 4, "3D-example default video packet read failed");
            int base_cnt = 0;
            int non_base_cnt = 0;
            int rpu_cnt = 0;
            inspect_hevc_annexb_nalus(pkt_buf, (int)vmeta[0], &base_cnt, &non_base_cnt, &rpu_cnt, NULL);
            CHECK(base_cnt > 0, "3D-example default packet must contain base NALUs");
            default_non_base_total += non_base_cnt;
            default_rpu_total += rpu_cnt;
        }
        CHECK(default_non_base_total > 0, "3D-example default mode must preserve nuh_layer_id > 0 NALUs");
        CHECK(default_rpu_total > 0, "3D-example default mode must preserve Dolby Vision NAL 62/63");

        enchron_demux_set_hevc_strip_mode(s, true, true);
        int csd_size = 0;
        uint8_t *csd = enchron_demux_copy_video_annexb_csd_alloc(s, &csd_size);
        CHECK(csd != NULL && csd_size > 4, "3D-example stripped Annex-B CSD missing");
        CHECK(csd_size <= csd_unstripped_size, "3D-example stripped CSD must not exceed unstripped CSD");
        int csd_nalus = 0;
        verify_hevc_annexb_only_base_layer(csd, csd_size, &csd_nalus, NULL);
        CHECK(csd_nalus >= 3, "3D-example stripped CSD must keep base VPS/SPS/PPS");
        free(csd);

        CHECK(enchron_demux_seek(s, 0, 2), "3D-example seek back to 0 failed");
        for (int f = 0; f < 5; ++f) {
            int64_t vmeta[7] = {0};
            int rc = enchron_demux_read_video_packet(s, pkt_buf, 4 * 1024 * 1024, vmeta);
            CHECK(rc == 0 && vmeta[0] > 4, "3D-example stripped video packet read failed");
            int nalu_count = 0;
            bool saw_irap = false;
            verify_hevc_annexb_only_base_layer(pkt_buf, (int)vmeta[0], &nalu_count, &saw_irap);
            CHECK(nalu_count > 0, "3D-example stripped packet must contain base-layer NALUs");
            if (f == 0) {
                CHECK(saw_irap, "3D-example frame 0 must preserve base-layer IRAP NALU");
            }
        }
        enchron_demux_close(s);
    }

    const char *cm4_p5_path =
        "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DynamicRange/DolbyVision/Dolby Vision Profile 5_8.1 Test/CM4_L3L8_Test_with_CM29_fallback_IPT_P5.mp4";
    if (access(cm4_p5_path, R_OK) == 0) {
        EnchronDemuxSession *s = enchron_demux_open_path(cm4_p5_path);
        CHECK(s != NULL, "failed to open CM4_L3L8_Test_with_CM29_fallback_IPT_P5.mp4");
        char *probe = enchron_demux_probe_json_alloc(s);
        CHECK(probe != NULL, "CM4 P5 probe json null");
        CHECK(strstr(probe, "\"codecTag\":\"dvh1\"") != NULL, "CM4 P5 must report codecTag dvh1");
        CHECK(strstr(probe, "\"dolbyVisionProfile\":5") != NULL, "CM4 P5 must report dolbyVisionProfile 5");
        CHECK(strstr(probe, "\"dolbyVisionLevel\":9") != NULL, "CM4 P5 must report dolbyVisionLevel 9");
        CHECK(strstr(probe, "\"dolbyVisionRpuPresent\":true") != NULL, "CM4 P5 must report dolbyVisionRpuPresent true");
        CHECK(strstr(probe, "\"dolbyVisionBlPresent\":true") != NULL, "CM4 P5 must report dolbyVisionBlPresent true");
        free(probe);

        CHECK(enchron_demux_select_video_stream(s, 0), "select CM4 P5 video stream 0 failed");
        int default_rpu_total = 0;
        for (int f = 0; f < 5; ++f) {
            int64_t vmeta[7] = {0};
            int rc = enchron_demux_read_video_packet(s, pkt_buf, 4 * 1024 * 1024, vmeta);
            CHECK(rc == 0 && vmeta[0] > 4, "CM4 P5 default packet read failed");
            int base_cnt = 0;
            int non_base_cnt = 0;
            int rpu_cnt = 0;
            inspect_hevc_annexb_nalus(pkt_buf, (int)vmeta[0], &base_cnt, &non_base_cnt, &rpu_cnt, NULL);
            CHECK(base_cnt > 0, "CM4 P5 default packet must contain base NALUs");
            default_rpu_total += rpu_cnt;
        }
        CHECK(default_rpu_total > 0, "CM4 P5 default mode must preserve Dolby Vision NAL 62");

        enchron_demux_set_hevc_strip_mode(s, true, true);
        CHECK(enchron_demux_seek(s, 0, 2), "CM4 P5 seek back to 0 failed");
        for (int f = 0; f < 5; ++f) {
            int64_t vmeta[7] = {0};
            int rc = enchron_demux_read_video_packet(s, pkt_buf, 4 * 1024 * 1024, vmeta);
            CHECK(rc == 0 && vmeta[0] > 4, "CM4 P5 stripped packet read failed");
            int nalu_count = 0;
            verify_hevc_annexb_only_base_layer(pkt_buf, (int)vmeta[0], &nalu_count, NULL);
            CHECK(nalu_count > 0, "CM4 P5 stripped packet must keep base NALUs");
        }
        enchron_demux_close(s);
    }

    const char *hdr10_path =
        "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DynamicRange/HDR10/HDR10.MP4";
    if (access(hdr10_path, R_OK) == 0) {
        EnchronDemuxSession *s = enchron_demux_open_path(hdr10_path);
        CHECK(s != NULL, "failed to open HDR10.MP4");
        char *probe = enchron_demux_probe_json_alloc(s);
        CHECK(probe != NULL, "HDR10 probe json null");
        CHECK(strstr(probe, "\"bitsPerSample\":10") != NULL, "HDR10.MP4 must preserve 10-bit depth");
        CHECK(strstr(probe, "\"colorPrimaries\":\"bt2020\"") != NULL, "HDR10.MP4 must preserve bt2020 primaries");
        CHECK(strstr(probe, "\"colorTransfer\":\"smpte2084\"") != NULL, "HDR10.MP4 must preserve smpte2084 transfer");
        CHECK(strstr(probe, "\"colorMatrix\":\"bt2020nc\"") != NULL, "HDR10.MP4 must preserve bt2020nc matrix");
        CHECK(fabs(parse_first_video_fps(probe) - 59.94) < 0.1, "HDR10.MP4 must preserve 59.94 fps");
        free(probe);
        enchron_demux_close(s);
    }

    const char *p81_path =
        "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DynamicRange/DolbyVision/HD/Patterns_Of_Nature_HDR10-P8.1_HD_24_H265-2Mbps_DD+JOC-768Kbps.mp4";
    if (access(p81_path, R_OK) == 0) {
        EnchronDemuxSession *s = enchron_demux_open_path(p81_path);
        CHECK(s != NULL, "failed to open Patterns_Of_Nature P8.1 MP4");
        char *probe = enchron_demux_probe_json_alloc(s);
        CHECK(probe != NULL, "Patterns_Of_Nature P8.1 probe json null");
        CHECK(strstr(probe, "\"dolbyVisionProfile\":8") != NULL, "Patterns_Of_Nature P8.1 must report DV profile 8");
        CHECK(strstr(probe, "\"dolbyVisionCrossCompatibilityId\":1") != NULL, "Patterns_Of_Nature P8.1 must report compat id 1");
        CHECK(strstr(probe, "\"bitsPerSample\":10") != NULL, "Patterns_Of_Nature P8.1 must preserve 10-bit depth");
        CHECK(strstr(probe, "\"colorPrimaries\":\"bt2020\"") != NULL, "Patterns_Of_Nature P8.1 must preserve bt2020 primaries");
        CHECK(strstr(probe, "\"colorTransfer\":\"smpte2084\"") != NULL, "Patterns_Of_Nature P8.1 must preserve smpte2084 transfer");
        CHECK(fabs(parse_first_video_fps(probe) - 24.0) < 0.1, "Patterns_Of_Nature P8.1 must preserve 24 fps");
        free(probe);
        CHECK(enchron_demux_select_video_stream(s, 0), "select Patterns_Of_Nature P8.1 video stream failed");
        enchron_demux_set_hevc_strip_mode(s, true, true);
        for (int f = 0; f < 3; ++f) {
            int64_t vmeta[7] = {0};
            int rc = enchron_demux_read_video_packet(s, pkt_buf, 4 * 1024 * 1024, vmeta);
            CHECK(rc == 0 && vmeta[0] > 4, "Patterns_Of_Nature P8.1 packet read failed");
            int nalu_count = 0;
            verify_hevc_annexb_only_base_layer(pkt_buf, (int)vmeta[0], &nalu_count, NULL);
            CHECK(nalu_count > 0, "Patterns_Of_Nature P8.1 stripped packet must have base NALUs");
        }
        enchron_demux_close(s);
    }

    const char *p5_path =
        "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DynamicRange/DolbyVision/HD/Patterns_Of_Nature_DoVi_24_P5_HD_HEVC-2mbps_DD+JOC-768kbps_iOS.mp4";
    if (access(p5_path, R_OK) == 0) {
        EnchronDemuxSession *s = enchron_demux_open_path(p5_path);
        CHECK(s != NULL, "failed to open Patterns_Of_Nature P5 MP4");
        char *probe = enchron_demux_probe_json_alloc(s);
        CHECK(probe != NULL, "Patterns_Of_Nature P5 probe json null");
        CHECK(strstr(probe, "\"dolbyVisionProfile\":5") != NULL, "Patterns_Of_Nature P5 must report DV profile 5");
        CHECK(strstr(probe, "\"bitsPerSample\":10") != NULL, "Patterns_Of_Nature P5 must preserve 10-bit depth");
        CHECK(fabs(parse_first_video_fps(probe) - 24.0) < 0.1, "Patterns_Of_Nature P5 must preserve 24 fps");
        free(probe);
        enchron_demux_close(s);
    }

    const char *p84_path =
        "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DynamicRange/DolbyVision/HD/Patterns_Of_Nature_HLG-P8.4_HD_24_H265-2Mbps_DD+JOC-768Kbps.mp4";
    if (access(p84_path, R_OK) == 0) {
        EnchronDemuxSession *s = enchron_demux_open_path(p84_path);
        CHECK(s != NULL, "failed to open Patterns_Of_Nature P8.4 MP4");
        char *probe = enchron_demux_probe_json_alloc(s);
        CHECK(probe != NULL, "Patterns_Of_Nature P8.4 probe json null");
        CHECK(strstr(probe, "\"dolbyVisionProfile\":8") != NULL, "Patterns_Of_Nature P8.4 must report DV profile 8");
        CHECK(strstr(probe, "\"dolbyVisionCrossCompatibilityId\":4") != NULL, "Patterns_Of_Nature P8.4 must report compat id 4");
        CHECK(strstr(probe, "\"bitsPerSample\":10") != NULL, "Patterns_Of_Nature P8.4 must preserve 10-bit depth");
        CHECK(strstr(probe, "\"colorTransfer\":\"arib-std-b67\"") != NULL, "Patterns_Of_Nature P8.4 must preserve HLG transfer");
        CHECK(fabs(parse_first_video_fps(probe) - 24.0) < 0.1, "Patterns_Of_Nature P8.4 must preserve 24 fps");
        free(probe);
        enchron_demux_close(s);
    }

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
    run_case("test_bluray_interrupt_unblocks_remote_callback_and_allows_fresh_operation", test_bluray_interrupt_unblocks_remote_callback_and_allows_fresh_operation);
    run_case("test_bluray_fel_iso_and_directory_expose_same_selected_title", test_bluray_fel_iso_and_directory_expose_same_selected_title);
    run_case("test_bluray_avs_catalog_keeps_stable_playlist_ids_across_iso_and_directory", test_bluray_avs_catalog_keeps_stable_playlist_ids_across_iso_and_directory);
    run_case("test_bluray_directory_callbacks_read_real_remote_shape", test_bluray_directory_callbacks_read_real_remote_shape);
    run_case("test_bluray_callback_catalog_reads_authoritative_disc_name", test_bluray_callback_catalog_reads_authoritative_disc_name);
    run_case("test_bluray_metadata_parser_reads_only_standard_disc_name_path", test_bluray_metadata_parser_reads_only_standard_disc_name_path);
    run_case("test_bluray_metadata_parser_rejects_malformed_xml_and_wrong_name_path", test_bluray_metadata_parser_rejects_malformed_xml_and_wrong_name_path);
    run_case("test_bluray_metadata_parser_rejects_external_entities", test_bluray_metadata_parser_rejects_external_entities);
    run_case("test_bluray_raw_m2ts_not_misidentified_as_image", test_bluray_raw_m2ts_not_misidentified_as_image);
    run_case("test_bluray_encrypted_disc_rejected_even_when_playlist_readable", test_bluray_encrypted_disc_rejected_even_when_playlist_readable);
    run_case("test_bluray_malformed_bdmv_index_reported_as_corrupt", test_bluray_malformed_bdmv_index_reported_as_corrupt);
    run_case("test_subtitle_srt_parsing_and_ass_render_caching", test_subtitle_srt_parsing_and_ass_render_caching);
    run_case("test_subtitle_cjk_ideographic_all_text_formats", test_subtitle_cjk_ideographic_all_text_formats);
    run_case("test_bitmap_subtitle_pgs_decoder_lifecycle", test_bitmap_subtitle_pgs_decoder_lifecycle);
    run_case("test_ffmpeg_probe_demux_audio_seek_and_custom_io", test_ffmpeg_probe_demux_audio_seek_and_custom_io);
    run_case("test_ffmpeg_seek_targets_video_stream_keyframe_and_audio_only_fallback", test_ffmpeg_seek_targets_video_stream_keyframe_and_audio_only_fallback);
    run_case("test_bluray_multi_clip_playlist_ep_map_burst_seek", test_bluray_multi_clip_playlist_ep_map_burst_seek);
    run_case("test_hevc_strip_non_base_annexb", test_hevc_strip_non_base_annexb);
    run_case("test_ffmpeg_dv_dav1_normalization_mvhevc_strip_and_fast_mov_open", test_ffmpeg_dv_dav1_normalization_mvhevc_strip_and_fast_mov_open);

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
