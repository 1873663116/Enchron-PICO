#ifndef ENCHRON_STRBUF_H
#define ENCHRON_STRBUF_H

#include <stddef.h>

typedef struct EnchronStrBuf {
    char *data;
    size_t len;
    size_t cap;
} EnchronStrBuf;

void enchron_sb_init(EnchronStrBuf *sb);
void enchron_sb_free(EnchronStrBuf *sb);
void enchron_sb_append_n(EnchronStrBuf *sb, const char *s, size_t n);
void enchron_sb_append(EnchronStrBuf *sb, const char *s);
void enchron_sb_append_fmt(EnchronStrBuf *sb, const char *fmt, ...);
void enchron_sb_append_json_str(EnchronStrBuf *sb, const char *s);

#endif
