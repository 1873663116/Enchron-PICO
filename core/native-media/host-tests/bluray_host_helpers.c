#include "bluray_host_helpers.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

const char *bluray_resolve_corpus_root(void) {
    const char *env_path = getenv("ENCHRON_BLURAY_CORPUS");
    if (env_path && strcmp(env_path, "none") == 0) {
        return NULL;
    }
    if (env_path && env_path[0] != '\0' && access(env_path, R_OK | X_OK) == 0) {
        return env_path;
    }
    const char *default_path = "/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DiscImages";
    if (access(default_path, R_OK | X_OK) == 0) {
        return default_path;
    }
    return NULL;
}

bool bluray_catalogs_equal(const PBBlurayCatalog *a, const PBBlurayCatalog *b) {
    if (!a || !b) {
        return false;
    }
    uint32_t count_a = PBBlurayCatalogCount(a);
    uint32_t count_b = PBBlurayCatalogCount(b);
    if (count_a != count_b) {
        return false;
    }
    int64_t xml_size_a = 0;
    int64_t xml_size_b = 0;
    const uint8_t *xml_a = PBBlurayCatalogMetadataXML(a, &xml_size_a);
    const uint8_t *xml_b = PBBlurayCatalogMetadataXML(b, &xml_size_b);
    if (xml_size_a != xml_size_b) {
        return false;
    }
    if (xml_size_a > 0) {
        if (!xml_a || !xml_b || memcmp(xml_a, xml_b, (size_t)xml_size_a) != 0) {
            return false;
        }
    }
    for (uint32_t i = 0; i < count_a; ++i) {
        PBBlurayTitleInfo ta;
        PBBlurayTitleInfo tb;
        if (!PBBlurayCatalogTitleAt(a, i, &ta) || !PBBlurayCatalogTitleAt(b, i, &tb)) {
            return false;
        }
        if (ta.playlistID != tb.playlistID ||
            ta.duration90k != tb.duration90k ||
            ta.clipCount != tb.clipCount ||
            ta.chapterCount != tb.chapterCount ||
            ta.isMain != tb.isMain ||
            strcmp(ta.optionalName, tb.optionalName) != 0) {
            return false;
        }
        for (uint32_t c = 0; c < ta.clipCount; ++c) {
            PBBlurayClipInfo ca;
            PBBlurayClipInfo cb;
            if (!PBBlurayCatalogClipAt(a, i, c, &ca) || !PBBlurayCatalogClipAt(b, i, c, &cb)) {
                return false;
            }
            if (memcmp(ca.clipID, cb.clipID, sizeof(ca.clipID)) != 0 ||
                ca.startTime90k != cb.startTime90k ||
                ca.inTime90k != cb.inTime90k ||
                ca.outTime90k != cb.outTime90k ||
                ca.byteStart != cb.byteStart ||
                ca.byteEnd != cb.byteEnd ||
                ca.packetCount != cb.packetCount ||
                ca.streamCount != cb.streamCount ||
                ca.stillMode != cb.stillMode ||
                ca.stillTime != cb.stillTime ||
                ca.hasInteractiveGraphics != cb.hasInteractiveGraphics) {
                return false;
            }
            for (uint32_t s = 0; s < ca.streamCount; ++s) {
                PBBlurayStreamInfo sa;
                PBBlurayStreamInfo sb;
                if (!PBBlurayCatalogStreamAt(a, i, c, s, &sa) || !PBBlurayCatalogStreamAt(b, i, c, s, &sb)) {
                    return false;
                }
                if (memcmp(&sa, &sb, sizeof(PBBlurayStreamInfo)) != 0) {
                    return false;
                }
            }
        }
    }
    return true;
}

static bool xml_is_space(char c) {
    return c == ' ' || c == '\t' || c == '\r' || c == '\n';
}

static bool xml_is_name_char(char c) {
    unsigned char u = (unsigned char)c;
    if ((u >= 'a' && u <= 'z') || (u >= 'A' && u <= 'Z') || (u >= '0' && u <= '9')) {
        return true;
    }
    return u == '_' || u == '-' || u == '.' || u == ':' || u >= 0x80;
}

typedef struct XmlNsBinding {
    char prefix[64];
    char uri[128];
} XmlNsBinding;

typedef struct XmlFrame {
    char local[128];
    char ns[128];
    XmlNsBinding bindings[8];
    int binding_count;
} XmlFrame;

static const char *xml_resolve_ns(const XmlFrame *stack, int frame_count, const char *prefix) {
    if (strcmp(prefix, "xml") == 0) {
        return "http://www.w3.org/XML/1998/namespace";
    }
    for (int i = frame_count - 1; i >= 0; --i) {
        for (int b = stack[i].binding_count - 1; b >= 0; --b) {
            if (strcmp(stack[i].bindings[b].prefix, prefix) == 0) {
                return stack[i].bindings[b].uri;
            }
        }
    }
    if (prefix[0] == '\0') {
        return "";
    }
    return NULL;
}

static bool xml_split_qname(const char *qname, char *prefix, size_t prefix_cap, char *local, size_t local_cap) {
    const char *colon = strchr(qname, ':');
    if (!colon) {
        if (qname[0] == '\0' || strlen(qname) >= local_cap) {
            return false;
        }
        prefix[0] = '\0';
        strcpy(local, qname);
        return true;
    }
    if (strchr(colon + 1, ':') != NULL) {
        return false;
    }
    size_t plen = (size_t)(colon - qname);
    size_t llen = strlen(colon + 1);
    if (plen == 0 || llen == 0 || plen >= prefix_cap || llen >= local_cap) {
        return false;
    }
    memcpy(prefix, qname, plen);
    prefix[plen] = '\0';
    memcpy(local, colon + 1, llen + 1);
    return true;
}

static int xml_encode_utf8(uint32_t cp, char out[4]) {
    if (cp == 0 || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
        return -1;
    }
    if (cp <= 0x7F) {
        out[0] = (char)cp;
        return 1;
    }
    if (cp <= 0x7FF) {
        out[0] = (char)(0xC0 | (cp >> 6));
        out[1] = (char)(0x80 | (cp & 0x3F));
        return 2;
    }
    if (cp <= 0xFFFF) {
        out[0] = (char)(0xE0 | (cp >> 12));
        out[1] = (char)(0x80 | ((cp >> 6) & 0x3F));
        out[2] = (char)(0x80 | (cp & 0x3F));
        return 3;
    }
    out[0] = (char)(0xF0 | (cp >> 18));
    out[1] = (char)(0x80 | ((cp >> 12) & 0x3F));
    out[2] = (char)(0x80 | ((cp >> 6) & 0x3F));
    out[3] = (char)(0x80 | (cp & 0x3F));
    return 4;
}

static bool xml_decode_entity(const char *s, size_t len, size_t *pos, char out[4], int *out_len) {
    size_t start = *pos + 1;
    size_t semi = start;
    while (semi < len && s[semi] != ';' && semi - start < 16) {
        semi++;
    }
    if (semi >= len || s[semi] != ';') {
        return false;
    }
    size_t elen = semi - start;
    const char *e = s + start;
    if (elen == 3 && memcmp(e, "amp", 3) == 0) {
        out[0] = '&';
        *out_len = 1;
    } else if (elen == 2 && memcmp(e, "lt", 2) == 0) {
        out[0] = '<';
        *out_len = 1;
    } else if (elen == 2 && memcmp(e, "gt", 2) == 0) {
        out[0] = '>';
        *out_len = 1;
    } else if (elen == 4 && memcmp(e, "quot", 4) == 0) {
        out[0] = '"';
        *out_len = 1;
    } else if (elen == 4 && memcmp(e, "apos", 4) == 0) {
        out[0] = '\'';
        *out_len = 1;
    } else if (elen >= 2 && e[0] == '#') {
        uint32_t cp = 0;
        if (e[1] == 'x' || e[1] == 'X') {
            if (elen < 3) {
                return false;
            }
            for (size_t i = 2; i < elen; ++i) {
                char c = e[i];
                uint32_t d;
                if (c >= '0' && c <= '9') d = (uint32_t)(c - '0');
                else if (c >= 'a' && c <= 'f') d = (uint32_t)(10 + c - 'a');
                else if (c >= 'A' && c <= 'F') d = (uint32_t)(10 + c - 'A');
                else return false;
                if (cp > 0x10FFFF) return false;
                cp = (cp << 4) | d;
            }
        } else {
            for (size_t i = 1; i < elen; ++i) {
                char c = e[i];
                if (c < '0' || c > '9') return false;
                if (cp > 0x10FFFF) return false;
                cp = cp * 10 + (uint32_t)(c - '0');
            }
        }
        int enc = xml_encode_utf8(cp, out);
        if (enc <= 0) {
            return false;
        }
        *out_len = enc;
    } else {
        return false;
    }
    *pos = semi + 1;
    return true;
}

static bool xml_matches_disc_name_path(const XmlFrame *stack, int depth) {
    if (depth != 4) {
        return false;
    }
    return strcmp(stack[0].local, "disclib") == 0 &&
           strcmp(stack[0].ns, "urn:BDA:bdmv;disclib") == 0 &&
           strcmp(stack[1].local, "discinfo") == 0 &&
           strcmp(stack[1].ns, "urn:BDA:bdmv;discinfo") == 0 &&
           strcmp(stack[2].local, "title") == 0 &&
           strcmp(stack[2].ns, "urn:BDA:bdmv;discinfo") == 0 &&
           strcmp(stack[3].local, "name") == 0 &&
           strcmp(stack[3].ns, "urn:BDA:bdmv;discinfo") == 0;
}

bool bluray_parse_disc_name_xml(const uint8_t *data, size_t len, char *out_name, size_t out_cap) {
    enum { MAX_XML_BYTES = 1024 * 1024, MAX_DEPTH = 32, MAX_NAME_BYTES = 256 };
    if (!data || len == 0 || len > MAX_XML_BYTES || !out_name || out_cap == 0) {
        return false;
    }
    out_name[0] = '\0';
    const char *s = (const char *)data;
    size_t pos = 0;
    if (len >= 3 && data[0] == 0xEF && data[1] == 0xBB && data[2] == 0xBF) {
        pos = 3;
    }

    XmlFrame stack[MAX_DEPTH];
    int depth = 0;
    bool saw_root = false;
    bool captures_name = false;
    bool has_disc_name = false;
    char raw_name[MAX_NAME_BYTES + 1];
    size_t raw_len = 0;
    char parsed_name[MAX_NAME_BYTES + 1];
    parsed_name[0] = '\0';

    while (pos < len) {
        if (s[pos] == '<') {
            if (pos + 1 >= len) {
                return false;
            }
            if (s[pos + 1] == '?') {
                pos += 2;
                bool closed = false;
                while (pos + 1 < len) {
                    if (s[pos] == '?' && s[pos + 1] == '>') {
                        pos += 2;
                        closed = true;
                        break;
                    }
                    pos++;
                }
                if (!closed) {
                    return false;
                }
                continue;
            }
            if (s[pos + 1] == '!') {
                if (pos + 3 < len && s[pos + 2] == '-' && s[pos + 3] == '-') {
                    pos += 4;
                    bool closed = false;
                    while (pos + 2 < len) {
                        if (s[pos] == '-' && s[pos + 1] == '-' && s[pos + 2] == '>') {
                            pos += 3;
                            closed = true;
                            break;
                        }
                        pos++;
                    }
                    if (!closed) {
                        return false;
                    }
                    continue;
                }
                if (pos + 8 < len && memcmp(s + pos, "<![CDATA[", 9) == 0) {
                    pos += 9;
                    size_t cstart = pos;
                    bool closed = false;
                    while (pos + 2 < len) {
                        if (s[pos] == ']' && s[pos + 1] == ']' && s[pos + 2] == '>') {
                            size_t clen = pos - cstart;
                            if (captures_name) {
                                if (raw_len + clen > MAX_NAME_BYTES) {
                                    return false;
                                }
                                memcpy(raw_name + raw_len, s + cstart, clen);
                                raw_len += clen;
                            }
                            pos += 3;
                            closed = true;
                            break;
                        }
                        pos++;
                    }
                    if (!closed) {
                        return false;
                    }
                    continue;
                }
                return false;
            }
            if (s[pos + 1] == '/') {
                if (depth == 0) {
                    return false;
                }
                pos += 2;
                size_t nstart = pos;
                while (pos < len && xml_is_name_char(s[pos])) {
                    pos++;
                }
                size_t nlen = pos - nstart;
                if (nlen == 0 || nlen >= 192) {
                    return false;
                }
                char qname[192];
                memcpy(qname, s + nstart, nlen);
                qname[nlen] = '\0';
                while (pos < len && xml_is_space(s[pos])) {
                    pos++;
                }
                if (pos >= len || s[pos] != '>') {
                    return false;
                }
                pos++;
                char prefix[64];
                char local[128];
                if (!xml_split_qname(qname, prefix, sizeof(prefix), local, sizeof(local))) {
                    return false;
                }
                const char *ns = xml_resolve_ns(stack, depth, prefix);
                if (!ns) {
                    return false;
                }
                const XmlFrame *top = &stack[depth - 1];
                if (strcmp(top->local, local) != 0 || strcmp(top->ns, ns) != 0) {
                    return false;
                }
                if (captures_name && xml_matches_disc_name_path(stack, depth)) {
                    char norm[MAX_NAME_BYTES + 1];
                    size_t nout = 0;
                    bool in_space = false;
                    bool bad_ctrl = false;
                    for (size_t i = 0; i < raw_len; ++i) {
                        unsigned char ch = (unsigned char)raw_name[i];
                        if (xml_is_space((char)ch)) {
                            if (nout > 0) {
                                in_space = true;
                            }
                        } else if (ch < 0x20 || ch == 0x7F) {
                            bad_ctrl = true;
                            break;
                        } else {
                            if (in_space) {
                                if (nout < MAX_NAME_BYTES) {
                                    norm[nout++] = ' ';
                                }
                                in_space = false;
                            }
                            if (nout < MAX_NAME_BYTES) {
                                norm[nout++] = (char)ch;
                            }
                        }
                    }
                    norm[nout] = '\0';
                    if (!bad_ctrl && nout > 0 && nout <= MAX_NAME_BYTES) {
                        memcpy(parsed_name, norm, nout + 1);
                        has_disc_name = true;
                    }
                    captures_name = false;
                    raw_len = 0;
                }
                depth--;
                continue;
            }

            if (depth == 0 && saw_root) {
                return false;
            }
            if (depth >= MAX_DEPTH) {
                return false;
            }
            pos++;
            size_t nstart = pos;
            while (pos < len && xml_is_name_char(s[pos])) {
                pos++;
            }
            size_t nlen = pos - nstart;
            if (nlen == 0 || nlen >= 192) {
                return false;
            }
            char qname[192];
            memcpy(qname, s + nstart, nlen);
            qname[nlen] = '\0';

            XmlFrame frame;
            memset(&frame, 0, sizeof(frame));
            bool self_closing = false;

            while (pos < len) {
                while (pos < len && xml_is_space(s[pos])) {
                    pos++;
                }
                if (pos >= len) {
                    return false;
                }
                if (s[pos] == '>') {
                    pos++;
                    break;
                }
                if (s[pos] == '/' && pos + 1 < len && s[pos + 1] == '>') {
                    pos += 2;
                    self_closing = true;
                    break;
                }
                size_t astart = pos;
                while (pos < len && xml_is_name_char(s[pos])) {
                    pos++;
                }
                size_t alen = pos - astart;
                if (alen == 0 || alen >= 128) {
                    return false;
                }
                char aname[128];
                memcpy(aname, s + astart, alen);
                aname[alen] = '\0';
                while (pos < len && xml_is_space(s[pos])) {
                    pos++;
                }
                if (pos >= len || s[pos] != '=') {
                    return false;
                }
                pos++;
                while (pos < len && xml_is_space(s[pos])) {
                    pos++;
                }
                if (pos >= len || (s[pos] != '"' && s[pos] != '\'')) {
                    return false;
                }
                char quote = s[pos++];
                char aval[256];
                size_t avlen = 0;
                bool closed_quote = false;
                while (pos < len) {
                    if (s[pos] == quote) {
                        pos++;
                        closed_quote = true;
                        break;
                    }
                    if (s[pos] == '<') {
                        return false;
                    }
                    if (s[pos] == '&') {
                        char dec[4];
                        int dlen = 0;
                        if (!xml_decode_entity(s, len, &pos, dec, &dlen)) {
                            return false;
                        }
                        if (avlen + (size_t)dlen >= sizeof(aval)) {
                            return false;
                        }
                        memcpy(aval + avlen, dec, (size_t)dlen);
                        avlen += (size_t)dlen;
                    } else {
                        if (avlen + 1 >= sizeof(aval)) {
                            return false;
                        }
                        aval[avlen++] = s[pos++];
                    }
                }
                if (!closed_quote) {
                    return false;
                }
                aval[avlen] = '\0';
                if (strcmp(aname, "xmlns") == 0) {
                    if (frame.binding_count < 8 && avlen < sizeof(frame.bindings[0].uri)) {
                        frame.bindings[frame.binding_count].prefix[0] = '\0';
                        memcpy(frame.bindings[frame.binding_count].uri, aval, avlen + 1);
                        frame.binding_count++;
                    }
                } else if (strncmp(aname, "xmlns:", 6) == 0) {
                    const char *bp = aname + 6;
                    if (bp[0] == '\0') {
                        return false;
                    }
                    if (frame.binding_count < 8 &&
                        strlen(bp) < sizeof(frame.bindings[0].prefix) &&
                        avlen < sizeof(frame.bindings[0].uri)) {
                        strcpy(frame.bindings[frame.binding_count].prefix, bp);
                        memcpy(frame.bindings[frame.binding_count].uri, aval, avlen + 1);
                        frame.binding_count++;
                    }
                }
            }

            char prefix[64];
            if (!xml_split_qname(qname, prefix, sizeof(prefix), frame.local, sizeof(frame.local))) {
                return false;
            }
            stack[depth] = frame;
            const char *resolved_ns = xml_resolve_ns(stack, depth + 1, prefix);
            if (!resolved_ns || strlen(resolved_ns) >= sizeof(stack[depth].ns)) {
                return false;
            }
            strcpy(stack[depth].ns, resolved_ns);
            depth++;
            saw_root = true;

            if (captures_name) {
                return false;
            }
            if (!has_disc_name && xml_matches_disc_name_path(stack, depth)) {
                captures_name = true;
                raw_len = 0;
            }
            if (self_closing) {
                if (captures_name) {
                    captures_name = false;
                    raw_len = 0;
                }
                depth--;
            }
        } else {
            while (pos < len && s[pos] != '<') {
                if (s[pos] == '&') {
                    char dec[4];
                    int dlen = 0;
                    if (!xml_decode_entity(s, len, &pos, dec, &dlen)) {
                        return false;
                    }
                    if (depth == 0) {
                        return false;
                    }
                    if (captures_name) {
                        if (raw_len + (size_t)dlen > MAX_NAME_BYTES) {
                            return false;
                        }
                        memcpy(raw_name + raw_len, dec, (size_t)dlen);
                        raw_len += (size_t)dlen;
                    }
                } else {
                    char ch = s[pos++];
                    if (depth == 0 && !xml_is_space(ch)) {
                        return false;
                    }
                    if (captures_name) {
                        if (raw_len + 1 > MAX_NAME_BYTES) {
                            return false;
                        }
                        raw_name[raw_len++] = ch;
                    }
                }
            }
        }
    }

    if (!saw_root || depth != 0 || !has_disc_name) {
        return false;
    }
    if (strlen(parsed_name) >= out_cap) {
        return false;
    }
    strcpy(out_name, parsed_name);
    return true;
}

static bool wait_if_blocked_image(BlurayLocalImageCtx *ctx) {
    pthread_mutex_lock(&ctx->mu);
    if (!ctx->block_next_read) {
        bool is_int = atomic_load(&ctx->interrupted);
        pthread_mutex_unlock(&ctx->mu);
        return !is_int;
    }
    ctx->block_next_read = false;
    uint64_t gen = atomic_load(&ctx->generation);
    ctx->read_entered = true;
    pthread_cond_broadcast(&ctx->entered_cond);

    struct timespec deadline;
    clock_gettime(CLOCK_REALTIME, &deadline);
    deadline.tv_sec += 10;

    bool ok = true;
    while (!atomic_load(&ctx->interrupted) && atomic_load(&ctx->generation) == gen) {
        int rc = pthread_cond_timedwait(&ctx->wake_cond, &ctx->mu, &deadline);
        if (rc == ETIMEDOUT) {
            break;
        }
    }
    if (atomic_load(&ctx->interrupted) || atomic_load(&ctx->generation) != gen) {
        ok = false;
    }
    pthread_mutex_unlock(&ctx->mu);
    return ok;
}

static int64_t local_img_read_at(void *context, int64_t offset, uint8_t *buffer, int64_t count) {
    BlurayLocalImageCtx *ctx = (BlurayLocalImageCtx *)context;
    if (!ctx || offset < 0 || count < 0) {
        return -1;
    }
    ctx->read_calls++;
    if (!wait_if_blocked_image(ctx)) {
        return -1;
    }
    if (atomic_load(&ctx->interrupted)) {
        return -1;
    }
    ssize_t got = pread(ctx->fd, buffer, (size_t)count, (off_t)offset);
    return got < 0 ? -1 : (int64_t)got;
}

static bool local_img_is_cancelled(void *context) {
    BlurayLocalImageCtx *ctx = (BlurayLocalImageCtx *)context;
    return !ctx || atomic_load(&ctx->interrupted);
}

static void local_img_set_interrupted(void *context, bool interrupted) {
    BlurayLocalImageCtx *ctx = (BlurayLocalImageCtx *)context;
    if (!ctx) {
        return;
    }
    pthread_mutex_lock(&ctx->mu);
    atomic_store(&ctx->interrupted, interrupted);
    if (interrupted) {
        atomic_fetch_add(&ctx->generation, 1);
    }
    pthread_cond_broadcast(&ctx->wake_cond);
    pthread_mutex_unlock(&ctx->mu);
}

static void local_img_context_close(void *context) {
    BlurayLocalImageCtx *ctx = (BlurayLocalImageCtx *)context;
    if (!ctx) {
        return;
    }
    if (ctx->fd >= 0) {
        close(ctx->fd);
    }
    if (ctx->close_counter) {
        (*ctx->close_counter)++;
    }
    pthread_cond_destroy(&ctx->entered_cond);
    pthread_cond_destroy(&ctx->wake_cond);
    pthread_mutex_destroy(&ctx->mu);
    free(ctx);
}

BlurayLocalImageCtx *bluray_local_image_ctx_create(const char *path, int *close_counter, PBBlurayIOCallbacks *out_io) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) {
        return NULL;
    }
    BlurayLocalImageCtx *ctx = (BlurayLocalImageCtx *)calloc(1, sizeof(*ctx));
    if (!ctx) {
        close(fd);
        return NULL;
    }
    ctx->fd = fd;
    ctx->close_counter = close_counter;
    atomic_init(&ctx->interrupted, false);
    atomic_init(&ctx->generation, 0);
    pthread_mutex_init(&ctx->mu, NULL);
    pthread_cond_init(&ctx->entered_cond, NULL);
    pthread_cond_init(&ctx->wake_cond, NULL);

    memset(out_io, 0, sizeof(*out_io));
    out_io->context = ctx;
    out_io->imageReadAt = local_img_read_at;
    out_io->isCancelled = local_img_is_cancelled;
    out_io->setInterrupted = local_img_set_interrupted;
    out_io->contextClose = local_img_context_close;
    return ctx;
}

typedef struct TreeFileHandle {
    bool is_memory;
    int fd;
    const uint8_t *mem_data;
    size_t mem_len;
    uint8_t marker_byte;
} TreeFileHandle;

typedef struct TreeDirHandle {
    bool is_synthetic;
    DIR *dir;
    const char *entries[4];
    int count;
    int index;
} TreeDirHandle;

static const char *strip_leading_slashes(const char *p) {
    while (p && *p == '/') {
        p++;
    }
    return p ? p : "";
}

static bool wait_if_blocked_tree(BlurayLocalTreeCtx *ctx) {
    pthread_mutex_lock(&ctx->mu);
    if (!ctx->block_next_read) {
        bool is_int = atomic_load(&ctx->interrupted);
        pthread_mutex_unlock(&ctx->mu);
        return !is_int;
    }
    ctx->block_next_read = false;
    uint64_t gen = atomic_load(&ctx->generation);
    ctx->read_entered = true;
    pthread_cond_broadcast(&ctx->entered_cond);

    struct timespec deadline;
    clock_gettime(CLOCK_REALTIME, &deadline);
    deadline.tv_sec += 10;

    bool ok = true;
    while (!atomic_load(&ctx->interrupted) && atomic_load(&ctx->generation) == gen) {
        int rc = pthread_cond_timedwait(&ctx->wake_cond, &ctx->mu, &deadline);
        if (rc == ETIMEDOUT) {
            break;
        }
    }
    if (atomic_load(&ctx->interrupted) || atomic_load(&ctx->generation) != gen) {
        ok = false;
    }
    pthread_mutex_unlock(&ctx->mu);
    return ok;
}

static void *local_tree_file_open(void *context, const char *relative_path, int64_t *size) {
    BlurayLocalTreeCtx *ctx = (BlurayLocalTreeCtx *)context;
    if (!ctx || !relative_path || !size || atomic_load(&ctx->interrupted)) {
        return NULL;
    }
    const char *norm = strip_leading_slashes(relative_path);
    if (ctx->inject_aacs && strcmp(norm, "AACS/Unit_Key_RO.inf") == 0) {
        TreeFileHandle *h = (TreeFileHandle *)calloc(1, sizeof(*h));
        if (!h) return NULL;
        h->is_memory = true;
        h->fd = -1;
        h->marker_byte = 0;
        h->mem_data = &h->marker_byte;
        h->mem_len = 1;
        *size = 1;
        ctx->file_open_calls++;
        return h;
    }
    if (ctx->meta_xml && strcmp(norm, "BDMV/META/DL/bdmt_eng.xml") == 0) {
        TreeFileHandle *h = (TreeFileHandle *)calloc(1, sizeof(*h));
        if (!h) return NULL;
        h->is_memory = true;
        h->fd = -1;
        h->mem_data = ctx->meta_xml;
        h->mem_len = ctx->meta_xml_len;
        *size = (int64_t)ctx->meta_xml_len;
        ctx->file_open_calls++;
        return h;
    }
    char full[PATH_MAX];
    int n = snprintf(full, sizeof(full), "%s/%s", ctx->root, norm);
    if (n < 0 || (size_t)n >= sizeof(full)) {
        return NULL;
    }
    int fd = open(full, O_RDONLY);
    if (fd < 0) {
        return NULL;
    }
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(fd);
        return NULL;
    }
    TreeFileHandle *h = (TreeFileHandle *)calloc(1, sizeof(*h));
    if (!h) {
        close(fd);
        return NULL;
    }
    h->is_memory = false;
    h->fd = fd;
    *size = (int64_t)st.st_size;
    ctx->file_open_calls++;
    return h;
}

static int64_t local_tree_file_read(void *context, void *file, int64_t offset, uint8_t *buffer, int64_t count) {
    BlurayLocalTreeCtx *ctx = (BlurayLocalTreeCtx *)context;
    TreeFileHandle *h = (TreeFileHandle *)file;
    if (!ctx || !h || offset < 0 || count < 0) {
        return -1;
    }
    ctx->read_calls++;
    if (!wait_if_blocked_tree(ctx)) {
        return -1;
    }
    if (atomic_load(&ctx->interrupted)) {
        return -1;
    }
    if (h->is_memory) {
        if ((uint64_t)offset >= (uint64_t)h->mem_len) {
            return 0;
        }
        size_t avail = h->mem_len - (size_t)offset;
        size_t to_copy = (size_t)count < avail ? (size_t)count : avail;
        memcpy(buffer, h->mem_data + offset, to_copy);
        return (int64_t)to_copy;
    }
    ssize_t got = pread(h->fd, buffer, (size_t)count, (off_t)offset);
    return got < 0 ? -1 : (int64_t)got;
}

static void local_tree_file_close(void *context, void *file) {
    BlurayLocalTreeCtx *ctx = (BlurayLocalTreeCtx *)context;
    TreeFileHandle *h = (TreeFileHandle *)file;
    if (!h) {
        return;
    }
    if (!h->is_memory && h->fd >= 0) {
        close(h->fd);
    }
    if (ctx) {
        ctx->file_close_calls++;
    }
    free(h);
}

static void *local_tree_dir_open(void *context, const char *relative_path) {
    BlurayLocalTreeCtx *ctx = (BlurayLocalTreeCtx *)context;
    if (!ctx || !relative_path || atomic_load(&ctx->interrupted)) {
        return NULL;
    }
    const char *norm = strip_leading_slashes(relative_path);
    if (ctx->inject_aacs && strcmp(norm, "AACS") == 0) {
        TreeDirHandle *d = (TreeDirHandle *)calloc(1, sizeof(*d));
        if (!d) return NULL;
        d->is_synthetic = true;
        d->entries[0] = "Unit_Key_RO.inf";
        d->count = 1;
        ctx->dir_open_calls++;
        return d;
    }
    if (ctx->meta_xml && strcmp(norm, "BDMV/META/DL") == 0) {
        TreeDirHandle *d = (TreeDirHandle *)calloc(1, sizeof(*d));
        if (!d) return NULL;
        d->is_synthetic = true;
        d->entries[0] = "bdmt_eng.xml";
        d->count = 1;
        ctx->dir_open_calls++;
        return d;
    }
    char full[PATH_MAX];
    int n = norm[0] == '\0'
        ? snprintf(full, sizeof(full), "%s", ctx->root)
        : snprintf(full, sizeof(full), "%s/%s", ctx->root, norm);
    if (n < 0 || (size_t)n >= sizeof(full)) {
        return NULL;
    }
    DIR *dir = opendir(full);
    if (!dir) {
        return NULL;
    }
    TreeDirHandle *d = (TreeDirHandle *)calloc(1, sizeof(*d));
    if (!d) {
        closedir(dir);
        return NULL;
    }
    d->is_synthetic = false;
    d->dir = dir;
    ctx->dir_open_calls++;
    return d;
}

static int local_tree_dir_next(void *context, void *directory, char *name, size_t capacity) {
    (void)context;
    TreeDirHandle *d = (TreeDirHandle *)directory;
    if (!d || !name || capacity == 0) {
        return -1;
    }
    if (d->is_synthetic) {
        if (d->index >= d->count) {
            return 1;
        }
        const char *entry = d->entries[d->index++];
        size_t len = strlen(entry);
        if (len >= capacity) {
            return -1;
        }
        memcpy(name, entry, len + 1);
        return 0;
    }
    struct dirent *ent;
    do {
        errno = 0;
        ent = readdir(d->dir);
        if (!ent) {
            return errno ? -1 : 1;
        }
    } while (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0);
    size_t len = strlen(ent->d_name);
    if (len >= capacity) {
        return -1;
    }
    memcpy(name, ent->d_name, len + 1);
    return 0;
}

static void local_tree_dir_close(void *context, void *directory) {
    BlurayLocalTreeCtx *ctx = (BlurayLocalTreeCtx *)context;
    TreeDirHandle *d = (TreeDirHandle *)directory;
    if (!d) {
        return;
    }
    if (!d->is_synthetic && d->dir) {
        closedir(d->dir);
    }
    if (ctx) {
        ctx->dir_close_calls++;
    }
    free(d);
}

static bool local_tree_is_cancelled(void *context) {
    BlurayLocalTreeCtx *ctx = (BlurayLocalTreeCtx *)context;
    return !ctx || atomic_load(&ctx->interrupted);
}

static void local_tree_set_interrupted(void *context, bool interrupted) {
    BlurayLocalTreeCtx *ctx = (BlurayLocalTreeCtx *)context;
    if (!ctx) {
        return;
    }
    pthread_mutex_lock(&ctx->mu);
    atomic_store(&ctx->interrupted, interrupted);
    if (interrupted) {
        atomic_fetch_add(&ctx->generation, 1);
    }
    pthread_cond_broadcast(&ctx->wake_cond);
    pthread_mutex_unlock(&ctx->mu);
}

static void local_tree_context_close(void *context) {
    BlurayLocalTreeCtx *ctx = (BlurayLocalTreeCtx *)context;
    if (!ctx) {
        return;
    }
    if (ctx->close_counter) {
        (*ctx->close_counter)++;
    }
    pthread_cond_destroy(&ctx->entered_cond);
    pthread_cond_destroy(&ctx->wake_cond);
    pthread_mutex_destroy(&ctx->mu);
    free(ctx);
}

BlurayLocalTreeCtx *bluray_local_tree_ctx_create(
    const char *root,
    const uint8_t *meta_xml,
    size_t meta_xml_len,
    bool inject_aacs,
    int *close_counter,
    PBBlurayIOCallbacks *out_io
) {
    if (!root || strlen(root) >= PATH_MAX) {
        return NULL;
    }
    BlurayLocalTreeCtx *ctx = (BlurayLocalTreeCtx *)calloc(1, sizeof(*ctx));
    if (!ctx) {
        return NULL;
    }
    strcpy(ctx->root, root);
    ctx->meta_xml = meta_xml;
    ctx->meta_xml_len = meta_xml_len;
    ctx->inject_aacs = inject_aacs;
    ctx->close_counter = close_counter;
    atomic_init(&ctx->interrupted, false);
    atomic_init(&ctx->generation, 0);
    pthread_mutex_init(&ctx->mu, NULL);
    pthread_cond_init(&ctx->entered_cond, NULL);
    pthread_cond_init(&ctx->wake_cond, NULL);

    memset(out_io, 0, sizeof(*out_io));
    out_io->context = ctx;
    out_io->fileOpen = local_tree_file_open;
    out_io->fileReadAt = local_tree_file_read;
    out_io->fileClose = local_tree_file_close;
    out_io->directoryOpen = local_tree_dir_open;
    out_io->directoryNext = local_tree_dir_next;
    out_io->directoryClose = local_tree_dir_close;
    out_io->isCancelled = local_tree_is_cancelled;
    out_io->setInterrupted = local_tree_set_interrupted;
    out_io->contextClose = local_tree_context_close;
    return ctx;
}

static void put_be16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v >> 8);
    p[1] = (uint8_t)(v & 0xFF);
}

static void put_be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)((v >> 16) & 0xFF);
    p[2] = (uint8_t)((v >> 8) & 0xFF);
    p[3] = (uint8_t)(v & 0xFF);
}

static bool write_all_file(const char *path, const uint8_t *data, size_t len) {
    FILE *fp = fopen(path, "wb");
    if (!fp) {
        return false;
    }
    bool ok = (len == 0) || (fwrite(data, 1, len, fp) == len);
    fclose(fp);
    return ok;
}

bool bluray_create_synthetic_bdmv(char *out_dir, size_t out_cap) {
    char tmpl[] = "/tmp/enchron-synth-bdmv-XXXXXX";
    char *dir = mkdtemp(tmpl);
    if (!dir || strlen(dir) >= out_cap) {
        return false;
    }
    strcpy(out_dir, dir);

    char sub[PATH_MAX];
    const char *dirs[] = {
        "BDMV",
        "BDMV/PLAYLIST",
        "BDMV/CLIPINF",
        "BDMV/STREAM",
        "BDMV/META",
        "BDMV/META/DL",
        NULL
    };
    for (int i = 0; dirs[i] != NULL; ++i) {
        snprintf(sub, sizeof(sub), "%s/%s", out_dir, dirs[i]);
        if (mkdir(sub, 0755) != 0) {
            bluray_remove_tree(out_dir);
            return false;
        }
    }

    uint8_t index_buf[128];
    memset(index_buf, 0, sizeof(index_buf));
    memcpy(index_buf, "INDX0200", 8);
    put_be32(index_buf + 8, 78);
    put_be32(index_buf + 12, 0);
    put_be32(index_buf + 40, 34);
    put_be32(index_buf + 78, 38);
    index_buf[82] = 0x40;
    index_buf[86] = 0x40;
    put_be16(index_buf + 88, 0);
    index_buf[94] = 0x40;
    index_buf[98] = 0x40;
    put_be16(index_buf + 100, 0);
    put_be16(index_buf + 106, 1);
    index_buf[108] = 0x40;
    put_be16(index_buf + 114, 0);
    snprintf(sub, sizeof(sub), "%s/BDMV/index.bdmv", out_dir);
    if (!write_all_file(sub, index_buf, 120)) {
        bluray_remove_tree(out_dir);
        return false;
    }

    uint8_t mobj_buf[80];
    memset(mobj_buf, 0, sizeof(mobj_buf));
    memcpy(mobj_buf, "MOBJ0200", 8);
    put_be32(mobj_buf + 40, 22);
    put_be16(mobj_buf + 48, 1);
    put_be16(mobj_buf + 52, 1);
    put_be32(mobj_buf + 54, 0x22820000);
    put_be32(mobj_buf + 58, 0);
    put_be32(mobj_buf + 62, 0);
    snprintf(sub, sizeof(sub), "%s/BDMV/MovieObject.bdmv", out_dir);
    if (!write_all_file(sub, mobj_buf, 66)) {
        bluray_remove_tree(out_dir);
        return false;
    }

    uint8_t mpls_buf[256];
    memset(mpls_buf, 0, sizeof(mpls_buf));
    memcpy(mpls_buf, "MPLS0200", 8);
    put_be32(mpls_buf + 8, 58);
    put_be32(mpls_buf + 12, 134);
    put_be32(mpls_buf + 16, 0);
    put_be32(mpls_buf + 40, 14);
    mpls_buf[45] = 1;
    put_be32(mpls_buf + 58, 72);
    put_be16(mpls_buf + 64, 1);
    put_be16(mpls_buf + 66, 0);
    put_be16(mpls_buf + 68, 64);
    memcpy(mpls_buf + 70, "00000", 5);
    memcpy(mpls_buf + 75, "M2TS", 4);
    mpls_buf[80] = 0x01;
    put_be32(mpls_buf + 82, 45000);
    put_be32(mpls_buf + 86, 135000);
    put_be16(mpls_buf + 102, 30);
    mpls_buf[106] = 1;
    mpls_buf[118] = 9;
    mpls_buf[119] = 1;
    put_be16(mpls_buf + 120, 0x1011);
    mpls_buf[128] = 5;
    mpls_buf[129] = 0x1B;
    mpls_buf[130] = (6 << 4) | 1;
    put_be32(mpls_buf + 134, 16);
    put_be16(mpls_buf + 138, 1);
    mpls_buf[141] = 1;
    put_be16(mpls_buf + 142, 0);
    put_be32(mpls_buf + 144, 45000);
    put_be16(mpls_buf + 148, 0xFFFF);
    snprintf(sub, sizeof(sub), "%s/BDMV/PLAYLIST/00000.mpls", out_dir);
    if (!write_all_file(sub, mpls_buf, 154)) {
        bluray_remove_tree(out_dir);
        return false;
    }

    uint8_t clpi_buf[384];
    memset(clpi_buf, 0, sizeof(clpi_buf));
    memcpy(clpi_buf, "HDMV0200", 8);
    put_be32(clpi_buf + 8, 220);
    put_be32(clpi_buf + 12, 248);
    put_be32(clpi_buf + 16, 296);
    put_be32(clpi_buf + 20, 334);
    put_be32(clpi_buf + 24, 0);
    put_be32(clpi_buf + 40, 176);
    clpi_buf[46] = 1;
    clpi_buf[47] = 1;
    put_be32(clpi_buf + 52, 48000000);
    put_be32(clpi_buf + 56, 32);
    put_be32(clpi_buf + 220, 22);
    clpi_buf[225] = 1;
    put_be32(clpi_buf + 226, 0);
    clpi_buf[230] = 1;
    clpi_buf[231] = 0;
    put_be16(clpi_buf + 232, 0x1001);
    put_be32(clpi_buf + 234, 0);
    put_be32(clpi_buf + 238, 45000);
    put_be32(clpi_buf + 242, 135000);
    put_be32(clpi_buf + 248, 36);
    clpi_buf[253] = 1;
    put_be32(clpi_buf + 254, 0);
    put_be16(clpi_buf + 258, 0x0100);
    clpi_buf[260] = 1;
    clpi_buf[261] = 0;
    put_be16(clpi_buf + 262, 0x1011);
    clpi_buf[264] = 21;
    clpi_buf[265] = 0x1B;
    clpi_buf[266] = (6 << 4) | 1;
    put_be32(clpi_buf + 296, 34);
    clpi_buf[301] = 1;
    clpi_buf[303] = 1;
    put_be16(clpi_buf + 304, 0x1011);
    put_be16(clpi_buf + 306, 0x0004);
    put_be16(clpi_buf + 308, 0x0004);
    put_be16(clpi_buf + 310, 0x0001);
    put_be32(clpi_buf + 312, 14);
    put_be32(clpi_buf + 316, 12);
    put_be32(clpi_buf + 334, 0);
    snprintf(sub, sizeof(sub), "%s/BDMV/CLIPINF/00000.clpi", out_dir);
    if (!write_all_file(sub, clpi_buf, 338)) {
        bluray_remove_tree(out_dir);
        return false;
    }

    uint8_t m2ts_buf[32 * 192];
    memset(m2ts_buf, 0, sizeof(m2ts_buf));
    for (int i = 0; i < 32; ++i) {
        uint8_t *pkt = m2ts_buf + (size_t)i * 192;
        pkt[0] = 0x00;
        pkt[1] = 0x00;
        pkt[2] = 0x00;
        pkt[3] = (uint8_t)i;
        pkt[4] = 0x47;
        pkt[5] = 0x10;
        pkt[6] = 0x11;
        pkt[7] = (uint8_t)(0x10 | (i & 0x0F));
    }
    snprintf(sub, sizeof(sub), "%s/BDMV/STREAM/00000.m2ts", out_dir);
    if (!write_all_file(sub, m2ts_buf, sizeof(m2ts_buf))) {
        bluray_remove_tree(out_dir);
        return false;
    }

    return true;
}

void bluray_remove_tree(const char *path) {
    if (!path || path[0] == '\0') {
        return;
    }
    struct stat st;
    if (lstat(path, &st) != 0) {
        return;
    }
    if (!S_ISDIR(st.st_mode)) {
        unlink(path);
        return;
    }
    DIR *d = opendir(path);
    if (d) {
        struct dirent *ent;
        while ((ent = readdir(d)) != NULL) {
            if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) {
                continue;
            }
            char child[PATH_MAX];
            snprintf(child, sizeof(child), "%s/%s", path, ent->d_name);
            bluray_remove_tree(child);
        }
        closedir(d);
    }
    rmdir(path);
}
