#ifndef ENCHRON_BLURAY_HOST_HELPERS_H
#define ENCHRON_BLURAY_HOST_HELPERS_H

#include "BluRayDiscBridge.h"

#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef struct BlurayLocalImageCtx {
    int fd;
    int *close_counter;
    int read_calls;
    atomic_bool interrupted;
    atomic_uint_fast64_t generation;
    pthread_mutex_t mu;
    pthread_cond_t entered_cond;
    pthread_cond_t wake_cond;
    bool block_next_read;
    bool read_entered;
} BlurayLocalImageCtx;

typedef struct BlurayLocalTreeCtx {
    char root[PATH_MAX];
    const uint8_t *meta_xml;
    size_t meta_xml_len;
    bool inject_aacs;
    int *close_counter;
    int file_open_calls;
    int file_close_calls;
    int dir_open_calls;
    int dir_close_calls;
    int read_calls;
    atomic_bool interrupted;
    atomic_uint_fast64_t generation;
    pthread_mutex_t mu;
    pthread_cond_t entered_cond;
    pthread_cond_t wake_cond;
    bool block_next_read;
    bool read_entered;
} BlurayLocalTreeCtx;

const char *bluray_resolve_corpus_root(void);

bool bluray_catalogs_equal(const PBBlurayCatalog *a, const PBBlurayCatalog *b);

bool bluray_parse_disc_name_xml(const uint8_t *data, size_t len, char *out_name, size_t out_cap);

BlurayLocalImageCtx *bluray_local_image_ctx_create(const char *path, int *close_counter, PBBlurayIOCallbacks *out_io);

BlurayLocalTreeCtx *bluray_local_tree_ctx_create(
    const char *root,
    const uint8_t *meta_xml,
    size_t meta_xml_len,
    bool inject_aacs,
    int *close_counter,
    PBBlurayIOCallbacks *out_io
);

bool bluray_create_synthetic_bdmv(char *out_dir, size_t out_cap);
void bluray_remove_tree(const char *path);

#endif
