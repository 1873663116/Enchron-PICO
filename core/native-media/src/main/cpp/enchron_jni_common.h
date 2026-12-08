#ifndef ENCHRON_JNI_COMMON_H
#define ENCHRON_JNI_COMMON_H

#include "enchron_strbuf.h"

#include <jni.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

JavaVM *enchron_get_jvm(void);
JNIEnv *enchron_attach_env(int *did_attach);
void enchron_detach_env(int did_attach);

#endif
