#ifndef ENCHRON_FFMPEG_CORE_H
#define ENCHRON_FFMPEG_CORE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef struct EnchronDemuxSession EnchronDemuxSession;

typedef struct EnchronByteSourceVTable {
    void *ctx;
    int (*read_at)(void *ctx, int64_t pos, uint8_t *dst, int count);
    bool (*is_cancelled)(void *ctx);
    void (*destroy)(void *ctx);
} EnchronByteSourceVTable;

EnchronDemuxSession *enchron_demux_open_path(const char *path);
EnchronDemuxSession *enchron_demux_open_fd(int fd, int64_t declared_length);
EnchronDemuxSession *enchron_demux_open_custom(EnchronByteSourceVTable vt, int64_t declared_length);
EnchronDemuxSession *enchron_demux_open_bluray_path(const char *path, uint32_t playlist_id);
void enchron_demux_interrupt(EnchronDemuxSession *s);
void enchron_demux_close(EnchronDemuxSession *s);

char *enchron_demux_probe_json_alloc(EnchronDemuxSession *s);
uint8_t *enchron_demux_copy_stream_extradata_alloc(EnchronDemuxSession *s, int stream_index, int *size_out);
bool enchron_demux_select_video_stream(EnchronDemuxSession *s, int stream_index);
void enchron_demux_set_hevc_strip_mode(EnchronDemuxSession *s, bool strip_rpu_el, bool strip_non_base_layers);
uint8_t *enchron_demux_copy_video_annexb_csd_alloc(EnchronDemuxSession *s, int *size_out);
int enchron_strip_hevc_non_base_annexb(uint8_t *buf, int len, bool strip_rpu_el, bool strip_non_base_layers);
uint64_t enchron_demux_select_audio_stream(EnchronDemuxSession *s, int stream_index, int max_channels, int64_t min_pts_us);
uint64_t enchron_demux_take_over_subtitle_stream(EnchronDemuxSession *s, int stream_index, int64_t min_pts_us);
void enchron_demux_release_stream(EnchronDemuxSession *s, int stream_index, uint64_t token);
bool enchron_demux_seek(EnchronDemuxSession *s, int64_t target_us, int64_t new_epoch);

int enchron_demux_read_video_packet(EnchronDemuxSession *s, uint8_t *dst, size_t cap, int64_t meta_out[7]);
int enchron_demux_decode_audio_frame(EnchronDemuxSession *s, uint8_t *dst, size_t cap, int64_t meta_out[6]);
int enchron_demux_poll_subtitle_packet(EnchronDemuxSession *s, uint8_t *dst, size_t cap, int64_t meta_out[6]);
void enchron_demux_audio_output_info(EnchronDemuxSession *s, int info_out[3]);

int enchron_demux_get_lane_count(EnchronDemuxSession *s);
int64_t enchron_demux_get_epoch(EnchronDemuxSession *s);
uint64_t enchron_demux_get_seek_count(EnchronDemuxSession *s);
int enchron_demux_get_lane_packet_count(EnchronDemuxSession *s, int stream_index);
uint64_t enchron_demux_get_lane_dropped_packets(EnchronDemuxSession *s, int stream_index);

int enchron_synthesize_adts_header(
    uint8_t out_header[7],
    int profile_aac_object_type,
    int sample_rate_hz,
    int channel_count,
    int payload_bytes
);

#endif
