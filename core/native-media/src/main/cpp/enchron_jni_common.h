#ifndef ENCHRON_JNI_COMMON_H
#define ENCHRON_JNI_COMMON_H

#include <jni.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

JavaVM *enchron_get_jvm(void);
JNIEnv *enchron_attach_env(int *did_attach);
void enchron_detach_env(int did_attach);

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
