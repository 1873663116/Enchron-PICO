#include "enchron_jni_common.h"
#include "enchron_trace.h"

#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <smb2/smb2.h>
#include <smb2/libsmb2.h>
#include <smb2/libsmb2-raw.h>
#include <smb2/libsmb2-dcerpc.h>
#include <smb2/libsmb2-dcerpc-srvsvc.h>

typedef struct EnchronSmbSession {
    pthread_mutex_t lock;
    struct smb2_context *ctx;
} EnchronSmbSession;

typedef struct ShareEnumWaiter {
    int finished;
    int status;
    EnchronStrBuf json;
} ShareEnumWaiter;

static void share_enum_cb(struct smb2_context *smb2, int status, void *command_data, void *private_data) {
    ShareEnumWaiter *w = (ShareEnumWaiter *)private_data;
    w->status = status;
    if (status == 0 && command_data) {
        struct srvsvc_NetrShareEnum_rep *rep = (struct srvsvc_NetrShareEnum_rep *)command_data;
        if (rep->ses.Level == SHARE_INFO_1 && rep->ses.ShareInfo.Level1.Buffer) {
            uint32_t n = rep->ses.ShareInfo.Level1.EntriesRead;
            int emitted = 0;
            for (uint32_t i = 0; i < n; ++i) {
                const char *name = rep->ses.ShareInfo.Level1.Buffer->share_info_1[i].netname.utf8;
                uint32_t type = rep->ses.ShareInfo.Level1.Buffer->share_info_1[i].type;
                if (!name || name[0] == '\0') continue;
                size_t len = strlen(name);
                if (name[len - 1] == '$') continue;
                if ((type & SHARE_TYPE_HIDDEN) != 0) continue;
                if (emitted > 0) enchron_sb_append(&w->json, ",");
                enchron_sb_append_json_str(&w->json, name);
                emitted++;
            }
        }
        smb2_free_data(smb2, rep);
    }
    w->finished = 1;
}

static void format_smb_server(const char *host, int port, char *out, size_t out_size) {
    if (!host || !out || out_size == 0) {
        return;
    }
    if (port > 0 && port <= 65535 && port != 445) {
        if (strchr(host, ':') != NULL && host[0] != '[') {
            snprintf(out, out_size, "[%s]:%d", host, port);
        } else {
            snprintf(out, out_size, "%s:%d", host, port);
        }
    } else {
        snprintf(out, out_size, "%s", host);
    }
}

static struct smb2_context *configure_smb_context(
    const char *user,
    const char *password,
    const char *domain
) {
    struct smb2_context *ctx = smb2_init_context();
    if (!ctx) {
        return NULL;
    }
    smb2_set_timeout(ctx, 10);
    smb2_set_security_mode(ctx, SMB2_NEGOTIATE_SIGNING_ENABLED);
    if (user && user[0] != '\0') {
        smb2_set_user(ctx, user);
    } else {
        smb2_set_user(ctx, "guest");
    }
    if (password && password[0] != '\0') {
        smb2_set_password(ctx, password);
    }
    if (domain && domain[0] != '\0') {
        smb2_set_domain(ctx, domain);
    }
    return ctx;
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSmb2Bridge_nativeListShares(
    JNIEnv *env,
    jobject thiz,
    jstring jhost,
    jint port,
    jstring juser,
    jstring jpassword,
    jstring jdomain
) {
    (void)thiz;
    const char *host = jhost ? (*env)->GetStringUTFChars(env, jhost, NULL) : NULL;
    const char *user = juser ? (*env)->GetStringUTFChars(env, juser, NULL) : NULL;
    const char *pass = jpassword ? (*env)->GetStringUTFChars(env, jpassword, NULL) : NULL;
    const char *dom = jdomain ? (*env)->GetStringUTFChars(env, jdomain, NULL) : NULL;

    EnchronStrBuf out;
    enchron_sb_init(&out);

    char server[512];
    server[0] = '\0';
    if (host) {
        format_smb_server(host, (int)port, server, sizeof(server));
    }

    struct smb2_context *ctx = configure_smb_context(user, pass, dom);
    if (!ctx || !host || server[0] == '\0') {
        enchron_sb_append(&out, "{\"ok\":false,\"error\":\"invalid arguments\",\"shares\":[]}");
    } else if (smb2_connect_share(ctx, server, "IPC$", user && user[0] ? user : "guest") != 0) {
        enchron_sb_append(&out, "{\"ok\":false,\"error\":");
        enchron_sb_append_json_str(&out, smb2_get_error(ctx));
        enchron_sb_append(&out, ",\"shares\":[]}");
    } else {
        ShareEnumWaiter waiter;
        memset(&waiter, 0, sizeof(waiter));
        enchron_sb_init(&waiter.json);
        if (smb2_share_enum_async(ctx, SHARE_INFO_1, share_enum_cb, &waiter) != 0) {
            enchron_sb_append(&out, "{\"ok\":false,\"error\":");
            enchron_sb_append_json_str(&out, smb2_get_error(ctx));
            enchron_sb_append(&out, ",\"shares\":[]}");
        } else {
            int loops = 0;
            while (!waiter.finished && loops++ < 100) {
                struct pollfd pfd;
                pfd.fd = smb2_get_fd(ctx);
                pfd.events = (short)smb2_which_events(ctx);
                pfd.revents = 0;
                if (poll(&pfd, 1, 100) < 0) {
                    break;
                }
                if (smb2_service(ctx, pfd.revents) < 0) {
                    break;
                }
            }
            if (waiter.finished && waiter.status == 0) {
                enchron_sb_append(&out, "{\"ok\":true,\"shares\":[");
                enchron_sb_append(&out, waiter.json.data ? waiter.json.data : "");
                enchron_sb_append(&out, "]}");
            } else {
                enchron_sb_append(&out, "{\"ok\":false,\"error\":");
                enchron_sb_append_json_str(&out, smb2_get_error(ctx));
                enchron_sb_append(&out, ",\"shares\":[]}");
            }
        }
        enchron_sb_free(&waiter.json);
        smb2_disconnect_share(ctx);
    }

    if (ctx) smb2_destroy_context(ctx);
    if (host) (*env)->ReleaseStringUTFChars(env, jhost, host);
    if (user) (*env)->ReleaseStringUTFChars(env, juser, user);
    if (pass) (*env)->ReleaseStringUTFChars(env, jpassword, pass);
    if (dom) (*env)->ReleaseStringUTFChars(env, jdomain, dom);

    jstring res = (*env)->NewStringUTF(env, out.data ? out.data : "{}");
    enchron_sb_free(&out);
    return res;
}

JNIEXPORT jlong JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSmb2Bridge_nativeConnect(
    JNIEnv *env,
    jobject thiz,
    jstring jhost,
    jint port,
    jstring jshare,
    jstring juser,
    jstring jpassword,
    jstring jdomain,
    jobjectArray errorOut
) {
    (void)thiz;
    const char *host = jhost ? (*env)->GetStringUTFChars(env, jhost, NULL) : NULL;
    const char *share = jshare ? (*env)->GetStringUTFChars(env, jshare, NULL) : NULL;
    const char *user = juser ? (*env)->GetStringUTFChars(env, juser, NULL) : NULL;
    const char *pass = jpassword ? (*env)->GetStringUTFChars(env, jpassword, NULL) : NULL;
    const char *dom = jdomain ? (*env)->GetStringUTFChars(env, jdomain, NULL) : NULL;

    char err_msg[512];
    err_msg[0] = '\0';
    EnchronSmbSession *s = NULL;
    if (host && host[0] != '\0' && share && share[0] != '\0') {
        char server[512];
        format_smb_server(host, (int)port, server, sizeof(server));
        struct smb2_context *ctx = configure_smb_context(user, pass, dom);
        if (ctx) {
            if (smb2_connect_share(ctx, server, share, user && user[0] ? user : "guest") == 0) {
                s = (EnchronSmbSession *)calloc(1, sizeof(EnchronSmbSession));
                if (s) {
                    pthread_mutex_init(&s->lock, NULL);
                    s->ctx = ctx;
                } else {
                    snprintf(err_msg, sizeof(err_msg), "out of memory");
                    smb2_disconnect_share(ctx);
                    smb2_destroy_context(ctx);
                }
            } else {
                const char *detail = smb2_get_error(ctx);
                snprintf(err_msg, sizeof(err_msg), "%s", (detail && detail[0] != '\0') ? detail : "smb2_connect_share failed");
                smb2_destroy_context(ctx);
            }
        } else {
            snprintf(err_msg, sizeof(err_msg), "smb2_init_context failed");
        }
    } else {
        snprintf(err_msg, sizeof(err_msg), "invalid host or share");
    }

    if (!s && errorOut && (*env)->GetArrayLength(env, errorOut) > 0 && err_msg[0] != '\0') {
        jstring jerr = (*env)->NewStringUTF(env, err_msg);
        if (jerr) {
            (*env)->SetObjectArrayElement(env, errorOut, 0, jerr);
            (*env)->DeleteLocalRef(env, jerr);
        }
    }

    if (host) (*env)->ReleaseStringUTFChars(env, jhost, host);
    if (share) (*env)->ReleaseStringUTFChars(env, jshare, share);
    if (user) (*env)->ReleaseStringUTFChars(env, juser, user);
    if (pass) (*env)->ReleaseStringUTFChars(env, jpassword, pass);
    if (dom) (*env)->ReleaseStringUTFChars(env, jdomain, dom);

    return (jlong)(intptr_t)s;
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSmb2Bridge_nativeListDirectory(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jstring jpath
) {
    (void)thiz;
    EnchronSmbSession *s = (EnchronSmbSession *)(intptr_t)handle;
    if (!s || !s->ctx) {
        return (*env)->NewStringUTF(env, "{\"ok\":false,\"entries\":[]}");
    }
    const char *path = jpath ? (*env)->GetStringUTFChars(env, jpath, NULL) : "";
    const char *trimmed = path;
    while (*trimmed == '/') trimmed++;

    EnchronStrBuf sb;
    enchron_sb_init(&sb);

    pthread_mutex_lock(&s->lock);
    struct smb2dir *dir = smb2_opendir(s->ctx, trimmed);
    if (!dir) {
        enchron_sb_append(&sb, "{\"ok\":false,\"error\":");
        enchron_sb_append_json_str(&sb, smb2_get_error(s->ctx));
        enchron_sb_append(&sb, ",\"entries\":[]}");
    } else {
        enchron_sb_append(&sb, "{\"ok\":true,\"entries\":[");
        int emitted = 0;
        struct smb2dirent *ent;
        while ((ent = smb2_readdir(s->ctx, dir)) != NULL) {
            if (!ent->name || strcmp(ent->name, ".") == 0 || strcmp(ent->name, "..") == 0) {
                continue;
            }
            if (emitted > 0) enchron_sb_append(&sb, ",");
            bool is_dir = ent->st.smb2_type == SMB2_TYPE_DIRECTORY;
            enchron_sb_append(&sb, "{\"name\":");
            enchron_sb_append_json_str(&sb, ent->name);
            enchron_sb_append_fmt(
                &sb,
                ",\"isDirectory\":%s,\"size\":%llu,\"mtimeSec\":%llu}",
                is_dir ? "true" : "false",
                (unsigned long long)ent->st.smb2_size,
                (unsigned long long)ent->st.smb2_mtime
            );
            emitted++;
        }
        smb2_closedir(s->ctx, dir);
        enchron_sb_append(&sb, "]}");
    }
    pthread_mutex_unlock(&s->lock);

    if (jpath && path) (*env)->ReleaseStringUTFChars(env, jpath, path);
    jstring out = (*env)->NewStringUTF(env, sb.data ? sb.data : "{}");
    enchron_sb_free(&sb);
    return out;
}

JNIEXPORT jlongArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSmb2Bridge_nativeOpenFile(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jstring jpath
) {
    (void)thiz;
    EnchronSmbSession *s = (EnchronSmbSession *)(intptr_t)handle;
    jlong res[2] = {0, -1};
    if (s && s->ctx && jpath) {
        const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
        const char *trimmed = path;
        while (*trimmed == '/') trimmed++;
        pthread_mutex_lock(&s->lock);
        struct smb2fh *fh = smb2_open(s->ctx, trimmed, O_RDONLY);
        if (fh) {
            struct smb2_stat_64 st;
            memset(&st, 0, sizeof(st));
            if (smb2_fstat(s->ctx, fh, &st) == 0) {
                res[1] = (jlong)st.smb2_size;
            }
            res[0] = (jlong)(intptr_t)fh;
        }
        pthread_mutex_unlock(&s->lock);
        (*env)->ReleaseStringUTFChars(env, jpath, path);
    }
    jlongArray out = (*env)->NewLongArray(env, 2);
    if (out) (*env)->SetLongArrayRegion(env, out, 0, 2, res);
    return out;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSmb2Bridge_nativePreadFile(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jlong fileHandle,
    jlong offset,
    jbyteArray buffer,
    jint length
) {
    (void)thiz;
    EnchronSmbSession *s = (EnchronSmbSession *)(intptr_t)handle;
    struct smb2fh *fh = (struct smb2fh *)(intptr_t)fileHandle;
    if (!s || !s->ctx || !fh || !buffer || offset < 0 || length <= 0) {
        return -1;
    }
    uint8_t *tmp = (uint8_t *)malloc((size_t)length);
    if (!tmp) {
        return -1;
    }
    enchron_trace_begin("enchron.smb2.pread");
    pthread_mutex_lock(&s->lock);
    int total = 0;
    while (total < length) {
        uint32_t want = (uint32_t)(length - total);
        if (want > 65536U) want = 65536U;
        int got = smb2_pread(s->ctx, fh, tmp + total, want, (uint64_t)(offset + total));
        if (got < 0) {
            if (total == 0) total = -1;
            break;
        }
        if (got == 0) {
            break;
        }
        total += got;
        if ((uint32_t)got < want) {
            break;
        }
    }
    pthread_mutex_unlock(&s->lock);
    if (total > 0) {
        (*env)->SetByteArrayRegion(env, buffer, 0, total, (const jbyte *)tmp);
    }
    free(tmp);
    enchron_trace_end();
    return (jint)total;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSmb2Bridge_nativeCloseFile(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jlong fileHandle
) {
    (void)env;
    (void)thiz;
    EnchronSmbSession *s = (EnchronSmbSession *)(intptr_t)handle;
    struct smb2fh *fh = (struct smb2fh *)(intptr_t)fileHandle;
    if (s && s->ctx && fh) {
        pthread_mutex_lock(&s->lock);
        smb2_close(s->ctx, fh);
        pthread_mutex_unlock(&s->lock);
    }
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeSmb2Bridge_nativeDisconnect(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    EnchronSmbSession *s = (EnchronSmbSession *)(intptr_t)handle;
    if (!s) {
        return;
    }
    pthread_mutex_lock(&s->lock);
    if (s->ctx) {
        smb2_disconnect_share(s->ctx);
        smb2_destroy_context(s->ctx);
        s->ctx = NULL;
    }
    pthread_mutex_unlock(&s->lock);
    pthread_mutex_destroy(&s->lock);
    free(s);
}
