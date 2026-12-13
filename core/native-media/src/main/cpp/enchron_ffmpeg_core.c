#include "enchron_ffmpeg_core.h"
#include "enchron_strbuf.h"
#include "enchron_trace.h"
#include "vendor/BluRayDiscBridge.h"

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

#define ENCHRON_AVIO_BUFFER_SIZE 262144
#define ENCHRON_MAX_QUEUE_PACKETS 512
#define ENCHRON_MAX_FORWARD_BYTES (64LL * 1024LL * 1024LL)
#define ENCHRON_MAX_SUBTITLE_HISTORY_PACKETS 2048
#define ENCHRON_MAX_SUBTITLE_HISTORY_BYTES (4LL * 1024LL * 1024LL)
#define ENCHRON_SUB_DEDUP_BUCKETS 4096

typedef struct EnchronPktNode {
    AVPacket *pkt;
    int64_t epoch;
    int64_t pts_us;
    int64_t dts_us;
    int64_t duration_us;
    int64_t file_pos;
    int pkt_size;
    struct EnchronPktNode *next;
    struct EnchronPktNode *hash_next;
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
    EnchronPktNode **history_buckets;
    uint64_t dropped_packets;
} EnchronStreamLane;

typedef struct EnchronAvioState {
    int posix_fd;
    bool owns_fd;
    PBBlurayReader *bluray_disc;
    int64_t pos;
    int64_t length;
    EnchronByteSourceVTable vt;
    atomic_bool interrupted;
} EnchronAvioState;

struct EnchronDemuxSession {
    pthread_mutex_t lock;
    AVFormatContext *fmt_ctx;
    AVIOContext *avio_ctx;
    uint8_t *avio_buf;
    EnchronAvioState *io_state;
    atomic_bool interrupted;
    bool eof_reached;
    int64_t epoch;
    uint64_t seek_count;
    uint64_t next_token;
    int lane_count;
    EnchronStreamLane *lanes;
    int video_stream_index;
    AVBSFContext *video_bsf;
    AVPacket *video_bsf_pending;
    bool video_bsf_eof_sent;
    int video_nal_length_size;
    uint8_t *video_annexb_csd;
    int video_annexb_csd_size;
    bool video_annexb_initialized;
    bool strip_hevc_rpu_el;
    bool strip_hevc_non_base_layers;
    int audio_stream_index;
    AVCodecContext *audio_decoder;
    SwrContext *audio_swr;
    AVFrame *audio_frame;
    int audio_out_sample_rate;
    int audio_out_channels;
    AVChannelLayout audio_out_layout;
    int subtitle_stream_index;
    char last_error[512];
};

static int64_t rescale_to_us(int64_t ts, AVRational tb) {
    if (ts == AV_NOPTS_VALUE || tb.num <= 0 || tb.den <= 0) {
        return INT64_MIN;
    }
    return av_rescale_q(ts, tb, (AVRational){1, 1000000});
}

static uint32_t subtitle_key_bucket(int64_t pts_us, int64_t dts_us, int size) {
    uint64_t h = (uint64_t)pts_us * 11400714819323198485ULL;
    h ^= (uint64_t)dts_us * 14029467366897019727ULL;
    h ^= (uint64_t)(uint32_t)size * 1609587929392839161ULL;
    h ^= h >> 33;
    return (uint32_t)(h & (ENCHRON_SUB_DEDUP_BUCKETS - 1));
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
    if (st->bluray_disc) {
        enchron_trace_begin("enchron.bluray.read");
        int got = PBBlurayRead(st->bluray_disc, buf, buf_size);
        enchron_trace_end();
        if (got == 0) {
            return AVERROR_EOF;
        }
        if (got < 0) {
            return atomic_load(&st->interrupted) ? AVERROR_EXIT : AVERROR(EIO);
        }
        st->pos += (int64_t)got;
        return got;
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
    if (st->vt.read_at) {
        if (st->vt.is_cancelled && st->vt.is_cancelled(st->vt.ctx)) {
            atomic_store(&st->interrupted, true);
            return AVERROR_EXIT;
        }
        int got = st->vt.read_at(st->vt.ctx, st->pos, buf, buf_size);
        if (got == 0) {
            return AVERROR_EOF;
        }
        if (got < 0) {
            return got == AVERROR_EXIT ? AVERROR_EXIT : AVERROR(EIO);
        }
        st->pos += (int64_t)got;
        return got;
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
    if (st->bluray_disc) {
        if ((uint64_t)target != PBBlurayTell(st->bluray_disc)) {
            enchron_trace_begin("enchron.bluray.read");
            int64_t landed = PBBluraySeekBytes(st->bluray_disc, (uint64_t)target);
            enchron_trace_end();
            if (landed < 0) {
                return AVERROR(EIO);
            }
            st->pos = landed;
            return landed;
        }
        st->pos = target;
        return target;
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
    if (!s || !s->fmt_ctx) {
        return 0;
    }
    if (s->io_state && s->io_state->bluray_disc) {
        return 0;
    }
    if (s->fmt_ctx->start_time == AV_NOPTS_VALUE) {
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
    if (lane->history_buckets) {
        free(lane->history_buckets);
        lane->history_buckets = NULL;
    }
}

static void lane_history_unlink_hash(EnchronStreamLane *lane, EnchronPktNode *target) {
    if (!lane->history_buckets || !target) {
        return;
    }
    uint32_t b = subtitle_key_bucket(target->pts_us, target->dts_us, target->pkt_size);
    EnchronPktNode **pp = &lane->history_buckets[b];
    while (*pp) {
        if (*pp == target) {
            *pp = target->hash_next;
            target->hash_next = NULL;
            return;
        }
        pp = &(*pp)->hash_next;
    }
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
    if (!lane->history_buckets) {
        lane->history_buckets = (EnchronPktNode **)calloc(ENCHRON_SUB_DEDUP_BUCKETS, sizeof(EnchronPktNode *));
    }
    uint32_t bucket = subtitle_key_bucket(pts_us, dts_us, pkt->size);
    if (lane->history_buckets) {
        for (EnchronPktNode *cur = lane->history_buckets[bucket]; cur != NULL; cur = cur->hash_next) {
            if (cur->pts_us == pts_us && cur->dts_us == dts_us && cur->pkt_size == pkt->size &&
                (pkt->pos < 0 || cur->file_pos == pkt->pos)) {
                return;
            }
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
        lane_history_unlink_hash(lane, old);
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
    node->file_pos = pkt->pos;
    node->pkt_size = pkt->size;
    if (lane->history_tail) {
        lane->history_tail->next = node;
    } else {
        lane->history_head = node;
    }
    lane->history_tail = node;
    if (lane->history_buckets) {
        node->hash_next = lane->history_buckets[bucket];
        lane->history_buckets[bucket] = node;
    }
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
    if (s->video_bsf_pending) {
        av_packet_free(&s->video_bsf_pending);
    }
    s->video_bsf_eof_sent = false;
    if (s->video_bsf) {
        av_bsf_free(&s->video_bsf);
    }
    if (s->video_annexb_csd) {
        free(s->video_annexb_csd);
        s->video_annexb_csd = NULL;
    }
    s->video_annexb_csd_size = 0;
    s->video_annexb_initialized = false;
    s->video_nal_length_size = 0;
}

static int pump_until_lane_has_packet_locked(EnchronDemuxSession *s, int target_stream) {
    if (target_stream < 0 || target_stream >= s->lane_count) {
        return AVERROR(EINVAL);
    }
    EnchronStreamLane *target = &s->lanes[target_stream];
    if (target->head) {
        return 0;
    }
    if (s->eof_reached) {
        return AVERROR_EOF;
    }
    enchron_trace_begin("enchron.ffmpeg.demux");
    int result = AVERROR(EAGAIN);
    int reads = 0;
    while (!target->head && !s->eof_reached && reads < 2048) {
        if (atomic_load(&s->interrupted)) {
            result = AVERROR_EXIT;
            goto done;
        }
        AVPacket *pkt = av_packet_alloc();
        if (!pkt) {
            result = AVERROR(ENOMEM);
            goto done;
        }
        int ret = av_read_frame(s->fmt_ctx, pkt);
        reads++;
        if (ret < 0) {
            av_packet_free(&pkt);
            if (ret == AVERROR_EOF) {
                s->eof_reached = true;
                result = AVERROR_EOF;
                goto done;
            }
            result = ret;
            goto done;
        }
        PBBlurayReader *disc = s->io_state ? s->io_state->bluray_disc : NULL;
        if (disc && pkt->pos >= 0 && pkt->stream_index >= 0 && (unsigned int)pkt->stream_index < s->fmt_ctx->nb_streams) {
            PBBlurayClipInfo clip;
            uint32_t clip_count = PBBlurayReaderClipCount(disc);
            uint32_t clip_idx = 0;
            for (; clip_idx < clip_count; ++clip_idx) {
                if (PBBlurayReaderClipAt(disc, clip_idx, &clip) &&
                    (uint64_t)pkt->pos >= clip.byteStart &&
                    (uint64_t)pkt->pos < clip.byteEnd) {
                    break;
                }
            }
            if (clip_idx < clip_count) {
                AVStream *src_stream = s->fmt_ctx->streams[pkt->stream_index];
                if (src_stream->codecpar->codec_type == AVMEDIA_TYPE_AUDIO &&
                    pkt->pts != AV_NOPTS_VALUE &&
                    av_compare_ts(
                        pkt->pts,
                        src_stream->time_base,
                        (int64_t)clip.outTime90k,
                        (AVRational){1, 90000}
                    ) >= 0) {
                    av_packet_free(&pkt);
                    continue;
                }
                int64_t ts_offset = av_rescale_q(
                    (int64_t)clip.startTime90k - (int64_t)clip.inTime90k,
                    (AVRational){1, 90000},
                    src_stream->time_base
                );
                if (pkt->pts != AV_NOPTS_VALUE) pkt->pts += ts_offset;
                if (pkt->dts != AV_NOPTS_VALUE) pkt->dts += ts_offset;
                for (uint32_t ord = 0; ord < clip.streamCount; ++ord) {
                    PBBlurayStreamInfo cur_si;
                    PBBlurayStreamInfo first_si;
                    if (!PBBlurayReaderStreamAt(disc, clip_idx, ord, &cur_si) ||
                        cur_si.pid != src_stream->id ||
                        !PBBlurayReaderStreamAt(disc, 0, ord, &first_si) ||
                        first_si.kind != cur_si.kind ||
                        first_si.codingType != cur_si.codingType) {
                        continue;
                    }
                    for (unsigned int s_idx = 0; s_idx < s->fmt_ctx->nb_streams; ++s_idx) {
                        if (s->fmt_ctx->streams[s_idx]->id == first_si.pid) {
                            av_packet_rescale_ts(pkt, src_stream->time_base, s->fmt_ctx->streams[s_idx]->time_base);
                            pkt->stream_index = (int)s_idx;
                            break;
                        }
                    }
                    break;
                }
            }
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
    result = target->head ? 0 : (s->eof_reached ? AVERROR_EOF : AVERROR(EAGAIN));
done:
    enchron_trace_end();
    return result;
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

static void normalize_mov_codec_ids(AVFormatContext *fc) {
    if (!fc) {
        return;
    }
    for (unsigned int i = 0; i < fc->nb_streams; ++i) {
        AVCodecParameters *cp = fc->streams[i]->codecpar;
        if (cp->codec_type == AVMEDIA_TYPE_VIDEO &&
            cp->codec_id == AV_CODEC_ID_NONE &&
            cp->codec_tag == MKTAG('d', 'a', 'v', '1')) {
            cp->codec_id = AV_CODEC_ID_AV1;
        }
    }
}

static bool video_extradata_is_usable_for_fast_open(const AVCodecParameters *cp) {
    if (!cp || !cp->extradata || cp->extradata_size <= 0) {
        return false;
    }
    const uint8_t *ex = cp->extradata;
    int ex_size = cp->extradata_size;
    switch (cp->codec_id) {
        case AV_CODEC_ID_HEVC:
            if (ex[0] != 1) {
                return true;
            }
            return ex_size >= 23 && ex[22] != 0;
        case AV_CODEC_ID_H264:
            if (ex[0] != 1) {
                return true;
            }
            return ex_size >= 6 && (ex[5] & 0x1F) != 0;
        case AV_CODEC_ID_AV1:
            return ex_size >= 4 && (ex[0] & 0x80) != 0 && (ex[0] & 0x7F) == 1;
        default:
            return true;
    }
}

static bool mov_stream_table_is_qualified(const AVFormatContext *fc) {
    if (!fc || !fc->iformat || !fc->iformat->name || strstr(fc->iformat->name, "mov") == NULL) {
        return false;
    }
    bool has_video = false;
    bool has_duration = (fc->duration != AV_NOPTS_VALUE && fc->duration > 0);
    for (unsigned int i = 0; i < fc->nb_streams; ++i) {
        const AVStream *st = fc->streams[i];
        const AVCodecParameters *cp = st->codecpar;
        if (st->duration != AV_NOPTS_VALUE && st->duration > 0) {
            has_duration = true;
        }
        if (cp->codec_type == AVMEDIA_TYPE_VIDEO) {
            has_video = true;
            if (cp->codec_id == AV_CODEC_ID_NONE || cp->width <= 0 || cp->height <= 0) {
                return false;
            }
            if (!video_extradata_is_usable_for_fast_open(cp)) {
                return false;
            }
        } else if (cp->codec_type == AVMEDIA_TYPE_AUDIO) {
            if (cp->codec_id == AV_CODEC_ID_NONE ||
                cp->sample_rate <= 0 ||
                cp->ch_layout.nb_channels <= 0) {
                return false;
            }
        }
    }
    return has_video && has_duration;
}

static bool init_session_format(EnchronDemuxSession *s, const char *path_or_null) {
    s->fmt_ctx = avformat_alloc_context();
    if (!s->fmt_ctx) {
        snprintf(s->last_error, sizeof(s->last_error), "avformat_alloc_context failed");
        return false;
    }
    s->fmt_ctx->interrupt_callback.callback = avio_interrupt_cb;
    s->fmt_ctx->interrupt_callback.opaque = s;
    s->fmt_ctx->probesize = 4 * 1024 * 1024;
    s->fmt_ctx->max_analyze_duration = 2 * AV_TIME_BASE;
    if (s->avio_ctx) {
        s->fmt_ctx->pb = s->avio_ctx;
        s->fmt_ctx->flags |= AVFMT_FLAG_CUSTOM_IO;
    }
    int ret = avformat_open_input(&s->fmt_ctx, path_or_null, NULL, NULL);
    if (ret < 0) {
        av_strerror(ret, s->last_error, sizeof(s->last_error));
        return false;
    }
    normalize_mov_codec_ids(s->fmt_ctx);
    if (mov_stream_table_is_qualified(s->fmt_ctx)) {
        s->fmt_ctx->probesize = 262144;
        s->fmt_ctx->max_analyze_duration = AV_TIME_BASE / 4;
    }
    ret = avformat_find_stream_info(s->fmt_ctx, NULL);
    if (ret < 0) {
        av_strerror(ret, s->last_error, sizeof(s->last_error));
        return false;
    }
    normalize_mov_codec_ids(s->fmt_ctx);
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

EnchronDemuxSession *enchron_demux_open_path(const char *path) {
    if (!path) {
        return NULL;
    }
    EnchronDemuxSession *s = alloc_session();
    if (!s) {
        return NULL;
    }
    if (!init_session_format(s, path)) {
        enchron_demux_close(s);
        return NULL;
    }
    return s;
}

EnchronDemuxSession *enchron_demux_open_fd(int fd, int64_t declared_length) {
    int dup_fd = dup(fd);
    if (dup_fd < 0) {
        return NULL;
    }
    int64_t length = declared_length;
    if (length < 0) {
        struct stat st;
        if (fstat(dup_fd, &st) == 0 && S_ISREG(st.st_mode)) {
            length = (int64_t)st.st_size;
        }
    }
    EnchronDemuxSession *s = alloc_session();
    if (!s) {
        close(dup_fd);
        return NULL;
    }
    EnchronAvioState *io = (EnchronAvioState *)calloc(1, sizeof(EnchronAvioState));
    if (!io) {
        close(dup_fd);
        enchron_demux_close(s);
        return NULL;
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
    if (!s->avio_ctx || !init_session_format(s, NULL)) {
        enchron_demux_close(s);
        return NULL;
    }
    return s;
}

EnchronDemuxSession *enchron_demux_open_custom(EnchronByteSourceVTable vt, int64_t declared_length) {
    if (!vt.read_at) {
        if (vt.destroy) vt.destroy(vt.ctx);
        return NULL;
    }
    EnchronDemuxSession *s = alloc_session();
    if (!s) {
        if (vt.destroy) vt.destroy(vt.ctx);
        return NULL;
    }
    EnchronAvioState *io = (EnchronAvioState *)calloc(1, sizeof(EnchronAvioState));
    if (!io) {
        if (vt.destroy) vt.destroy(vt.ctx);
        enchron_demux_close(s);
        return NULL;
    }
    io->posix_fd = -1;
    io->owns_fd = false;
    io->pos = 0;
    io->length = declared_length;
    io->vt = vt;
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
    if (!s->avio_ctx || !init_session_format(s, NULL)) {
        enchron_demux_close(s);
        return NULL;
    }
    return s;
}

EnchronDemuxSession *enchron_demux_open_bluray_path(const char *path, uint32_t playlist_id) {
    if (!path) {
        return NULL;
    }
    char err[256] = {0};
    PBBlurayReader *disc = PBBlurayOpen(path, playlist_id, err, sizeof(err));
    if (!disc) {
        return NULL;
    }
    EnchronDemuxSession *s = alloc_session();
    if (!s) {
        PBBlurayClose(disc);
        return NULL;
    }
    EnchronAvioState *io = (EnchronAvioState *)calloc(1, sizeof(EnchronAvioState));
    if (!io) {
        PBBlurayClose(disc);
        enchron_demux_close(s);
        return NULL;
    }
    io->posix_fd = -1;
    io->owns_fd = false;
    io->bluray_disc = disc;
    io->pos = 0;
    io->length = (int64_t)PBBluraySize(disc);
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
    if (!s->avio_ctx || !init_session_format(s, NULL)) {
        enchron_demux_close(s);
        return NULL;
    }
    return s;
}

void enchron_demux_interrupt(EnchronDemuxSession *s) {
    if (!s) {
        return;
    }
    atomic_store(&s->interrupted, true);
    if (s->io_state) {
        atomic_store(&s->io_state->interrupted, true);
        if (s->io_state->bluray_disc) {
            PBBlurayReaderSetInterrupted(s->io_state->bluray_disc, true);
        }
    }
}

void enchron_demux_close(EnchronDemuxSession *s) {
    if (!s) {
        return;
    }
    atomic_store(&s->interrupted, true);
    if (s->io_state) {
        atomic_store(&s->io_state->interrupted, true);
        if (s->io_state->bluray_disc) {
            PBBlurayReaderSetInterrupted(s->io_state->bluray_disc, true);
        }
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
        if (s->io_state->bluray_disc) {
            PBBlurayClose(s->io_state->bluray_disc);
            s->io_state->bluray_disc = NULL;
        }
        if (s->io_state->owns_fd && s->io_state->posix_fd >= 0) {
            close(s->io_state->posix_fd);
        }
        if (s->io_state->vt.destroy) {
            s->io_state->vt.destroy(s->io_state->vt.ctx);
        }
        free(s->io_state);
        s->io_state = NULL;
    }
    pthread_mutex_unlock(&s->lock);
    pthread_mutex_destroy(&s->lock);
    free(s);
}

typedef struct EnchronDoviInfo {
    int profile;
    int level;
    int compat_id;
    bool el_present;
    bool rpu_present;
    bool bl_present;
} EnchronDoviInfo;

static bool extract_dovi_conf_from_stream(
    const AVStream *st,
    EnchronDoviInfo *out
) {
    if (!st || !st->codecpar || st->codecpar->codec_type != AVMEDIA_TYPE_VIDEO || !out) {
        return false;
    }
    const AVPacketSideData *sd = av_packet_side_data_get(
        st->codecpar->coded_side_data,
        st->codecpar->nb_coded_side_data,
        AV_PKT_DATA_DOVI_CONF
    );
    if (!sd || sd->size < sizeof(AVDOVIDecoderConfigurationRecord)) {
        return false;
    }
    const AVDOVIDecoderConfigurationRecord *dovi =
        (const AVDOVIDecoderConfigurationRecord *)sd->data;
    out->profile = (int)dovi->dv_profile;
    out->level = (int)dovi->dv_level;
    out->compat_id = (int)dovi->dv_bl_signal_compatibility_id;
    out->el_present = dovi->el_present_flag != 0;
    out->rpu_present = dovi->rpu_present_flag != 0;
    out->bl_present = dovi->bl_present_flag != 0;
    return true;
}

static void format_codec_tag(uint32_t tag, char out[5]) {
    out[0] = '\0';
    if (tag == 0) {
        return;
    }
    unsigned char b[4] = {
        (unsigned char)(tag & 0xFFU),
        (unsigned char)((tag >> 8) & 0xFFU),
        (unsigned char)((tag >> 16) & 0xFFU),
        (unsigned char)((tag >> 24) & 0xFFU)
    };
    for (int i = 0; i < 4; ++i) {
        if (b[i] < 0x20U || b[i] > 0x7EU) {
            return;
        }
    }
    out[0] = (char)b[0];
    out[1] = (char)b[1];
    out[2] = (char)b[2];
    out[3] = (char)b[3];
    out[4] = '\0';
}

char *enchron_demux_probe_json_alloc(EnchronDemuxSession *s) {
    if (!s || !s->fmt_ctx) {
        return strdup("{}");
    }
    pthread_mutex_lock(&s->lock);
    AVFormatContext *fc = s->fmt_ctx;
    EnchronDoviInfo dovi_info = {
        .profile = -1,
        .level = 0,
        .compat_id = 0,
        .el_present = false,
        .rpu_present = false,
        .bl_present = true
    };

    bool found_dovi = false;
    if (s->video_stream_index >= 0 && (unsigned int)s->video_stream_index < fc->nb_streams) {
        found_dovi = extract_dovi_conf_from_stream(
            fc->streams[s->video_stream_index],
            &dovi_info
        );
    }
    if (!found_dovi) {
        for (unsigned int i = 0; i < fc->nb_streams; ++i) {
            if ((int)i == s->video_stream_index) {
                continue;
            }
            EnchronDoviInfo candidate;
            if (extract_dovi_conf_from_stream(fc->streams[i], &candidate) && !candidate.bl_present) {
                dovi_info = candidate;
                break;
            }
        }
    }

    int64_t dur_us = (fc->duration != AV_NOPTS_VALUE && fc->duration > 0) ? fc->duration : 0;
    int64_t start_us = (fc->start_time != AV_NOPTS_VALUE) ? fc->start_time : 0;
    if (s->io_state && s->io_state->bluray_disc) {
        uint64_t bd_dur90k = PBBlurayDuration(s->io_state->bluray_disc);
        if (bd_dur90k > 0) {
            dur_us = av_rescale_q((int64_t)bd_dur90k, (AVRational){1, 90000}, AV_TIME_BASE_Q);
        }
        start_us = 0;
    }

    EnchronStrBuf sb;
    enchron_sb_init(&sb);
    enchron_sb_append(&sb, "{");
    enchron_sb_append(&sb, "\"containerFormat\":");
    enchron_sb_append_json_str(&sb, (fc->iformat && fc->iformat->name) ? fc->iformat->name : "unknown");
    enchron_sb_append_fmt(&sb, ",\"durationUs\":%lld", (long long)dur_us);
    enchron_sb_append_fmt(&sb, ",\"startTimeUs\":%lld", (long long)start_us);
    enchron_sb_append_fmt(&sb, ",\"dolbyVisionProfile\":%d", dovi_info.profile);
    enchron_sb_append_fmt(&sb, ",\"dolbyVisionLevel\":%d", dovi_info.level);
    enchron_sb_append_fmt(&sb, ",\"dolbyVisionCrossCompatibilityId\":%d", dovi_info.compat_id);
    enchron_sb_append_fmt(&sb, ",\"dolbyVisionHasEnhancementLayer\":%s", dovi_info.el_present ? "true" : "false");
    enchron_sb_append_fmt(&sb, ",\"dolbyVisionRpuPresent\":%s", dovi_info.rpu_present ? "true" : "false");
    enchron_sb_append_fmt(&sb, ",\"dolbyVisionBlPresent\":%s", dovi_info.bl_present ? "true" : "false");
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
        int sar_num = 1;
        int sar_den = 1;
        if (cp->codec_type == AVMEDIA_TYPE_VIDEO) {
            AVRational sar = av_guess_sample_aspect_ratio(fc, st, NULL);
            if (sar.num > 0 && sar.den > 0) {
                sar_num = sar.num;
                sar_den = sar.den;
            }
        }

        enchron_sb_append(&sb, "{");
        enchron_sb_append_fmt(&sb, "\"index\":%d", (int)i);
        enchron_sb_append_fmt(&sb, ",\"id\":%d", st->id);
        enchron_sb_append(&sb, ",\"category\":");
        enchron_sb_append_json_str(&sb, stream_category_name(cp->codec_type));
        enchron_sb_append_fmt(&sb, ",\"codecId\":%d", (int)cp->codec_id);
        enchron_sb_append(&sb, ",\"codecName\":");
        enchron_sb_append_json_str(&sb, codec_name ? codec_name : "unknown");
        char codec_tag_str[5];
        format_codec_tag(cp->codec_tag, codec_tag_str);
        enchron_sb_append(&sb, ",\"codecTag\":");
        enchron_sb_append_json_str(&sb, codec_tag_str);
        enchron_sb_append_fmt(&sb, ",\"disposition\":%d", st->disposition);
        enchron_sb_append_fmt(&sb, ",\"width\":%d", cp->width);
        enchron_sb_append_fmt(&sb, ",\"height\":%d", cp->height);
        enchron_sb_append_fmt(&sb, ",\"sarNum\":%d,\"sarDen\":%d", sar_num, sar_den);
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
    return sb.data;
}

uint8_t *enchron_demux_copy_stream_extradata_alloc(EnchronDemuxSession *s, int stream_index, int *size_out) {
    if (size_out) *size_out = 0;
    if (!s || !s->fmt_ctx) {
        return NULL;
    }
    pthread_mutex_lock(&s->lock);
    uint8_t *out = NULL;
    if (stream_index >= 0 && (unsigned int)stream_index < s->fmt_ctx->nb_streams) {
        AVCodecParameters *cp = s->fmt_ctx->streams[stream_index]->codecpar;
        if (cp->extradata && cp->extradata_size > 0) {
            out = (uint8_t *)malloc((size_t)cp->extradata_size);
            if (out) {
                memcpy(out, cp->extradata, (size_t)cp->extradata_size);
                if (size_out) *size_out = cp->extradata_size;
            }
        }
    }
    pthread_mutex_unlock(&s->lock);
    return out;
}

static int find_annexb_start_code(const uint8_t *buf, int start, int len, int *sc_len_out) {
    int k = start;
    while (k + 2 < len) {
        uint8_t b2 = buf[k + 2];
        if (b2 > 1) {
            k += 3;
            continue;
        }
        if (buf[k] == 0 && buf[k + 1] == 0) {
            if (b2 == 1) {
                *sc_len_out = 3;
                return k;
            }
            if (b2 == 0 && k + 3 < len && buf[k + 3] == 1) {
                *sc_len_out = 4;
                return k;
            }
        }
        k += 1;
    }
    *sc_len_out = 0;
    return len;
}

int enchron_strip_hevc_non_base_annexb(
    uint8_t *buf,
    int len,
    bool strip_rpu_el,
    bool strip_non_base_layers
) {
    if (!buf || len <= 0) {
        return 0;
    }
    if (!strip_rpu_el && !strip_non_base_layers) {
        return len;
    }
    int sc_len = 0;
    int sc_pos = find_annexb_start_code(buf, 0, len, &sc_len);
    if (sc_pos >= len || sc_len == 0) {
        return len;
    }
    int write_pos = 0;
    while (sc_pos < len && sc_len > 0) {
        int nal_hdr = sc_pos + sc_len;
        int next_sc_len = 0;
        int next_sc_pos = find_annexb_start_code(buf, nal_hdr, len, &next_sc_len);
        int payload_len = next_sc_pos - nal_hdr;
        bool drop = false;
        if (payload_len >= 2) {
            uint8_t h0 = buf[nal_hdr];
            uint8_t h1 = buf[nal_hdr + 1];
            int nal_type = (h0 >> 1) & 0x3F;
            int layer_id = ((h0 & 0x01) << 5) | ((h1 >> 3) & 0x1F);
            if ((strip_non_base_layers && layer_id > 0) ||
                (strip_rpu_el && (nal_type == 62 || nal_type == 63))) {
                drop = true;
            }
        }
        if (!drop) {
            int chunk_len = next_sc_pos - sc_pos;
            if (write_pos != sc_pos) {
                memmove(buf + write_pos, buf + sc_pos, (size_t)chunk_len);
            }
            write_pos += chunk_len;
        }
        sc_pos = next_sc_pos;
        sc_len = next_sc_len;
    }
    return write_pos;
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
    if (s->video_annexb_csd) {
        free(s->video_annexb_csd);
        s->video_annexb_csd = NULL;
    }
    s->video_annexb_csd_size = 0;
    s->video_annexb_initialized = true;
    if (!cp || !cp->extradata || cp->extradata_size < 4) {
        return;
    }
    const uint8_t *ex = cp->extradata;
    int ex_size = cp->extradata_size;
    if (is_annexb_prefix(ex, ex_size)) {
        s->video_annexb_csd = (uint8_t *)malloc((size_t)ex_size);
        if (s->video_annexb_csd) {
            memcpy(s->video_annexb_csd, ex, (size_t)ex_size);
            if (cp->codec_id == AV_CODEC_ID_HEVC) {
                s->video_annexb_csd_size = enchron_strip_hevc_non_base_annexb(
                    s->video_annexb_csd,
                    ex_size,
                    s->strip_hevc_rpu_el,
                    s->strip_hevc_non_base_layers
                );
            } else {
                s->video_annexb_csd_size = ex_size;
            }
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
        if (csd && csd_size > 0) {
            csd_size = enchron_strip_hevc_non_base_annexb(
                csd,
                csd_size,
                s->strip_hevc_rpu_el,
                s->strip_hevc_non_base_layers
            );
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

bool enchron_demux_select_video_stream(EnchronDemuxSession *s, int stream_index) {
    if (!s || !s->fmt_ctx || stream_index < 0 || stream_index >= s->lane_count) {
        return false;
    }
    pthread_mutex_lock(&s->lock);
    if (s->video_stream_index >= 0 && s->video_stream_index < s->lane_count) {
        s->lanes[s->video_stream_index].subscribed = false;
        lane_clear(&s->lanes[s->video_stream_index]);
    }
    destroy_video_bsf_locked(s);
    s->video_stream_index = stream_index;
    s->lanes[stream_index].subscribed = true;
    s->lanes[stream_index].owner_token = ++s->next_token;
    s->lanes[stream_index].min_pts_us = INT64_MIN;

    const AVCodecParameters *cp = s->fmt_ctx->streams[stream_index]->codecpar;
    init_video_annexb_converter_locked(s, cp);
    const char *bsf_name = NULL;
    if (needs_annexb_bsf(cp, &bsf_name)) {
        const AVBitStreamFilter *bsf = av_bsf_get_by_name(bsf_name);
        if (bsf && av_bsf_alloc(bsf, &s->video_bsf) == 0) {
            avcodec_parameters_copy(s->video_bsf->par_in, cp);
            s->video_bsf->time_base_in = s->fmt_ctx->streams[stream_index]->time_base;
            if (av_bsf_init(s->video_bsf) < 0) {
                av_bsf_free(&s->video_bsf);
            }
        }
    }
    pthread_mutex_unlock(&s->lock);
    return true;
}

void enchron_demux_set_hevc_strip_mode(EnchronDemuxSession *s, bool strip_rpu_el, bool strip_non_base_layers) {
    if (!s) {
        return;
    }
    pthread_mutex_lock(&s->lock);
    bool changed = (s->strip_hevc_rpu_el != strip_rpu_el) ||
                   (s->strip_hevc_non_base_layers != strip_non_base_layers);
    s->strip_hevc_rpu_el = strip_rpu_el;
    s->strip_hevc_non_base_layers = strip_non_base_layers;
    if (changed && s->video_annexb_initialized) {
        if (s->video_annexb_csd) {
            free(s->video_annexb_csd);
            s->video_annexb_csd = NULL;
        }
        s->video_annexb_csd_size = 0;
        if (s->fmt_ctx && s->video_stream_index >= 0 &&
            (unsigned int)s->video_stream_index < s->fmt_ctx->nb_streams) {
            init_video_annexb_converter_locked(
                s,
                s->fmt_ctx->streams[s->video_stream_index]->codecpar
            );
        }
    }
    pthread_mutex_unlock(&s->lock);
}

uint8_t *enchron_demux_copy_video_annexb_csd_alloc(EnchronDemuxSession *s, int *size_out) {
    if (size_out) *size_out = 0;
    if (!s || !s->fmt_ctx) {
        return NULL;
    }
    pthread_mutex_lock(&s->lock);
    const uint8_t *data = NULL;
    int size = 0;
    bool needs_hevc_strip = false;
    if (s->video_annexb_csd && s->video_annexb_csd_size > 0) {
        data = s->video_annexb_csd;
        size = s->video_annexb_csd_size;
    } else if (s->video_stream_index >= 0 && s->video_stream_index < s->lane_count) {
        AVCodecParameters *cp = s->fmt_ctx->streams[s->video_stream_index]->codecpar;
        if (is_annexb_prefix(cp->extradata, cp->extradata_size)) {
            data = cp->extradata;
            size = cp->extradata_size;
            needs_hevc_strip = (cp->codec_id == AV_CODEC_ID_HEVC);
        }
    }
    uint8_t *out = NULL;
    if (data && size > 0) {
        out = (uint8_t *)malloc((size_t)size);
        if (out) {
            memcpy(out, data, (size_t)size);
            if (needs_hevc_strip) {
                size = enchron_strip_hevc_non_base_annexb(
                    out,
                    size,
                    s->strip_hevc_rpu_el,
                    s->strip_hevc_non_base_layers
                );
            }
            if (size_out) *size_out = size;
        }
    }
    pthread_mutex_unlock(&s->lock);
    return out;
}

uint64_t enchron_demux_select_audio_stream(EnchronDemuxSession *s, int stream_index, int max_channels, int64_t min_pts_us) {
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
    if (stream_index < 0 || stream_index >= s->lane_count) {
        pthread_mutex_unlock(&s->lock);
        return 0;
    }
    AVStream *st = s->fmt_ctx->streams[stream_index];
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
    int cap_ch = (max_channels > 0 && max_channels <= 8) ? max_channels : 8;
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
    s->audio_stream_index = stream_index;

    EnchronStreamLane *lane = &s->lanes[stream_index];
    lane_clear(lane);
    lane->subscribed = true;
    lane->owner_token = ++s->next_token;
    lane->min_pts_us = (min_pts_us >= 0) ? min_pts_us : INT64_MIN;
    uint64_t token = lane->owner_token;
    pthread_mutex_unlock(&s->lock);
    return token;
}

uint64_t enchron_demux_take_over_subtitle_stream(EnchronDemuxSession *s, int stream_index, int64_t min_pts_us) {
    if (!s || !s->fmt_ctx) {
        return 0;
    }
    pthread_mutex_lock(&s->lock);
    if (s->subtitle_stream_index >= 0 && s->subtitle_stream_index < s->lane_count) {
        s->lanes[s->subtitle_stream_index].subscribed = false;
        lane_clear(&s->lanes[s->subtitle_stream_index]);
    }
    s->subtitle_stream_index = -1;
    if (stream_index < 0 || stream_index >= s->lane_count) {
        pthread_mutex_unlock(&s->lock);
        return 0;
    }
    EnchronStreamLane *lane = &s->lanes[stream_index];
    lane_clear(lane);
    lane->subscribed = true;
    lane->owner_token = ++s->next_token;
    lane->min_pts_us = (min_pts_us >= 0) ? min_pts_us : INT64_MIN;
    s->subtitle_stream_index = stream_index;
    lane_replay_history(lane, s->epoch, false, 0);
    uint64_t token = lane->owner_token;
    pthread_mutex_unlock(&s->lock);
    return token;
}

void enchron_demux_release_stream(EnchronDemuxSession *s, int stream_index, uint64_t token) {
    if (!s || stream_index < 0 || stream_index >= s->lane_count) {
        return;
    }
    pthread_mutex_lock(&s->lock);
    EnchronStreamLane *lane = &s->lanes[stream_index];
    if (lane->owner_token == token) {
        lane->subscribed = false;
        lane->owner_token = 0;
        lane_clear(lane);
        if (s->subtitle_stream_index == stream_index) {
            s->subtitle_stream_index = -1;
        }
        if (s->audio_stream_index == stream_index) {
            destroy_audio_decoder_locked(s);
            s->audio_stream_index = -1;
        }
    }
    pthread_mutex_unlock(&s->lock);
}

bool enchron_demux_seek(EnchronDemuxSession *s, int64_t target_us, int64_t new_epoch) {
    if (!s || !s->fmt_ctx) {
        return false;
    }
    enchron_trace_begin("enchron.ffmpeg.demux");
    pthread_mutex_lock(&s->lock);
    if (s->avio_ctx) {
        s->avio_ctx->eof_reached = 0;
        s->avio_ctx->error = 0;
    }
    for (int i = 0; i < s->lane_count; ++i) {
        lane_clear(&s->lanes[i]);
        s->lanes[i].min_pts_us = INT64_MIN;
    }
    if (s->video_bsf_pending) {
        av_packet_free(&s->video_bsf_pending);
    }
    s->video_bsf_eof_sent = false;
    if (s->video_bsf) {
        av_bsf_flush(s->video_bsf);
    }
    if (s->audio_decoder) {
        avcodec_flush_buffers(s->audio_decoder);
    }
    int64_t clamped_target_us = target_us < 0 ? 0 : target_us;
    int ret = -1;
    if (s->io_state && s->io_state->bluray_disc) {
        PBBlurayReader *disc = s->io_state->bluray_disc;
        uint64_t dur90k = PBBlurayDuration(disc);
        int64_t raw90k = av_rescale_q(clamped_target_us, AV_TIME_BASE_Q, (AVRational){1, 90000});
        uint64_t target90k = raw90k > 0 ? (uint64_t)raw90k : 0ULL;
        if (dur90k > 0 && target90k >= dur90k) {
            target90k = dur90k > 45000 ? (dur90k - 45000) : 0ULL;
        }
        enchron_trace_begin("enchron.bluray.read");
        int64_t byte_pos = PBBluraySeekTime(disc, target90k);
        enchron_trace_end();
        if (byte_pos >= 0 && s->fmt_ctx->pb) {
            s->io_state->pos = byte_pos;
            if (avio_seek(s->fmt_ctx->pb, byte_pos, SEEK_SET) >= 0) {
                avformat_flush(s->fmt_ctx);
                ret = 0;
            }
        }
    } else {
        int64_t seek_ts = clamped_target_us;
        if (s->fmt_ctx->start_time != AV_NOPTS_VALUE) {
            seek_ts += s->fmt_ctx->start_time;
        }
        if (s->video_stream_index >= 0 &&
            (unsigned int)s->video_stream_index < s->fmt_ctx->nb_streams) {
            AVStream *vst = s->fmt_ctx->streams[s->video_stream_index];
            if (vst && vst->time_base.num > 0 && vst->time_base.den > 0) {
                int64_t video_seek_ts = av_rescale_q(seek_ts, AV_TIME_BASE_Q, vst->time_base);
                if (s->fmt_ctx->start_time == AV_NOPTS_VALUE && vst->start_time != AV_NOPTS_VALUE) {
                    video_seek_ts += vst->start_time;
                }
                ret = av_seek_frame(
                    s->fmt_ctx,
                    s->video_stream_index,
                    video_seek_ts,
                    AVSEEK_FLAG_BACKWARD
                );
                if (ret < 0) {
                    ret = avformat_seek_file(
                        s->fmt_ctx,
                        s->video_stream_index,
                        INT64_MIN,
                        video_seek_ts,
                        video_seek_ts,
                        0
                    );
                }
            }
        }
        if (ret < 0) {
            ret = av_seek_frame(s->fmt_ctx, -1, seek_ts, AVSEEK_FLAG_BACKWARD);
        }
        if (ret < 0) {
            ret = avformat_seek_file(s->fmt_ctx, -1, INT64_MIN, seek_ts, seek_ts, 0);
        }
    }
    if (s->avio_ctx) {
        s->avio_ctx->eof_reached = 0;
        s->avio_ctx->error = 0;
    }
    s->eof_reached = false;
    s->epoch = new_epoch;
    if (ret >= 0) {
        s->seek_count++;
    }
    if (s->subtitle_stream_index >= 0 && s->subtitle_stream_index < s->lane_count) {
        lane_replay_history(&s->lanes[s->subtitle_stream_index], s->epoch, true, clamped_target_us);
    }
    pthread_mutex_unlock(&s->lock);
    enchron_trace_end();
    return ret >= 0;
}

int enchron_demux_read_video_packet(EnchronDemuxSession *s, uint8_t *dst, size_t cap, int64_t meta_out[7]) {
    if (!s || !s->fmt_ctx || !dst || cap == 0 || !meta_out) {
        return -1;
    }
    memset(meta_out, 0, sizeof(int64_t) * 7);
    meta_out[5] = s->epoch;

    pthread_mutex_lock(&s->lock);
    if (s->video_stream_index < 0 || s->video_stream_index >= s->lane_count) {
        pthread_mutex_unlock(&s->lock);
        return -1;
    }
    bool is_hevc = (s->fmt_ctx->streams[s->video_stream_index]->codecpar->codec_id == AV_CODEC_ID_HEVC);

    while (true) {
        if (s->video_bsf) {
            AVPacket *filtered = NULL;
            if (s->video_bsf_pending) {
                filtered = s->video_bsf_pending;
                s->video_bsf_pending = NULL;
            } else {
                filtered = av_packet_alloc();
                if (!filtered) {
                    meta_out[6] = -1;
                    pthread_mutex_unlock(&s->lock);
                    return -1;
                }
                int rcv = av_bsf_receive_packet(s->video_bsf, filtered);
                if (rcv == AVERROR(EAGAIN)) {
                    av_packet_free(&filtered);
                    int pump_ret = pump_until_lane_has_packet_locked(s, s->video_stream_index);
                    if (pump_ret == AVERROR_EOF) {
                        if (!s->video_bsf_eof_sent) {
                            s->video_bsf_eof_sent = true;
                            if (av_bsf_send_packet(s->video_bsf, NULL) == 0) {
                                continue;
                            }
                        }
                        meta_out[6] = 1;
                        pthread_mutex_unlock(&s->lock);
                        return 1;
                    }
                    if (pump_ret < 0) {
                        meta_out[6] = -1;
                        pthread_mutex_unlock(&s->lock);
                        return -1;
                    }
                    EnchronPktNode *node = lane_pop(&s->lanes[s->video_stream_index]);
                    if (!node || !node->pkt) {
                        if (node) {
                            free(node);
                        }
                        meta_out[6] = -1;
                        pthread_mutex_unlock(&s->lock);
                        return -1;
                    }
                    int send_ret = av_bsf_send_packet(s->video_bsf, node->pkt);
                    av_packet_free(&node->pkt);
                    free(node);
                    if (send_ret < 0) {
                        meta_out[6] = -1;
                        pthread_mutex_unlock(&s->lock);
                        return -1;
                    }
                    continue;
                }
                if (rcv == AVERROR_EOF) {
                    av_packet_free(&filtered);
                    meta_out[6] = 1;
                    pthread_mutex_unlock(&s->lock);
                    return 1;
                }
                if (rcv < 0) {
                    av_packet_free(&filtered);
                    meta_out[6] = -1;
                    pthread_mutex_unlock(&s->lock);
                    return -1;
                }
            }
            int copy_size = filtered->size;
            if ((size_t)copy_size > cap) {
                s->video_bsf_pending = filtered;
                meta_out[0] = copy_size;
                meta_out[6] = -2;
                pthread_mutex_unlock(&s->lock);
                return -2;
            }
            if (copy_size > 0) {
                memcpy(dst, filtered->data, (size_t)copy_size);
                if (is_hevc) {
                    copy_size = enchron_strip_hevc_non_base_annexb(
                        dst,
                        copy_size,
                        s->strip_hevc_rpu_el,
                        s->strip_hevc_non_base_layers
                    );
                }
            }
            if (copy_size == 0) {
                av_packet_free(&filtered);
                continue;
            }
            AVRational tb = s->video_bsf->time_base_out;
            if (tb.num <= 0 || tb.den <= 0) {
                tb = s->fmt_ctx->streams[s->video_stream_index]->time_base;
            }
            int64_t start_us = session_start_time_us(s);
            int64_t pts_us = rescale_to_us(filtered->pts, tb);
            int64_t dts_us = rescale_to_us(filtered->dts, tb);
            if (pts_us != INT64_MIN && start_us != 0) {
                pts_us -= start_us;
            }
            if (dts_us != INT64_MIN && start_us != 0) {
                dts_us -= start_us;
            }
            int64_t duration_us = filtered->duration > 0 ? rescale_to_us(filtered->duration, tb) : 0;
            bool is_key = (filtered->flags & AV_PKT_FLAG_KEY) != 0;
            meta_out[0] = copy_size;
            meta_out[1] = pts_us != INT64_MIN ? pts_us : (dts_us != INT64_MIN ? dts_us : 0);
            meta_out[2] = dts_us != INT64_MIN ? dts_us : meta_out[1];
            meta_out[3] = duration_us;
            meta_out[4] = is_key ? 1 : 0;
            meta_out[5] = s->epoch;
            meta_out[6] = 0;
            av_packet_free(&filtered);
            pthread_mutex_unlock(&s->lock);
            return 0;
        }

        int pump_ret = pump_until_lane_has_packet_locked(s, s->video_stream_index);
        if (pump_ret == AVERROR_EOF) {
            meta_out[6] = 1;
            pthread_mutex_unlock(&s->lock);
            return 1;
        }
        if (pump_ret < 0) {
            meta_out[6] = -1;
            pthread_mutex_unlock(&s->lock);
            return -1;
        }
        EnchronPktNode *peek = s->lanes[s->video_stream_index].head;
        if (!peek || !peek->pkt) {
            pthread_mutex_unlock(&s->lock);
            return -1;
        }
        int worst_size = peek->pkt->size + s->video_annexb_csd_size + 4096;
        if ((size_t)worst_size > cap) {
            meta_out[0] = worst_size;
            meta_out[6] = -2;
            pthread_mutex_unlock(&s->lock);
            return -2;
        }
        EnchronPktNode *node = lane_pop(&s->lanes[s->video_stream_index]);
        if (!node || !node->pkt) {
            if (node) {
                free(node);
            }
            pthread_mutex_unlock(&s->lock);
            return -1;
        }

        AVPacket *out_pkt = node->pkt;
        bool is_key = (out_pkt->flags & AV_PKT_FLAG_KEY) != 0;
        int copy_size = 0;
        if (s->video_nal_length_size > 0) {
            int conv = convert_length_prefixed_to_annexb(
                s,
                out_pkt->data,
                out_pkt->size,
                is_key,
                dst,
                (int)cap
            );
            if (conv < 0) {
                meta_out[0] = -conv;
                meta_out[6] = -2;
                av_packet_free(&node->pkt);
                free(node);
                pthread_mutex_unlock(&s->lock);
                return -2;
            }
            copy_size = conv;
        } else {
            copy_size = out_pkt->size;
            if ((size_t)copy_size > cap) {
                meta_out[0] = copy_size;
                meta_out[6] = -2;
                av_packet_free(&node->pkt);
                free(node);
                pthread_mutex_unlock(&s->lock);
                return -2;
            }
            if (copy_size > 0) {
                memcpy(dst, out_pkt->data, (size_t)copy_size);
            }
        }

        if (is_hevc && copy_size > 0) {
            copy_size = enchron_strip_hevc_non_base_annexb(
                dst,
                copy_size,
                s->strip_hevc_rpu_el,
                s->strip_hevc_non_base_layers
            );
        }
        if (copy_size == 0) {
            av_packet_free(&node->pkt);
            free(node);
            continue;
        }

        meta_out[0] = copy_size;
        meta_out[1] = node->pts_us != INT64_MIN ? node->pts_us : (node->dts_us != INT64_MIN ? node->dts_us : 0);
        meta_out[2] = node->dts_us != INT64_MIN ? node->dts_us : meta_out[1];
        meta_out[3] = node->duration_us;
        meta_out[4] = is_key ? 1 : 0;
        meta_out[5] = node->epoch;
        meta_out[6] = 0;
        av_packet_free(&node->pkt);
        free(node);
        pthread_mutex_unlock(&s->lock);
        return 0;
    }
}

int enchron_demux_decode_audio_frame(EnchronDemuxSession *s, uint8_t *dst, size_t cap, int64_t meta_out[6]) {
    if (!s || !s->fmt_ctx || !dst || cap == 0 || !meta_out) {
        return -1;
    }
    memset(meta_out, 0, sizeof(int64_t) * 6);
    meta_out[4] = s->epoch;

    enchron_trace_begin("enchron.ffmpeg.audioDecode");
    pthread_mutex_lock(&s->lock);
    if (s->audio_stream_index < 0 || !s->audio_decoder || !s->audio_swr || !s->audio_frame) {
        pthread_mutex_unlock(&s->lock);
        enchron_trace_end();
        return -1;
    }

    int status = -1;
    int attempts = 0;
    while (attempts++ < 64) {
        int rcv = avcodec_receive_frame(s->audio_decoder, s->audio_frame);
        if (rcv == 0) {
            int max_out_samples = (int)(cap / (sizeof(float) * (size_t)s->audio_out_channels));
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
            meta_out[0] = bytes_written;
            meta_out[1] = pts_us;
            meta_out[2] = s->audio_out_sample_rate;
            meta_out[3] = s->audio_out_channels;
            meta_out[4] = s->epoch;
            meta_out[5] = 0;
            status = 0;
            break;
        }
        if (rcv == AVERROR_EOF) {
            meta_out[5] = 1;
            status = 1;
            break;
        }
        int pump_ret = pump_until_lane_has_packet_locked(s, s->audio_stream_index);
        if (pump_ret == AVERROR_EOF) {
            avcodec_send_packet(s->audio_decoder, NULL);
            continue;
        }
        if (pump_ret < 0) {
            meta_out[5] = -1;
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
    enchron_trace_end();
    return status;
}

int enchron_demux_poll_subtitle_packet(EnchronDemuxSession *s, uint8_t *dst, size_t cap, int64_t meta_out[6]) {
    if (!s || !dst || cap == 0 || !meta_out) {
        return -1;
    }
    meta_out[0] = 0;
    meta_out[1] = 0;
    meta_out[2] = 0;
    meta_out[3] = -1;
    meta_out[4] = s->epoch;
    meta_out[5] = 0;

    pthread_mutex_lock(&s->lock);
    if (s->subtitle_stream_index < 0 || s->subtitle_stream_index >= s->lane_count) {
        pthread_mutex_unlock(&s->lock);
        return 1;
    }
    EnchronPktNode *peek = s->lanes[s->subtitle_stream_index].head;
    if (!peek) {
        meta_out[5] = s->eof_reached ? 1 : 2;
        pthread_mutex_unlock(&s->lock);
        return (int)meta_out[5];
    }
    int peek_size = peek->pkt ? peek->pkt->size : 0;
    if ((size_t)peek_size > cap) {
        meta_out[0] = peek_size;
        meta_out[5] = -2;
        pthread_mutex_unlock(&s->lock);
        return -2;
    }
    EnchronPktNode *node = lane_pop(&s->lanes[s->subtitle_stream_index]);
    if (!node || !node->pkt) {
        meta_out[5] = s->eof_reached ? 1 : 2;
        pthread_mutex_unlock(&s->lock);
        return (int)meta_out[5];
    }
    int copy_size = node->pkt->size;
    if (copy_size > 0) {
        memcpy(dst, node->pkt->data, (size_t)copy_size);
    }
    meta_out[0] = copy_size;
    meta_out[1] = node->pts_us != INT64_MIN ? node->pts_us : 0;
    meta_out[2] = node->duration_us;
    meta_out[3] = s->subtitle_stream_index;
    meta_out[4] = node->epoch;
    meta_out[5] = 0;
    av_packet_free(&node->pkt);
    free(node);
    pthread_mutex_unlock(&s->lock);
    return 0;
}

void enchron_demux_audio_output_info(EnchronDemuxSession *s, int info_out[3]) {
    info_out[0] = 0;
    info_out[1] = 0;
    info_out[2] = -1;
    if (s) {
        pthread_mutex_lock(&s->lock);
        info_out[0] = s->audio_out_sample_rate;
        info_out[1] = s->audio_out_channels;
        info_out[2] = s->audio_stream_index;
        pthread_mutex_unlock(&s->lock);
    }
}

int enchron_demux_get_lane_count(EnchronDemuxSession *s) {
    if (!s) return 0;
    pthread_mutex_lock(&s->lock);
    int c = s->lane_count;
    pthread_mutex_unlock(&s->lock);
    return c;
}

int64_t enchron_demux_get_epoch(EnchronDemuxSession *s) {
    if (!s) return 0;
    pthread_mutex_lock(&s->lock);
    int64_t ep = s->epoch;
    pthread_mutex_unlock(&s->lock);
    return ep;
}

uint64_t enchron_demux_get_seek_count(EnchronDemuxSession *s) {
    if (!s) return 0;
    pthread_mutex_lock(&s->lock);
    uint64_t sc = s->seek_count;
    pthread_mutex_unlock(&s->lock);
    return sc;
}

int enchron_demux_get_lane_packet_count(EnchronDemuxSession *s, int stream_index) {
    if (!s) return 0;
    pthread_mutex_lock(&s->lock);
    int count = (stream_index >= 0 && stream_index < s->lane_count) ? s->lanes[stream_index].count : 0;
    pthread_mutex_unlock(&s->lock);
    return count;
}

uint64_t enchron_demux_get_lane_dropped_packets(EnchronDemuxSession *s, int stream_index) {
    if (!s) return 0;
    pthread_mutex_lock(&s->lock);
    uint64_t dropped = (stream_index >= 0 && stream_index < s->lane_count) ? s->lanes[stream_index].dropped_packets : 0;
    pthread_mutex_unlock(&s->lock);
    return dropped;
}

static int adts_sample_rate_index(int sample_rate_hz) {
    static const int rates[13] = {
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
    };
    for (int i = 0; i < 13; ++i) {
        if (rates[i] == sample_rate_hz) {
            return i;
        }
    }
    return -1;
}

int enchron_synthesize_adts_header(
    uint8_t out_header[7],
    int profile_aac_object_type,
    int sample_rate_hz,
    int channel_count,
    int payload_bytes
) {
    if (!out_header || payload_bytes <= 0 || channel_count < 1 || channel_count > 7) {
        return -1;
    }
    int freq_idx = adts_sample_rate_index(sample_rate_hz);
    if (freq_idx < 0) {
        return -1;
    }
    int frame_len = payload_bytes + 7;
    if (frame_len > 0x1FFF) {
        return -1;
    }
    int profile = (profile_aac_object_type > 0 ? profile_aac_object_type : 2) - 1;
    if (profile < 0 || profile > 3) {
        profile = 1;
    }
    out_header[0] = 0xFF;
    out_header[1] = 0xF1;
    out_header[2] = (uint8_t)(((profile & 0x03) << 6) | ((freq_idx & 0x0F) << 2) | ((channel_count >> 2) & 0x01));
    out_header[3] = (uint8_t)(((channel_count & 0x03) << 6) | ((frame_len >> 11) & 0x03));
    out_header[4] = (uint8_t)((frame_len >> 3) & 0xFF);
    out_header[5] = (uint8_t)(((frame_len & 0x07) << 5) | 0x1F);
    out_header[6] = 0xFC;
    return 7;
}
