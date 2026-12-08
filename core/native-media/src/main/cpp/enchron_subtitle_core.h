#ifndef ENCHRON_SUBTITLE_CORE_H
#define ENCHRON_SUBTITLE_CORE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef struct EnchronAssRenderer EnchronAssRenderer;
typedef struct EnchronBitmapDecoder EnchronBitmapDecoder;

typedef struct EnchronAssFrameInfo {
    int has_frame;
    int detect_change;
    int content_x;
    int content_y;
    int content_width;
    int content_height;
    int canvas_width;
    int canvas_height;
} EnchronAssFrameInfo;

typedef struct EnchronBitmapFrameInfo {
    int event_code;
    int start_ms;
    int end_ms;
    int content_x;
    int content_y;
    int content_width;
    int content_height;
    int canvas_width;
    int canvas_height;
} EnchronBitmapFrameInfo;

EnchronAssRenderer *enchron_ass_create(
    int width,
    int height,
    const uint8_t *header_bytes,
    size_t header_len,
    const char *extra_font_dir
);
void enchron_ass_add_font(EnchronAssRenderer *r, const char *name, const uint8_t *data, size_t len);
void enchron_ass_load_external_script(EnchronAssRenderer *r, const char *format, const uint8_t *data, size_t len);
void enchron_ass_ingest_packet(
    EnchronAssRenderer *r,
    const uint8_t *data,
    size_t len,
    int64_t pts_us,
    int64_t duration_us,
    bool is_plain_text
);
void enchron_ass_flush_events(EnchronAssRenderer *r);
int enchron_ass_render_frame(
    EnchronAssRenderer *r,
    int64_t time_ms,
    uint8_t *rgba_dst,
    size_t rgba_cap,
    EnchronAssFrameInfo *info_out
);
void enchron_ass_destroy(EnchronAssRenderer *r);

EnchronBitmapDecoder *enchron_bitmap_sub_create(
    int codec_id,
    const uint8_t *extradata,
    size_t extradata_len,
    int width,
    int height
);
int enchron_bitmap_sub_decode(
    EnchronBitmapDecoder *d,
    const uint8_t *packet_data,
    size_t packet_len,
    int64_t pts_us,
    int64_t duration_us,
    uint8_t *rgba_dst,
    size_t rgba_cap,
    EnchronBitmapFrameInfo *info_out
);
void enchron_bitmap_sub_destroy(EnchronBitmapDecoder *d);

int64_t enchron_parse_srt_timestamp_ms(const char *s);

#endif
