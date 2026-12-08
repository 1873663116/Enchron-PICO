#include "enchron_strbuf.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

void enchron_sb_init(EnchronStrBuf *sb) {
    sb->cap = 512;
    sb->len = 0;
    sb->data = (char *)malloc(sb->cap);
    if (sb->data) {
        sb->data[0] = '\0';
    } else {
        sb->cap = 0;
    }
}

void enchron_sb_free(EnchronStrBuf *sb) {
    free(sb->data);
    sb->data = NULL;
    sb->len = 0;
    sb->cap = 0;
}

static void enchron_sb_reserve(EnchronStrBuf *sb, size_t extra) {
    if (sb->len + extra + 1 <= sb->cap) {
        return;
    }
    size_t next = sb->cap ? sb->cap * 2 : 512;
    while (next < sb->len + extra + 1) {
        next *= 2;
    }
    char *grown = (char *)realloc(sb->data, next);
    if (!grown) {
        return;
    }
    sb->data = grown;
    sb->cap = next;
}

void enchron_sb_append_n(EnchronStrBuf *sb, const char *s, size_t n) {
    if (!s || n == 0) {
        return;
    }
    enchron_sb_reserve(sb, n);
    if (!sb->data || sb->len + n + 1 > sb->cap) {
        return;
    }
    memcpy(sb->data + sb->len, s, n);
    sb->len += n;
    sb->data[sb->len] = '\0';
}

void enchron_sb_append(EnchronStrBuf *sb, const char *s) {
    if (!s) {
        return;
    }
    enchron_sb_append_n(sb, s, strlen(s));
}

void enchron_sb_append_fmt(EnchronStrBuf *sb, const char *fmt, ...) {
    char stack_buf[512];
    va_list args;
    va_start(args, fmt);
    int needed = vsnprintf(stack_buf, sizeof(stack_buf), fmt, args);
    va_end(args);
    if (needed < 0) {
        return;
    }
    if ((size_t)needed < sizeof(stack_buf)) {
        enchron_sb_append_n(sb, stack_buf, (size_t)needed);
        return;
    }
    char *heap_buf = (char *)malloc((size_t)needed + 1);
    if (!heap_buf) {
        return;
    }
    va_start(args, fmt);
    vsnprintf(heap_buf, (size_t)needed + 1, fmt, args);
    va_end(args);
    enchron_sb_append_n(sb, heap_buf, (size_t)needed);
    free(heap_buf);
}

void enchron_sb_append_json_str(EnchronStrBuf *sb, const char *s) {
    enchron_sb_append_n(sb, "\"", 1);
    if (s) {
        for (const unsigned char *p = (const unsigned char *)s; *p; ++p) {
            unsigned char c = *p;
            if (c == '"') {
                enchron_sb_append_n(sb, "\\\"", 2);
            } else if (c == '\\') {
                enchron_sb_append_n(sb, "\\\\", 2);
            } else if (c == '\b') {
                enchron_sb_append_n(sb, "\\b", 2);
            } else if (c == '\f') {
                enchron_sb_append_n(sb, "\\f", 2);
            } else if (c == '\n') {
                enchron_sb_append_n(sb, "\\n", 2);
            } else if (c == '\r') {
                enchron_sb_append_n(sb, "\\r", 2);
            } else if (c == '\t') {
                enchron_sb_append_n(sb, "\\t", 2);
            } else if (c < 0x20) {
                enchron_sb_append_fmt(sb, "\\u%04x", (unsigned int)c);
            } else {
                enchron_sb_append_n(sb, (const char *)p, 1);
            }
        }
    }
    enchron_sb_append_n(sb, "\"", 1);
}
