#ifndef ENCHRON_TRACE_H
#define ENCHRON_TRACE_H

#ifdef __ANDROID__
#include <android/trace.h>

static inline void enchron_trace_begin(const char *section_name) {
    ATrace_beginSection(section_name);
}

static inline void enchron_trace_end(void) {
    ATrace_endSection();
}
#else
static inline void enchron_trace_begin(const char *section_name) {
    (void)section_name;
}

static inline void enchron_trace_end(void) {
}
#endif

#endif
