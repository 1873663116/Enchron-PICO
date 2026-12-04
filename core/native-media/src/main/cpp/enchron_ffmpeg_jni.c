#include "enchron_jni_common.h"

#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include <libavcodec/avcodec.h>
#include <libavcodec/bsf.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/channel_layout.h>
#include <libavutil/dict.h>
#include <libavutil/dovi_meta.h>
#include <libavutil/mathematics.h>
#include <libavutil/pixdesc.h>
#include <libavutil/spherical.h>
#include <libavutil/stereo3d.h>
#include <libswresample/swresample.h>

#define ENCHRON_AVIO_BUFFER_SIZE 65536
#define ENCHRON_MAX_QUEUE_PACKETS 512
#define ENCHRON_MAX_FORWARD_BYTES (64LL * 1024LL * 1024LL)
#define ENCHRON_MAX_SUBTITLE_HISTORY_PACKETS 2048
#define ENCHRON_MAX_SUBTITLE_HISTORY_BYTES (4LL * 1024LL * 1024LL)

typedef struct EnchronPktNode {
    AVPacket *pkt;
    int64_t epoch;
    int64_t pts_us;
    int64_t dts_us;
    int64_t duration_us;
    struct EnchronPktNode *next;
} EnchronPktNode;

typedef struct EnchronStreamLane {
    int stream_index;
    bool subscribed;
    bool is_subtitle;
    uint64_t owner_token;
    int64_t min_pts_us;
    EnchronPktNode *head;
    EnchronPktNode *tail;
    int count;
    int64_t bytes;
    EnchronPktNode *history_head;
    EnchronPktNode *history_tail;
    int history_count;
    int64_t history_bytes;
    uint64_t dropped_packets;
} EnchronStreamLane;

typedef struct EnchronAvioState {
    int posix_fd;
    bool owns_fd;
    int64_t pos;
    int64_t length;
    jobject callback_ref;
    jmethodID read_at_mid;
    jmethodID is_cancelled_mid;
    jbyteArray transfer_array;
    int transfer_cap;
    atomic_bool interrupted;
} EnchronAvioState;

typedef struct EnchronDemuxSession {
    pthread_mutex_t lock;
    AVFormatContext *fmt_ctx;
    AVIOContext *avio_ctx;
    uint8_t *avio_buf;
    EnchronAvioState *io_state;
    atomic_bool interrupted;
    bool eof_reached;
    int64_t epoch;
    uint64_t next_token;
    int lane_count;
    EnchronStreamLane *lanes;
    int video_stream_index;
    AVBSFContext *video_bsf;
    int video_nal_length_size;
    uint8_t *video_annexb_csd;
    int video_annexb_csd_size;
    int audio_stream_index;
    AVCodecContext *audio_decoder;
    SwrContext *audio_swr;
    AVFrame *audio_frame;
    int audio_out_sample_rate;
    int audio_out_channels;
    AVChannelLayout audio_out_layout;
    int subtitle_stream_index;
    char last_error[512];
} EnchronDemuxSession;

static int64_t rescale_to_us(int64_t ts, AVRational tb) {
    if (ts == AV_NOPTS_VALUE || tb.num <= 0 || tb.den <= 0) {
        return INT64_MIN;
    }
    return av_rescale_q(ts, tb, (AVRational){1, 1000000});
}

static int avio_interrupt_cb(void *opaque) {
    EnchronDemuxSession *s = (EnchronDemuxSession *)opaque;
    if (!s) {
        return 0;
    }
    if (atomic_load(&s->interrupted)) {
        return 1;
    }
    if (s->io_state && atomic_load(&s->io_state->interrupted)) {
        return 1;
    }
    return 0;
}

static int enchron_avio_read(void *opaque, uint8_t *buf, int buf_size) {
    EnchronAvioState *st = (EnchronAvioState *)opaque;
    if (!st || buf_size <= 0) {
        return AVERROR(EINVAL);
    }
    if (atomic_load(&st->interrupted)) {
        return AVERROR_EXIT;
    }
    if (st->posix_fd >= 0) {
        ssize_t got = pread(st->posix_fd, buf, (size_t)buf_size, (off_t)st->pos);
        if (got < 0) {
            return AVERROR(errno);
        }
        if (got == 0) {
            return AVERROR_EOF;
        }
        st->pos += (int64_t)got;
        return (int)got;
    }
    if (st->callback_ref) {
        int did_attach = 0;
        JNIEnv *env = enchron_attach_env(&did_attach);
        if (!env) {
            return AVERROR(EIO);
        }
        if (st->is_cancelled_mid) {
            jboolean cancelled = (*env)->CallBooleanMethod(env, st->callback_ref, st->is_cancelled_mid);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
                enchron_detach_env(did_attach);
                return AVERROR_EXIT;
            }
            if (cancelled) {
                atomic_store(&st->interrupted, true);
                enchron_detach_env(did_attach);
                return AVERROR_EXIT;
            }
        }
        if (!st->transfer_array || st->transfer_cap < buf_size) {
            if (st->transfer_array) {
                (*env)->DeleteGlobalRef(env, st->transfer_array);
                st->transfer_array = NULL;
            }
            jbyteArray local_arr = (*env)->NewByteArray(env, buf_size);
            if (!local_arr) {
                enchron_detach_env(did_attach);
                return AVERROR(ENOMEM);
            }
            st->transfer_array = (jbyteArray)(*env)->NewGlobalRef(env, local_arr);
            (*env)->DeleteLocalRef(env, local_arr);
            st->transfer_cap = buf_size;
        }
        jint got = (*env)->CallIntMethod(
            env,
            st->callback_ref,
            st->read_at_mid,
            (jlong)st->pos,
            st->transfer_array,
            (jint)buf_size
        );
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            enchron_detach_env(did_attach);
            return AVERROR(EIO);
        }
        if (got <= 0) {
            enchron_detach_env(did_attach);
            return got == 0 ? AVERROR_EOF : AVERROR(EIO);
        }
        (*env)->GetByteArrayRegion(env, st->transfer_array, 0, got, (jbyte *)buf);
        st->pos += (int64_t)got;
        enchron_detach_env(did_attach);
        return (int)got;
    }
    return AVERROR_EOF;
}

static int64_t enchron_avio_seek(void *opaque, int64_t offset, int whence) {
    EnchronAvioState *st = (EnchronAvioState *)opaque;
    if (!st) {
        return AVERROR(EINVAL);
    }
    if (whence == AVSEEK_SIZE) {
        return st->length >= 0 ? st->length : AVERROR(ENOSYS);
    }
    int base_whence = whence & ~AVSEEK_FORCE;
    int64_t target = 0;
    if (base_whence == SEEK_SET) {
        target = offset;
    } else if (base_whence == SEEK_CUR) {
        target = st->pos + offset;
    } else if (base_whence == SEEK_END) {
        if (st->length < 0) {
            return AVERROR(ENOSYS);
        }
        target = st->length + offset;
    } else {
        return AVERROR(EINVAL);
    }
    if (target < 0) {
        return AVERROR(EINVAL);
    }
    if (st->length >= 0 && target > st->length) {
        target = st->length;
    }
    st->pos = target;
    return target;
}

static void lane_clear(EnchronStreamLane *lane) {
    EnchronPktNode *n = lane->head;
    while (n) {
        EnchronPktNode *next = n->next;
        if (n->pkt) {
            av_packet_free(&n->pkt);
        }
        free(n);
        n = next;
    }
    lane->head = NULL;
    lane->tail = NULL;
    lane->count = 0;
    lane->bytes = 0;
}

static int64_t session_start_time_us(const EnchronDemuxSession *s) {
    if (!s || !s->fmt_ctx || s->fmt_ctx->start_time == AV_NOPTS_VALUE) {
        return 0;
    }
    return s->fmt_ctx->start_time;
}

static void lane_history_clear(EnchronStreamLane *lane) {
    EnchronPktNode *n = lane->history_head;
    while (n) {
        EnchronPktNode *next = n->next;
        if (n->pkt) {
            av_packet_free(&n->pkt);
        }
        free(n);
        n = next;
    }
    lane->history_head = NULL;
    lane->history_tail = NULL;
    lane->history_count = 0;
    lane->history_bytes = 0;
}

static void lane_history_record(EnchronStreamLane *lane, const AVPacket *pkt, int64_t epoch, AVRational tb, int64_t start_time_us) {
    if (!lane || !pkt || pkt->size <= 0) {
        return;
    }
    int64_t pts_us = rescale_to_us(pkt->pts, tb);
    int64_t dts_us = rescale_to_us(pkt->dts, tb);
    if (pts_us != INT64_MIN && start_time_us != 0) {
        pts_us -= start_time_us;
    }
    if (dts_us != INT64_MIN && start_time_us != 0) {
        dts_us -= start_time_us;
    }
    int64_t duration_us = pkt->duration > 0 ? rescale_to_us(pkt->duration, tb) : 0;
    for (EnchronPktNode *cur = lane->history_head; cur != NULL; cur = cur->next) {
        if (cur->pts_us == pts_us && cur->dts_us == dts_us && cur->pkt && cur->pkt->size == pkt->size &&
            (pkt->pos < 0 || cur->pkt->pos == pkt->pos)) {
            return;
        }
    }
    while (lane->history_count >= ENCHRON_MAX_SUBTITLE_HISTORY_PACKETS ||
           lane->history_bytes + pkt->size > ENCHRON_MAX_SUBTITLE_HISTORY_BYTES) {
        EnchronPktNode *old = lane->history_head;
        if (!old) {
            break;
        }
        lane->history_head = old->next;
        if (!lane->history_head) {
            lane->history_tail = NULL;
        }
        lane->history_count--;
        lane->history_bytes -= old->pkt ? old->pkt->size : 0;
        if (old->pkt) {
            av_packet_free(&old->pkt);
        }
        free(old);
    }
    AVPacket *cloned = av_packet_clone(pkt);
    if (!cloned) {
        return;
    }
    EnchronPktNode *node = (EnchronPktNode *)calloc(1, sizeof(EnchronPktNode));
    if (!node) {
        av_packet_free(&cloned);
        return;
    }
    node->pkt = cloned;
    node->epoch = epoch;
    node->pts_us = pts_us;
    node->dts_us = dts_us;
    node->duration_us = duration_us;
    if (lane->history_tail) {
        lane->history_tail->next = node;
    } else {
        lane->history_head = node;
    }
    lane->history_tail = node;
    lane->history_count++;
    lane->history_bytes += cloned->size;
}

static void lane_push_prepared(
    EnchronStreamLane *lane,
    AVPacket *pkt,
    int64_t epoch,
    int64_t pts_us,
    int64_t dts_us,
    int64_t duration_us
) {
    int64_t eff_ts = pts_us != INT64_MIN ? pts_us : dts_us;
    int64_t end_ts = (eff_ts != INT64_MIN && duration_us > 0) ? (eff_ts + duration_us) : eff_ts;
    if (lane->min_pts_us != INT64_MIN && end_ts != INT64_MIN && end_ts < lane->min_pts_us) {
        lane->dropped_packets++;
        av_packet_free(&pkt);
        return;
    }
    while (lane->count >= ENCHRON_MAX_QUEUE_PACKETS || lane->bytes >= ENCHRON_MAX_FORWARD_BYTES) {
        EnchronPktNode *old = lane->head;
        if (!old) {
            break;
        }
        lane->head = old->next;
        if (!lane->head) {
            lane->tail = NULL;
        }
        lane->count--;
        lane->bytes -= old->pkt ? old->pkt->size : 0;
        lane->dropped_packets++;
        if (old->pkt) {
            av_packet_free(&old->pkt);
        }
        free(old);
    }
    EnchronPktNode *node = (EnchronPktNode *)calloc(1, sizeof(EnchronPktNode));
    if (!node) {
        av_packet_free(&pkt);
        return;
    }
    node->pkt = pkt;
    node->epoch = epoch;
    node->pts_us = pts_us;
    node->dts_us = dts_us;
    node->duration_us = duration_us;
    if (lane->tail) {
        lane->tail->next = node;
    } else {
        lane->head = node;
    }
    lane->tail = node;
    lane->count++;
    lane->bytes += pkt->size;
}

static void lane_push(EnchronStreamLane *lane, AVPacket *pkt, int64_t epoch, AVRational tb, int64_t start_time_us) {
    int64_t pts_us = rescale_to_us(pkt->pts, tb);
    int64_t dts_us = rescale_to_us(pkt->dts, tb);
    if (pts_us != INT64_MIN && start_time_us != 0) {
        pts_us -= start_time_us;
    }
    if (dts_us != INT64_MIN && start_time_us != 0) {
        dts_us -= start_time_us;
    }
    int64_t duration_us = pkt->duration > 0 ? rescale_to_us(pkt->duration, tb) : 0;
    lane_push_prepared(lane, pkt, epoch, pts_us, dts_us, duration_us);
}

static void lane_replay_history(EnchronStreamLane *lane, int64_t epoch, bool spanning_only, int64_t target_us) {
    for (EnchronPktNode *cur = lane->history_head; cur != NULL; cur = cur->next) {
        if (!cur->pkt) {
            continue;
        }
        int64_t eff_ts = cur->pts_us != INT64_MIN ? cur->pts_us : cur->dts_us;
        int64_t end_ts = (eff_ts != INT64_MIN && cur->duration_us > 0) ? (eff_ts + cur->duration_us) : eff_ts;
        if (spanning_only) {
            if (eff_ts == INT64_MIN || eff_ts > target_us || end_ts < target_us) {
                continue;
            }
        } else if (lane->min_pts_us != INT64_MIN && end_ts != INT64_MIN && end_ts < lane->min_pts_us) {
            continue;
        }
        AVPacket *cloned = av_packet_clone(cur->pkt);
        if (!cloned) {
            continue;
        }
        lane_push_prepared(lane, cloned, epoch, cur->pts_us, cur->dts_us, cur->duration_us);
    }
}

static EnchronPktNode *lane_pop(EnchronStreamLane *lane) {
    EnchronPktNode *node = lane->head;
    if (!node) {
        return NULL;
    }
    lane->head = node->next;
    if (!lane->head) {
        lane->tail = NULL;
    }
    lane->count--;
    lane->bytes -= node->pkt ? node->pkt->size : 0;
    node->next = NULL;
    return node;
}

static void destroy_audio_decoder_locked(EnchronDemuxSession *s) {
    if (s->audio_swr) {
        swr_free(&s->audio_swr);
    }
    if (s->audio_decoder) {
        avcodec_free_context(&s->audio_decoder);
    }
    if (s->audio_frame) {
        av_frame_free(&s->audio_frame);
    }
    av_channel_layout_uninit(&s->audio_out_layout);
    s->audio_out_sample_rate = 0;
    s->audio_out_channels = 0;
}

static void destroy_video_bsf_locked(EnchronDemuxSession *s) {
    if (s->video_bsf) {
        av_bsf_free(&s->video_bsf);
    }
    if (s->video_annexb_csd) {
        free(s->video_annexb_csd);
        s->video_annexb_csd = NULL;
    }
    s->video_annexb_csd_size = 0;
    s->video_nal_length_size = 0;
}

static void destroy_session(EnchronDemuxSession *s) {
    if (!s) {
        return;
    }
    atomic_store(&s->interrupted, true);
    if (s->io_state) {
        atomic_store(&s->io_state->interrupted, true);
    }
    pthread_mutex_lock(&s->lock);
    destroy_audio_decoder_locked(s);
    destroy_video_bsf_locked(s);
    if (s->lanes) {
        for (int i = 0; i < s->lane_count; ++i) {
            lane_clear(&s->lanes[i]);
            lane_history_clear(&s->lanes[i]);
        }
        free(s->lanes);
        s->lanes = NULL;
    }
    if (s->fmt_ctx) {
        avformat_close_input(&s->fmt_ctx);
    }
    if (s->avio_ctx) {
        av_freep(&s->avio_ctx->buffer);
        avio_context_free(&s->avio_ctx);
        s->avio_buf = NULL;
    } else if (s->avio_buf) {
        av_freep(&s->avio_buf);
    }
    if (s->io_state) {
        if (s->io_state->owns_fd && s->io_state->posix_fd >= 0) {
            close(s->io_state->posix_fd);
        }
        if (s->io_state->callback_ref || s->io_state->transfer_array) {
            int did_attach = 0;
            JNIEnv *env = enchron_attach_env(&did_attach);
            if (env) {
                if (s->io_state->callback_ref) {
                    (*env)->DeleteGlobalRef(env, s->io_state->callback_ref);
                }
                if (s->io_state->transfer_array) {
                    (*env)->DeleteGlobalRef(env, s->io_state->transfer_array);
                }
                enchron_detach_env(did_attach);
            }
        }
        free(s->io_state);
        s->io_state = NULL;
    }
    pthread_mutex_unlock(&s->lock);
    pthread_mutex_destroy(&s->lock);
    free(s);
}

static int pump_until_lane_has_packet_locked(EnchronDemuxSession *s, int target_stream) {
    if (target_stream < 0 || target_stream >= s->lane_count) {
        return AVERROR(EINVAL);
    }
    EnchronStreamLane *target = &s->lanes[target_stream];
    int reads = 0;
    while (!target->head && !s->eof_reached && reads < 2048) {
        if (atomic_load(&s->interrupted)) {
            return AVERROR_EXIT;
        }
        AVPacket *pkt = av_packet_alloc();
        if (!pkt) {
            return AVERROR(ENOMEM);
        }
        int ret = av_read_frame(s->fmt_ctx, pkt);
        reads++;
        if (ret < 0) {
            av_packet_free(&pkt);
            if (ret == AVERROR_EOF) {
                s->eof_reached = true;
                return AVERROR_EOF;
            }
            return ret;
        }
        int idx = pkt->stream_index;
        if (idx >= 0 && idx < s->lane_count) {
            AVRational tb = s->fmt_ctx->streams[idx]->time_base;
            int64_t start_us = session_start_time_us(s);
            if (s->lanes[idx].is_subtitle) {
                lane_history_record(&s->lanes[idx], pkt, s->epoch, tb, start_us);
            }
            if (s->lanes[idx].subscribed) {
                lane_push(&s->lanes[idx], pkt, s->epoch, tb, start_us);
            } else {
                av_packet_free(&pkt);
            }
        } else {
            av_packet_free(&pkt);
        }
    }
    return target->head ? 0 : (s->eof_reached ? AVERROR_EOF : AVERROR(EAGAIN));
}

static const char *projection_kind_for_stream(const AVStream *st) {
    const AVPacketSideData *sd = av_packet_side_data_get(
        st->codecpar->coded_side_data,
        st->codecpar->nb_coded_side_data,
        AV_PKT_DATA_SPHERICAL
    );
    if (!sd || sd->size < sizeof(AVSphericalMapping)) {
        return "rectangular";
    }
    const AVSphericalMapping *map = (const AVSphericalMapping *)sd->data;
    if (map->projection == AV_SPHERICAL_HALF_EQUIRECTANGULAR) {
        return "vr180";
    }
    if (map->projection == AV_SPHERICAL_EQUIRECTANGULAR ||
        map->projection == AV_SPHERICAL_EQUIRECTANGULAR_TILE) {
        uint32_t bound_h = map->bound_left + map->bound_right;
        if (bound_h >= 0x70000000U) {
            return "vr180";
        }
        return "equirectangular360";
    }
    if (map->projection == AV_SPHERICAL_CUBEMAP) {
        return "equirectangular360";
    }
    return "rectangular";
}

static const char *view_packing_for_stream(const AVStream *st) {
    const AVPacketSideData *sd = av_packet_side_data_get(
        st->codecpar->coded_side_data,
        st->codecpar->nb_coded_side_data,
        AV_PKT_DATA_STEREO3D
    );
    if (!sd || sd->size < sizeof(AVStereo3D)) {
        return "mono";
    }
    const AVStereo3D *s3d = (const AVStereo3D *)sd->data;
    switch (s3d->type) {
        case AV_STEREO3D_SIDEBYSIDE:
        case AV_STEREO3D_SIDEBYSIDE_QUINCUNX:
            return "side_by_side";
        case AV_STEREO3D_TOPBOTTOM:
            return "top_and_bottom";
        case AV_STEREO3D_UNSPEC:
            return (s3d->view == AV_STEREO3D_VIEW_PACKED) ? "side_by_side" : "mono";
        case AV_STEREO3D_2D:
        default:
            return "mono";
    }
}

static const char *stream_category_name(enum AVMediaType type) {
    switch (type) {
        case AVMEDIA_TYPE_VIDEO: return "VIDEO";
        case AVMEDIA_TYPE_AUDIO: return "AUDIO";
        case AVMEDIA_TYPE_SUBTITLE: return "SUBTITLE";
        case AVMEDIA_TYPE_ATTACHMENT: return "ATTACHMENT";
        default: return "OTHER";
    }
}

static bool init_session_format(EnchronDemuxSession *s, const char *path_or_null) {
    s->fmt_ctx = avformat_alloc_context();
    if (!s->fmt_ctx) {
        snprintf(s->last_error, sizeof(s->last_error), "avformat_alloc_context failed");
        return false;
    }
    s->fmt_ctx->interrupt_callback.callback = avio_interrupt_cb;
    s->fmt_ctx->interrupt_callback.opaque = s;
    s->fmt_ctx->probesize = 16 * 1024 * 1024;
    s->fmt_ctx->max_analyze_duration = 10 * AV_TIME_BASE;
    if (s->avio_ctx) {
        s->fmt_ctx->pb = s->avio_ctx;
        s->fmt_ctx->flags |= AVFMT_FLAG_CUSTOM_IO;
    }
    int ret = avformat_open_input(&s->fmt_ctx, path_or_null, NULL, NULL);
    if (ret < 0) {
        av_strerror(ret, s->last_error, sizeof(s->last_error));
        return false;
    }
    ret = avformat_find_stream_info(s->fmt_ctx, NULL);
    if (ret < 0) {
        av_strerror(ret, s->last_error, sizeof(s->last_error));
        return false;
    }
    s->lane_count = (int)s->fmt_ctx->nb_streams;
    if (s->lane_count > 0) {
        s->lanes = (EnchronStreamLane *)calloc((size_t)s->lane_count, sizeof(EnchronStreamLane));
        for (int i = 0; i < s->lane_count; ++i) {
            s->lanes[i].stream_index = i;
            s->lanes[i].min_pts_us = INT64_MIN;
            s->lanes[i].is_subtitle = (s->fmt_ctx->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_SUBTITLE);
        }
    }
    s->video_stream_index = av_find_best_stream(s->fmt_ctx, AVMEDIA_TYPE_VIDEO, -1, -1, NULL, 0);
    if (s->video_stream_index >= 0 && s->video_stream_index < s->lane_count) {
        s->lanes[s->video_stream_index].subscribed = true;
        s->lanes[s->video_stream_index].owner_token = ++s->next_token;
    }
    s->audio_stream_index = -1;
    s->subtitle_stream_index = -1;
    return true;
}

static EnchronDemuxSession *alloc_session(void) {
    EnchronDemuxSession *s = (EnchronDemuxSession *)calloc(1, sizeof(EnchronDemuxSession));
    if (!s) {
        return NULL;
    }
    pthread_mutex_init(&s->lock, NULL);
    atomic_store(&s->interrupted, false);
    s->epoch = 1;
    s->video_stream_index = -1;
    s->audio_stream_index = -1;
    s->subtitle_stream_index = -1;
    return s;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeOpenPath(
    JNIEnv *env,
    jobject thiz,
    jstring jpath
) {
    (void)thiz;
    if (!jpath) {
        return 0;
    }
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) {
        return 0;
    }
    EnchronDemuxSession *s = alloc_session();
    if (!s) {
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return 0;
    }
    bool ok = init_session_format(s, path);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (!ok) {
        destroy_session(s);
        return 0;
    }
    return (jlong)(intptr_t)s;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeOpenFd(
    JNIEnv *env,
    jobject thiz,
    jint fd,
    jlong declaredLength
) {
    (void)env;
    (void)thiz;
    int dup_fd = dup((int)fd);
    if (dup_fd < 0) {
        return 0;
    }
    int64_t length = (int64_t)declaredLength;
    if (length < 0) {
        struct stat st;
        if (fstat(dup_fd, &st) == 0 && S_ISREG(st.st_mode)) {
            length = (int64_t)st.st_size;
        }
    }
    EnchronDemuxSession *s = alloc_session();
    if (!s) {
        close(dup_fd);
        return 0;
    }
    EnchronAvioState *io = (EnchronAvioState *)calloc(1, sizeof(EnchronAvioState));
    if (!io) {
        close(dup_fd);
        destroy_session(s);
        return 0;
    }
    io->posix_fd = dup_fd;
    io->owns_fd = true;
    io->pos = 0;
    io->length = length;
    atomic_store(&io->interrupted, false);
    s->io_state = io;
    s->avio_buf = (uint8_t *)av_malloc(ENCHRON_AVIO_BUFFER_SIZE);
    s->avio_ctx = avio_alloc_context(
        s->avio_buf,
        ENCHRON_AVIO_BUFFER_SIZE,
        0,
        io,
        enchron_avio_read,
        NULL,
        enchron_avio_seek
    );
    if (!s->avio_ctx) {
        destroy_session(s);
        return 0;
    }
    if (!init_session_format(s, NULL)) {
        destroy_session(s);
        return 0;
    }
    return (jlong)(intptr_t)s;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeOpenByteSource(
    JNIEnv *env,
    jobject thiz,
    jobject callbackObj,
    jlong declaredLength
) {
    (void)thiz;
    if (!callbackObj) {
        return 0;
    }
    jclass cls = (*env)->GetObjectClass(env, callbackObj);
    if (!cls) {
        return 0;
    }
    jmethodID read_mid = (*env)->GetMethodID(env, cls, "readAt", "(J[BI)I");
    jmethodID cancel_mid = (*env)->GetMethodID(env, cls, "isCancelled", "()Z");
    (*env)->DeleteLocalRef(env, cls);
    if (!read_mid) {
        return 0;
    }
    EnchronDemuxSession *s = alloc_session();
    if (!s) {
        return 0;
    }
    EnchronAvioState *io = (EnchronAvioState *)calloc(1, sizeof(EnchronAvioState));
    if (!io) {
        destroy_session(s);
        return 0;
    }
    io->posix_fd = -1;
    io->owns_fd = false;
    io->pos = 0;
    io->length = (int64_t)declaredLength;
    io->callback_ref = (*env)->NewGlobalRef(env, callbackObj);
    io->read_at_mid = read_mid;
    io->is_cancelled_mid = cancel_mid;
    atomic_store(&io->interrupted, false);
    s->io_state = io;
    s->avio_buf = (uint8_t *)av_malloc(ENCHRON_AVIO_BUFFER_SIZE);
    s->avio_ctx = avio_alloc_context(
        s->avio_buf,
        ENCHRON_AVIO_BUFFER_SIZE,
        0,
        io,
        enchron_avio_read,
        NULL,
        enchron_avio_seek
    );
    if (!s->avio_ctx) {
        destroy_session(s);
        return 0;
    }
    if (!init_session_format(s, NULL)) {
        destroy_session(s);
        return 0;
    }
    return (jlong)(intptr_t)s;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeInterrupt(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s) {
        return;
    }
    atomic_store(&s->interrupted, true);
    if (s->io_state) {
        atomic_store(&s->io_state->interrupted, true);
    }
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeClose(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    destroy_session(s);
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeProbeJson(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !s->fmt_ctx) {
        return (*env)->NewStringUTF(env, "{}");
    }
    pthread_mutex_lock(&s->lock);
    AVFormatContext *fc = s->fmt_ctx;
    int dovi_profile = -1;
    int dovi_compat = 0;
    bool dovi_el = false;

    for (unsigned int i = 0; i < fc->nb_streams; ++i) {
        AVStream *st = fc->streams[i];
        if (st->codecpar->codec_type == AVMEDIA_TYPE_VIDEO) {
            const AVPacketSideData *sd = av_packet_side_data_get(
                st->codecpar->coded_side_data,
                st->codecpar->nb_coded_side_data,
                AV_PKT_DATA_DOVI_CONF
            );
            if (sd && sd->size >= sizeof(AVDOVIDecoderConfigurationRecord)) {
                const AVDOVIDecoderConfigurationRecord *dovi =
                    (const AVDOVIDecoderConfigurationRecord *)sd->data;
                dovi_profile = (int)dovi->dv_profile;
                dovi_compat = (int)dovi->dv_bl_signal_compatibility_id;
                dovi_el = dovi->el_present_flag != 0;
            }
        }
    }

    int64_t dur_us = (fc->duration != AV_NOPTS_VALUE && fc->duration > 0) ? fc->duration : 0;
    int64_t start_us = (fc->start_time != AV_NOPTS_VALUE) ? fc->start_time : 0;

    EnchronStrBuf sb;
    enchron_sb_init(&sb);
    enchron_sb_append(&sb, "{");
    enchron_sb_append(&sb, "\"containerFormat\":");
    enchron_sb_append_json_str(&sb, (fc->iformat && fc->iformat->name) ? fc->iformat->name : "unknown");
    enchron_sb_append_fmt(&sb, ",\"durationUs\":%lld", (long long)dur_us);
    enchron_sb_append_fmt(&sb, ",\"startTimeUs\":%lld", (long long)start_us);
    enchron_sb_append_fmt(&sb, ",\"dolbyVisionProfile\":%d", dovi_profile);
    enchron_sb_append_fmt(&sb, ",\"dolbyVisionCrossCompatibilityId\":%d", dovi_compat);
    enchron_sb_append_fmt(&sb, ",\"dolbyVisionHasEnhancementLayer\":%s", dovi_el ? "true" : "false");
    enchron_sb_append_fmt(&sb, ",\"defaultVideoStreamIndex\":%d", s->video_stream_index);
    enchron_sb_append(&sb, ",\"streams\":[");

    for (unsigned int i = 0; i < fc->nb_streams; ++i) {
        AVStream *st = fc->streams[i];
        AVCodecParameters *cp = st->codecpar;
        if (i > 0) {
            enchron_sb_append(&sb, ",");
        }
        double fps = 0.0;
        if (st->avg_frame_rate.den > 0 && st->avg_frame_rate.num > 0) {
            fps = av_q2d(st->avg_frame_rate);
        } else if (st->r_frame_rate.den > 0 && st->r_frame_rate.num > 0) {
            fps = av_q2d(st->r_frame_rate);
        }
        const AVDictionaryEntry *lang = av_dict_get(st->metadata, "language", NULL, 0);
        const AVDictionaryEntry *title = av_dict_get(st->metadata, "title", NULL, 0);
        const AVDictionaryEntry *filename = av_dict_get(st->metadata, "filename", NULL, 0);
        const AVDictionaryEntry *mimetype = av_dict_get(st->metadata, "mimetype", NULL, 0);
        const char *codec_name = avcodec_get_name(cp->codec_id);
        const char *primaries = av_color_primaries_name(cp->color_primaries);
        const char *transfer = av_color_transfer_name(cp->color_trc);
        const char *matrix = av_color_space_name(cp->color_space);
        const char *range = av_color_range_name(cp->color_range);
        int channels = cp->ch_layout.nb_channels;

        enchron_sb_append(&sb, "{");
        enchron_sb_append_fmt(&sb, "\"index\":%d", (int)i);
        enchron_sb_append_fmt(&sb, ",\"id\":%d", st->id);
        enchron_sb_append(&sb, ",\"category\":");
        enchron_sb_append_json_str(&sb, stream_category_name(cp->codec_type));
        enchron_sb_append_fmt(&sb, ",\"codecId\":%d", (int)cp->codec_id);
        enchron_sb_append(&sb, ",\"codecName\":");
        enchron_sb_append_json_str(&sb, codec_name ? codec_name : "unknown");
        enchron_sb_append_fmt(&sb, ",\"codecTag\":%u", (unsigned int)cp->codec_tag);
        enchron_sb_append_fmt(&sb, ",\"disposition\":%d", st->disposition);
        enchron_sb_append_fmt(&sb, ",\"width\":%d", cp->width);
        enchron_sb_append_fmt(&sb, ",\"height\":%d", cp->height);
        enchron_sb_append_fmt(&sb, ",\"fps\":%.4f", isfinite(fps) ? fps : 0.0);
        enchron_sb_append_fmt(&sb, ",\"reorderDepth\":%d", cp->video_delay);
        enchron_sb_append_fmt(&sb, ",\"sampleRate\":%d", cp->sample_rate);
        enchron_sb_append_fmt(&sb, ",\"channels\":%d", channels);
        int bits_per_sample = cp->bits_per_raw_sample;
        if (bits_per_sample <= 0 && cp->codec_type == AVMEDIA_TYPE_VIDEO && cp->format != AV_PIX_FMT_NONE) {
            const AVPixFmtDescriptor *desc = av_pix_fmt_desc_get((enum AVPixelFormat)cp->format);
            if (desc && desc->nb_components > 0) {
                bits_per_sample = desc->comp[0].depth;
            }
        }
        enchron_sb_append_fmt(&sb, ",\"bitsPerSample\":%d", bits_per_sample);
        enchron_sb_append_fmt(&sb, ",\"extradataSize\":%d", cp->extradata_size);
        enchron_sb_append(&sb, ",\"language\":");
        enchron_sb_append_json_str(&sb, lang ? lang->value : "");
        enchron_sb_append(&sb, ",\"title\":");
        enchron_sb_append_json_str(&sb, title ? title->value : "");
        enchron_sb_append(&sb, ",\"filename\":");
        enchron_sb_append_json_str(&sb, filename ? filename->value : "");
        enchron_sb_append(&sb, ",\"mimetype\":");
        enchron_sb_append_json_str(&sb, mimetype ? mimetype->value : "");
        enchron_sb_append(&sb, ",\"colorPrimaries\":");
        enchron_sb_append_json_str(&sb, primaries ? primaries : "unknown");
        enchron_sb_append(&sb, ",\"colorTransfer\":");
        enchron_sb_append_json_str(&sb, transfer ? transfer : "unknown");
        enchron_sb_append(&sb, ",\"colorMatrix\":");
        enchron_sb_append_json_str(&sb, matrix ? matrix : "unknown");
        enchron_sb_append(&sb, ",\"colorRange\":");
        enchron_sb_append_json_str(&sb, range ? range : "unknown");
        enchron_sb_append(&sb, ",\"projectionKind\":");
        enchron_sb_append_json_str(&sb, projection_kind_for_stream(st));
        enchron_sb_append(&sb, ",\"viewPackingKind\":");
        enchron_sb_append_json_str(&sb, view_packing_for_stream(st));
        enchron_sb_append(&sb, "}");
    }
    enchron_sb_append(&sb, "]}");
    pthread_mutex_unlock(&s->lock);

    jstring res = (*env)->NewStringUTF(env, sb.data ? sb.data : "{}");
    enchron_sb_free(&sb);
    return res;
}

JNIEXPORT jbyteArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeCopyStreamExtradata(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex
) {
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !s->fmt_ctx) {
        return NULL;
    }
    pthread_mutex_lock(&s->lock);
    jbyteArray out = NULL;
    if (streamIndex >= 0 && (unsigned int)streamIndex < s->fmt_ctx->nb_streams) {
        AVCodecParameters *cp = s->fmt_ctx->streams[streamIndex]->codecpar;
        if (cp->extradata && cp->extradata_size > 0) {
            out = (*env)->NewByteArray(env, cp->extradata_size);
            if (out) {
                (*env)->SetByteArrayRegion(env, out, 0, cp->extradata_size, (const jbyte *)cp->extradata);
            }
        }
    }
    pthread_mutex_unlock(&s->lock);
    return out;
}

static bool is_annexb_prefix(const uint8_t *buf, int size) {
    if (!buf || size < 3) {
        return false;
    }
    if (size >= 4 && buf[0] == 0 && buf[1] == 0 && buf[2] == 0 && buf[3] == 1) {
        return true;
    }
    return buf[0] == 0 && buf[1] == 0 && buf[2] == 1;
}

static bool append_annexb_nal(uint8_t **out_buf, int *out_size, int *out_cap, const uint8_t *nal, int nal_len) {
    if (nal_len <= 0) {
        return true;
    }
    int needed = *out_size + 4 + nal_len;
    if (needed > *out_cap) {
        int new_cap = (*out_cap > 0) ? *out_cap * 2 : 512;
        while (new_cap < needed) {
            new_cap *= 2;
        }
        uint8_t *grown = (uint8_t *)realloc(*out_buf, (size_t)new_cap);
        if (!grown) {
            return false;
        }
        *out_buf = grown;
        *out_cap = new_cap;
    }
    uint8_t *dst = *out_buf + *out_size;
    dst[0] = 0;
    dst[1] = 0;
    dst[2] = 0;
    dst[3] = 1;
    memcpy(dst + 4, nal, (size_t)nal_len);
    *out_size = needed;
    return true;
}

static void init_video_annexb_converter_locked(EnchronDemuxSession *s, const AVCodecParameters *cp) {
    if (!cp || !cp->extradata || cp->extradata_size < 4) {
        return;
    }
    const uint8_t *ex = cp->extradata;
    int ex_size = cp->extradata_size;
    if (is_annexb_prefix(ex, ex_size)) {
        s->video_annexb_csd = (uint8_t *)malloc((size_t)ex_size);
        if (s->video_annexb_csd) {
            memcpy(s->video_annexb_csd, ex, (size_t)ex_size);
            s->video_annexb_csd_size = ex_size;
        }
        s->video_nal_length_size = 0;
        return;
    }
    uint8_t *csd = NULL;
    int csd_size = 0;
    int csd_cap = 0;
    if (cp->codec_id == AV_CODEC_ID_H264 && ex_size >= 7 && ex[0] == 1) {
        int nls = (ex[4] & 0x03) + 1;
        int pos = 5;
        int num_sps = ex[pos++] & 0x1F;
        for (int i = 0; i < num_sps && pos + 2 <= ex_size; ++i) {
            int len = ((int)ex[pos] << 8) | (int)ex[pos + 1];
            pos += 2;
            if (len > 0 && pos + len <= ex_size) {
                append_annexb_nal(&csd, &csd_size, &csd_cap, ex + pos, len);
                pos += len;
            }
        }
        if (pos < ex_size) {
            int num_pps = ex[pos++];
            for (int i = 0; i < num_pps && pos + 2 <= ex_size; ++i) {
                int len = ((int)ex[pos] << 8) | (int)ex[pos + 1];
                pos += 2;
                if (len > 0 && pos + len <= ex_size) {
                    append_annexb_nal(&csd, &csd_size, &csd_cap, ex + pos, len);
                    pos += len;
                }
            }
        }
        s->video_nal_length_size = nls;
        s->video_annexb_csd = csd;
        s->video_annexb_csd_size = csd_size;
    } else if (cp->codec_id == AV_CODEC_ID_HEVC && ex_size >= 23) {
        int nls = (ex[21] & 0x03) + 1;
        int num_arrays = ex[22];
        int pos = 23;
        for (int a = 0; a < num_arrays && pos + 3 <= ex_size; ++a) {
            pos++;
            int num_nalus = ((int)ex[pos] << 8) | (int)ex[pos + 1];
            pos += 2;
            for (int n = 0; n < num_nalus && pos + 2 <= ex_size; ++n) {
                int len = ((int)ex[pos] << 8) | (int)ex[pos + 1];
                pos += 2;
                if (len > 0 && pos + len <= ex_size) {
                    append_annexb_nal(&csd, &csd_size, &csd_cap, ex + pos, len);
                    pos += len;
                }
            }
        }
        s->video_nal_length_size = nls;
        s->video_annexb_csd = csd;
        s->video_annexb_csd_size = csd_size;
    }
}

static int convert_length_prefixed_to_annexb(
    const EnchronDemuxSession *s,
    const uint8_t *src,
    int src_size,
    bool prepend_csd,
    uint8_t *dst,
    int dst_cap
) {
    int nls = s->video_nal_length_size;
    int out_pos = 0;
    if (prepend_csd && s->video_annexb_csd && s->video_annexb_csd_size > 0) {
        if (out_pos + s->video_annexb_csd_size > dst_cap) {
            return -(out_pos + s->video_annexb_csd_size + src_size + 256);
        }
        memcpy(dst + out_pos, s->video_annexb_csd, (size_t)s->video_annexb_csd_size);
        out_pos += s->video_annexb_csd_size;
    }
    int pos = 0;
    while (pos + nls <= src_size) {
        uint32_t nal_len = 0;
        for (int b = 0; b < nls; ++b) {
            nal_len = (nal_len << 8) | (uint32_t)src[pos + b];
        }
        pos += nls;
        if (nal_len == 0 || (int64_t)pos + (int64_t)nal_len > (int64_t)src_size) {
            break;
        }
        if (out_pos + 4 + (int)nal_len > dst_cap) {
            return -(out_pos + 4 + (int)nal_len + (src_size - pos) + 256);
        }
        dst[out_pos++] = 0;
        dst[out_pos++] = 0;
        dst[out_pos++] = 0;
        dst[out_pos++] = 1;
        memcpy(dst + out_pos, src + pos, (size_t)nal_len);
        out_pos += (int)nal_len;
        pos += (int)nal_len;
    }
    return out_pos;
}

static bool needs_annexb_bsf(const AVCodecParameters *cp, const char **bsf_name_out) {
    if (!cp || !cp->extradata || cp->extradata_size < 4) {
        return false;
    }
    if (cp->codec_id == AV_CODEC_ID_H264) {
        if (cp->extradata[0] == 1) {
            *bsf_name_out = "h264_mp4toannexb";
            return true;
        }
    } else if (cp->codec_id == AV_CODEC_ID_HEVC) {
        if (cp->extradata_size >= 23 && !is_annexb_prefix(cp->extradata, cp->extradata_size)) {
            *bsf_name_out = "hevc_mp4toannexb";
            return true;
        }
    }
    return false;
}

JNIEXPORT jboolean JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeSelectVideoStream(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex
) {
    (void)env;
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !s->fmt_ctx || streamIndex < 0 || streamIndex >= s->lane_count) {
        return JNI_FALSE;
    }
    pthread_mutex_lock(&s->lock);
    if (s->video_stream_index >= 0 && s->video_stream_index < s->lane_count) {
        s->lanes[s->video_stream_index].subscribed = false;
        lane_clear(&s->lanes[s->video_stream_index]);
    }
    destroy_video_bsf_locked(s);
    s->video_stream_index = streamIndex;
    s->lanes[streamIndex].subscribed = true;
    s->lanes[streamIndex].owner_token = ++s->next_token;
    s->lanes[streamIndex].min_pts_us = INT64_MIN;

    const AVCodecParameters *cp = s->fmt_ctx->streams[streamIndex]->codecpar;
    init_video_annexb_converter_locked(s, cp);
    const char *bsf_name = NULL;
    if (needs_annexb_bsf(cp, &bsf_name)) {
        const AVBitStreamFilter *bsf = av_bsf_get_by_name(bsf_name);
        if (bsf && av_bsf_alloc(bsf, &s->video_bsf) == 0) {
            avcodec_parameters_copy(s->video_bsf->par_in, cp);
            s->video_bsf->time_base_in = s->fmt_ctx->streams[streamIndex]->time_base;
            if (av_bsf_init(s->video_bsf) < 0) {
                av_bsf_free(&s->video_bsf);
            }
        }
    }
    pthread_mutex_unlock(&s->lock);
    return JNI_TRUE;
}

JNIEXPORT jbyteArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeGetVideoAnnexBCsd(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !s->fmt_ctx) {
        return NULL;
    }
    pthread_mutex_lock(&s->lock);
    jbyteArray out = NULL;
    const uint8_t *data = NULL;
    int size = 0;
    if (s->video_annexb_csd && s->video_annexb_csd_size > 0) {
        data = s->video_annexb_csd;
        size = s->video_annexb_csd_size;
    } else if (s->video_stream_index >= 0 && s->video_stream_index < s->lane_count) {
        AVCodecParameters *cp = s->fmt_ctx->streams[s->video_stream_index]->codecpar;
        if (is_annexb_prefix(cp->extradata, cp->extradata_size)) {
            data = cp->extradata;
            size = cp->extradata_size;
        }
    }
    if (data && size > 0) {
        out = (*env)->NewByteArray(env, size);
        if (out) {
            (*env)->SetByteArrayRegion(env, out, 0, size, (const jbyte *)data);
        }
    }
    pthread_mutex_unlock(&s->lock);
    return out;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeSelectAudioStream(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex,
    jint maxChannels,
    jlong minPtsUs
) {
    (void)env;
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !s->fmt_ctx) {
        return 0;
    }
    pthread_mutex_lock(&s->lock);
    if (s->audio_stream_index >= 0 && s->audio_stream_index < s->lane_count) {
        s->lanes[s->audio_stream_index].subscribed = false;
        lane_clear(&s->lanes[s->audio_stream_index]);
    }
    destroy_audio_decoder_locked(s);
    s->audio_stream_index = -1;
    if (streamIndex < 0 || streamIndex >= s->lane_count) {
        pthread_mutex_unlock(&s->lock);
        return 0;
    }
    AVStream *st = s->fmt_ctx->streams[streamIndex];
    const AVCodec *codec = avcodec_find_decoder(st->codecpar->codec_id);
    if (!codec) {
        snprintf(s->last_error, sizeof(s->last_error), "audio decoder not found for codec %d", st->codecpar->codec_id);
        pthread_mutex_unlock(&s->lock);
        return 0;
    }
    AVCodecContext *dec = avcodec_alloc_context3(codec);
    if (!dec) {
        pthread_mutex_unlock(&s->lock);
        return 0;
    }
    if (avcodec_parameters_to_context(dec, st->codecpar) < 0 || avcodec_open2(dec, codec, NULL) < 0) {
        avcodec_free_context(&dec);
        pthread_mutex_unlock(&s->lock);
        return 0;
    }
    int src_rate = dec->sample_rate > 0 ? dec->sample_rate : 48000;
    int out_rate = src_rate;
    if (out_rate < 8000) out_rate = 48000;
    if (out_rate > 192000) out_rate = 48000;

    int src_ch = dec->ch_layout.nb_channels > 0 ? dec->ch_layout.nb_channels : 2;
    int cap_ch = (maxChannels > 0 && maxChannels <= 8) ? maxChannels : 8;
    int out_ch = src_ch <= cap_ch ? src_ch : cap_ch;
    if (out_ch != 1 && out_ch != 2 && out_ch != 6 && out_ch != 8) {
        out_ch = out_ch > 6 ? 8 : (out_ch > 2 ? 6 : 2);
    }

    av_channel_layout_default(&s->audio_out_layout, out_ch);
    AVChannelLayout in_layout;
    if (dec->ch_layout.nb_channels > 0) {
        av_channel_layout_copy(&in_layout, &dec->ch_layout);
    } else {
        av_channel_layout_default(&in_layout, src_ch);
    }

    SwrContext *swr = NULL;
    int swr_ret = swr_alloc_set_opts2(
        &swr,
        &s->audio_out_layout,
        AV_SAMPLE_FMT_FLT,
        out_rate,
        &in_layout,
        dec->sample_fmt,
        src_rate,
        0,
        NULL
    );
    av_channel_layout_uninit(&in_layout);
    if (swr_ret < 0 || !swr || swr_init(swr) < 0) {
        if (swr) swr_free(&swr);
        avcodec_free_context(&dec);
        av_channel_layout_uninit(&s->audio_out_layout);
        pthread_mutex_unlock(&s->lock);
        return 0;
    }
    s->audio_decoder = dec;
    s->audio_swr = swr;
    s->audio_frame = av_frame_alloc();
    s->audio_out_sample_rate = out_rate;
    s->audio_out_channels = out_ch;
    s->audio_stream_index = streamIndex;

    EnchronStreamLane *lane = &s->lanes[streamIndex];
    lane_clear(lane);
    lane->subscribed = true;
    lane->owner_token = ++s->next_token;
    lane->min_pts_us = (minPtsUs >= 0) ? (int64_t)minPtsUs : INT64_MIN;
    uint64_t token = lane->owner_token;
    pthread_mutex_unlock(&s->lock);
    return (jlong)token;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeTakeOverSubtitleStream(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex,
    jlong minPtsUs
) {
    (void)env;
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !s->fmt_ctx) {
        return 0;
    }
    pthread_mutex_lock(&s->lock);
    if (s->subtitle_stream_index >= 0 && s->subtitle_stream_index < s->lane_count) {
        s->lanes[s->subtitle_stream_index].subscribed = false;
        lane_clear(&s->lanes[s->subtitle_stream_index]);
    }
    s->subtitle_stream_index = -1;
    if (streamIndex < 0 || streamIndex >= s->lane_count) {
        pthread_mutex_unlock(&s->lock);
        return 0;
    }
    EnchronStreamLane *lane = &s->lanes[streamIndex];
    lane_clear(lane);
    lane->subscribed = true;
    lane->owner_token = ++s->next_token;
    lane->min_pts_us = (minPtsUs >= 0) ? (int64_t)minPtsUs : INT64_MIN;
    s->subtitle_stream_index = streamIndex;
    lane_replay_history(lane, s->epoch, false, 0);
    uint64_t token = lane->owner_token;
    pthread_mutex_unlock(&s->lock);
    return (jlong)token;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeReleaseStream(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jint streamIndex,
    jlong token
) {
    (void)env;
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || streamIndex < 0 || streamIndex >= s->lane_count) {
        return;
    }
    pthread_mutex_lock(&s->lock);
    EnchronStreamLane *lane = &s->lanes[streamIndex];
    if (lane->owner_token == (uint64_t)token) {
        lane->subscribed = false;
        lane->owner_token = 0;
        lane_clear(lane);
        if (s->subtitle_stream_index == streamIndex) {
            s->subtitle_stream_index = -1;
        }
        if (s->audio_stream_index == streamIndex) {
            destroy_audio_decoder_locked(s);
            s->audio_stream_index = -1;
        }
    }
    pthread_mutex_unlock(&s->lock);
}

JNIEXPORT jboolean JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeSeek(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jlong targetUs,
    jlong newEpoch
) {
    (void)env;
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !s->fmt_ctx) {
        return JNI_FALSE;
    }
    pthread_mutex_lock(&s->lock);
    for (int i = 0; i < s->lane_count; ++i) {
        lane_clear(&s->lanes[i]);
        s->lanes[i].min_pts_us = INT64_MIN;
    }
    if (s->video_bsf) {
        av_bsf_flush(s->video_bsf);
    }
    if (s->audio_decoder) {
        avcodec_flush_buffers(s->audio_decoder);
    }
    int64_t seek_ts = (int64_t)targetUs;
    if (s->fmt_ctx->start_time != AV_NOPTS_VALUE) {
        seek_ts += s->fmt_ctx->start_time;
    }
    int ret = av_seek_frame(s->fmt_ctx, -1, seek_ts, AVSEEK_FLAG_BACKWARD);
    if (ret < 0) {
        ret = avformat_seek_file(s->fmt_ctx, -1, INT64_MIN, seek_ts, seek_ts, 0);
    }
    s->eof_reached = false;
    s->epoch = (int64_t)newEpoch;
    if (s->subtitle_stream_index >= 0 && s->subtitle_stream_index < s->lane_count) {
        lane_replay_history(&s->lanes[s->subtitle_stream_index], s->epoch, true, (int64_t)targetUs);
    }
    pthread_mutex_unlock(&s->lock);
    return ret >= 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeReadVideoPacket(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jobject directBuffer,
    jlongArray metaOut
) {
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !s->fmt_ctx || !directBuffer || !metaOut) {
        return -1;
    }
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, directBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, directBuffer);
    if (!dst || cap <= 0) {
        return -1;
    }
    jlong meta[7] = {0, 0, 0, 0, 0, s->epoch, 0};

    pthread_mutex_lock(&s->lock);
    if (s->video_stream_index < 0 || s->video_stream_index >= s->lane_count) {
        pthread_mutex_unlock(&s->lock);
        return -1;
    }
    int pump_ret = pump_until_lane_has_packet_locked(s, s->video_stream_index);
    if (pump_ret == AVERROR_EOF) {
        meta[6] = 1;
        pthread_mutex_unlock(&s->lock);
        (*env)->SetLongArrayRegion(env, metaOut, 0, 7, meta);
        return 1;
    }
    if (pump_ret < 0) {
        meta[6] = -1;
        pthread_mutex_unlock(&s->lock);
        (*env)->SetLongArrayRegion(env, metaOut, 0, 7, meta);
        return -1;
    }
    EnchronPktNode *peek = s->lanes[s->video_stream_index].head;
    if (!peek || !peek->pkt) {
        pthread_mutex_unlock(&s->lock);
        return -1;
    }
    int worst_size = peek->pkt->size + s->video_annexb_csd_size + 4096;
    if (worst_size > (int)cap) {
        meta[0] = worst_size;
        meta[6] = -2;
        pthread_mutex_unlock(&s->lock);
        (*env)->SetLongArrayRegion(env, metaOut, 0, 7, meta);
        return -2;
    }
    EnchronPktNode *node = lane_pop(&s->lanes[s->video_stream_index]);
    if (!node || !node->pkt) {
        pthread_mutex_unlock(&s->lock);
        return -1;
    }

    AVPacket *out_pkt = node->pkt;
    AVPacket *filtered = NULL;
    bool is_key = (out_pkt->flags & AV_PKT_FLAG_KEY) != 0;
    int status = 0;
    int copy_size = 0;
    if (s->video_bsf) {
        if (av_bsf_send_packet(s->video_bsf, node->pkt) == 0) {
            filtered = av_packet_alloc();
            if (filtered && av_bsf_receive_packet(s->video_bsf, filtered) == 0) {
                out_pkt = filtered;
                is_key = is_key || ((out_pkt->flags & AV_PKT_FLAG_KEY) != 0);
            } else {
                av_packet_free(&filtered);
                filtered = NULL;
            }
        }
        copy_size = out_pkt->size;
        if (copy_size > (int)cap) {
            meta[0] = copy_size;
            meta[6] = -2;
            status = -2;
        } else if (copy_size > 0) {
            memcpy(dst, out_pkt->data, (size_t)copy_size);
        }
    } else if (s->video_nal_length_size > 0) {
        int conv = convert_length_prefixed_to_annexb(
            s,
            out_pkt->data,
            out_pkt->size,
            is_key,
            dst,
            (int)cap
        );
        if (conv < 0) {
            meta[0] = -conv;
            meta[6] = -2;
            status = -2;
        } else {
            copy_size = conv;
        }
    } else {
        copy_size = out_pkt->size;
        if (copy_size > (int)cap) {
            meta[0] = copy_size;
            meta[6] = -2;
            status = -2;
        } else if (copy_size > 0) {
            memcpy(dst, out_pkt->data, (size_t)copy_size);
        }
    }

    if (status == 0) {
        meta[0] = copy_size;
        meta[1] = node->pts_us != INT64_MIN ? node->pts_us : (node->dts_us != INT64_MIN ? node->dts_us : 0);
        meta[2] = node->dts_us != INT64_MIN ? node->dts_us : meta[1];
        meta[3] = node->duration_us;
        meta[4] = is_key ? 1 : 0;
        meta[5] = node->epoch;
        meta[6] = 0;
    }

    if (filtered) {
        av_packet_free(&filtered);
    }
    av_packet_free(&node->pkt);
    free(node);
    pthread_mutex_unlock(&s->lock);

    (*env)->SetLongArrayRegion(env, metaOut, 0, 7, meta);
    return status;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeDecodeAudioFrame(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jobject directBuffer,
    jlongArray metaOut
) {
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !s->fmt_ctx || !directBuffer || !metaOut) {
        return -1;
    }
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, directBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, directBuffer);
    if (!dst || cap <= 0) {
        return -1;
    }
    jlong meta[6] = {0, 0, 0, 0, s->epoch, 0};

    pthread_mutex_lock(&s->lock);
    if (s->audio_stream_index < 0 || !s->audio_decoder || !s->audio_swr || !s->audio_frame) {
        pthread_mutex_unlock(&s->lock);
        return -1;
    }

    int status = -1;
    int attempts = 0;
    while (attempts++ < 64) {
        int rcv = avcodec_receive_frame(s->audio_decoder, s->audio_frame);
        if (rcv == 0) {
            int max_out_samples = (int)(cap / (jlong)(sizeof(float) * s->audio_out_channels));
            uint8_t *out_planes[1] = { dst };
            int converted = swr_convert(
                s->audio_swr,
                out_planes,
                max_out_samples,
                (const uint8_t **)s->audio_frame->extended_data,
                s->audio_frame->nb_samples
            );
            int bytes_written = converted > 0 ? converted * s->audio_out_channels * (int)sizeof(float) : 0;
            AVRational tb = s->fmt_ctx->streams[s->audio_stream_index]->time_base;
            int64_t pts_us = rescale_to_us(s->audio_frame->best_effort_timestamp, tb);
            if (pts_us == INT64_MIN) {
                pts_us = 0;
            } else {
                int64_t start_us = session_start_time_us(s);
                if (start_us != 0) {
                    pts_us -= start_us;
                }
                if (pts_us < 0) {
                    pts_us = 0;
                }
            }
            av_frame_unref(s->audio_frame);
            meta[0] = bytes_written;
            meta[1] = pts_us;
            meta[2] = s->audio_out_sample_rate;
            meta[3] = s->audio_out_channels;
            meta[4] = s->epoch;
            meta[5] = 0;
            status = 0;
            break;
        }
        if (rcv == AVERROR_EOF) {
            meta[5] = 1;
            status = 1;
            break;
        }
        int pump_ret = pump_until_lane_has_packet_locked(s, s->audio_stream_index);
        if (pump_ret == AVERROR_EOF) {
            avcodec_send_packet(s->audio_decoder, NULL);
            continue;
        }
        if (pump_ret < 0) {
            meta[5] = -1;
            status = -1;
            break;
        }
        EnchronPktNode *node = lane_pop(&s->lanes[s->audio_stream_index]);
        if (!node || !node->pkt) {
            continue;
        }
        avcodec_send_packet(s->audio_decoder, node->pkt);
        av_packet_free(&node->pkt);
        free(node);
    }
    pthread_mutex_unlock(&s->lock);

    (*env)->SetLongArrayRegion(env, metaOut, 0, 6, meta);
    return status;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativePollSubtitlePacket(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jobject directBuffer,
    jlongArray metaOut
) {
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    if (!s || !directBuffer || !metaOut) {
        return -1;
    }
    uint8_t *dst = (uint8_t *)(*env)->GetDirectBufferAddress(env, directBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, directBuffer);
    if (!dst || cap <= 0) {
        return -1;
    }
    jlong meta[6] = {0, 0, 0, -1, s->epoch, 0};

    pthread_mutex_lock(&s->lock);
    if (s->subtitle_stream_index < 0 || s->subtitle_stream_index >= s->lane_count) {
        pthread_mutex_unlock(&s->lock);
        return 1;
    }
    EnchronPktNode *peek = s->lanes[s->subtitle_stream_index].head;
    if (!peek) {
        meta[5] = s->eof_reached ? 1 : 2;
        pthread_mutex_unlock(&s->lock);
        (*env)->SetLongArrayRegion(env, metaOut, 0, 6, meta);
        return (jint)meta[5];
    }
    int peek_size = peek->pkt ? peek->pkt->size : 0;
    if (peek_size > (int)cap) {
        meta[0] = peek_size;
        meta[5] = -2;
        pthread_mutex_unlock(&s->lock);
        (*env)->SetLongArrayRegion(env, metaOut, 0, 6, meta);
        return -2;
    }
    EnchronPktNode *node = lane_pop(&s->lanes[s->subtitle_stream_index]);
    if (!node || !node->pkt) {
        meta[5] = s->eof_reached ? 1 : 2;
        pthread_mutex_unlock(&s->lock);
        (*env)->SetLongArrayRegion(env, metaOut, 0, 6, meta);
        return (jint)meta[5];
    }
    int copy_size = node->pkt->size;
    if (copy_size > 0) {
        memcpy(dst, node->pkt->data, (size_t)copy_size);
    }
    meta[0] = copy_size;
    meta[1] = node->pts_us != INT64_MIN ? node->pts_us : 0;
    meta[2] = node->duration_us;
    meta[3] = s->subtitle_stream_index;
    meta[4] = node->epoch;
    meta[5] = 0;
    av_packet_free(&node->pkt);
    free(node);
    pthread_mutex_unlock(&s->lock);

    (*env)->SetLongArrayRegion(env, metaOut, 0, 6, meta);
    return 0;
}

JNIEXPORT jintArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeFfmpegBridge_nativeAudioOutputInfo(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)thiz;
    EnchronDemuxSession *s = (EnchronDemuxSession *)(intptr_t)handle;
    jint info[3] = {0, 0, -1};
    if (s) {
        pthread_mutex_lock(&s->lock);
        info[0] = s->audio_out_sample_rate;
        info[1] = s->audio_out_channels;
        info[2] = s->audio_stream_index;
        pthread_mutex_unlock(&s->lock);
    }
    jintArray arr = (*env)->NewIntArray(env, 3);
    if (arr) {
        (*env)->SetIntArrayRegion(env, arr, 0, 3, info);
    }
    return arr;
}
