#include "enchron_jni_common.h"

#include <android/log.h>
#include <arpa/inet.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <Limelight.h>
#include <openssl/bio.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/rsa.h>
#include <openssl/sha.h>
#include <openssl/x509.h>
#include <opus/opus.h>
#include <opus/opus_multistream.h>

typedef struct MoonlightGlobalState {
    pthread_mutex_t conn_lock;
    pthread_mutex_t cb_lock;
    pthread_mutex_t video_lock;
    pthread_mutex_t audio_lock;
    jobject callback_ref;
    jmethodID on_video_setup_mid;
    jmethodID on_video_frame_mid;
    jmethodID on_audio_init_mid;
    jmethodID on_audio_samples_mid;
    jmethodID on_stage_starting_mid;
    jmethodID on_stage_complete_mid;
    jmethodID on_stage_failed_mid;
    jmethodID on_connection_started_mid;
    jmethodID on_connection_terminated_mid;
    jmethodID on_rumble_mid;
    jmethodID on_rumble_triggers_mid;
    jmethodID on_set_motion_event_state_mid;
    jmethodID on_set_controller_led_mid;
    jmethodID on_connection_status_update_mid;
    jmethodID on_hdr_mode_mid;
    OpusMSDecoder *opus_decoder;
    int audio_sample_rate;
    int audio_channels;
    int audio_samples_per_frame;
    int16_t *pcm_buf;
    int pcm_buf_samples;
    uint8_t *video_buf;
    int video_buf_cap;
} MoonlightGlobalState;

static MoonlightGlobalState g_ml = {
    .conn_lock = PTHREAD_MUTEX_INITIALIZER,
    .cb_lock = PTHREAD_MUTEX_INITIALIZER,
    .video_lock = PTHREAD_MUTEX_INITIALIZER,
    .audio_lock = PTHREAD_MUTEX_INITIALIZER
};

static bool acquire_callback_local_ref(
    JNIEnv *env,
    jobject *out_ref,
    const jmethodID *mid_slot,
    jmethodID *out_mid
) {
    *out_ref = NULL;
    *out_mid = NULL;
    if (!env || !mid_slot) {
        return false;
    }
    pthread_mutex_lock(&g_ml.cb_lock);
    jobject local_ref = g_ml.callback_ref ? (*env)->NewLocalRef(env, g_ml.callback_ref) : NULL;
    jmethodID mid = local_ref ? *mid_slot : NULL;
    pthread_mutex_unlock(&g_ml.cb_lock);
    if (!local_ref || !mid) {
        if (local_ref) {
            (*env)->DeleteLocalRef(env, local_ref);
        }
        return false;
    }
    *out_ref = local_ref;
    *out_mid = mid;
    return true;
}

static void clear_callbacks_locked(JNIEnv *env) {
    if (g_ml.callback_ref) {
        (*env)->DeleteGlobalRef(env, g_ml.callback_ref);
        g_ml.callback_ref = NULL;
    }
    g_ml.on_video_setup_mid = NULL;
    g_ml.on_video_frame_mid = NULL;
    g_ml.on_audio_init_mid = NULL;
    g_ml.on_audio_samples_mid = NULL;
    g_ml.on_stage_starting_mid = NULL;
    g_ml.on_stage_complete_mid = NULL;
    g_ml.on_stage_failed_mid = NULL;
    g_ml.on_connection_started_mid = NULL;
    g_ml.on_connection_terminated_mid = NULL;
    g_ml.on_rumble_mid = NULL;
    g_ml.on_rumble_triggers_mid = NULL;
    g_ml.on_set_motion_event_state_mid = NULL;
    g_ml.on_set_controller_led_mid = NULL;
    g_ml.on_connection_status_update_mid = NULL;
    g_ml.on_hdr_mode_mid = NULL;
}

static int ml_video_setup(int videoFormat, int width, int height, int redrawRate, void *context, int drFlags) {
    (void)context;
    (void)drFlags;
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_video_setup_mid, &mid)) {
        (*env)->CallVoidMethod(
            env,
            cb,
            mid,
            (jint)videoFormat,
            (jint)width,
            (jint)height,
            (jint)redrawRate
        );
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
    return 0;
}

static void ml_video_start(void) {}
static void ml_video_stop(void) {}

static void ml_video_cleanup(void) {
    pthread_mutex_lock(&g_ml.video_lock);
    free(g_ml.video_buf);
    g_ml.video_buf = NULL;
    g_ml.video_buf_cap = 0;
    pthread_mutex_unlock(&g_ml.video_lock);
}

static int ml_video_submit_du(PDECODE_UNIT decodeUnit) {
    if (!decodeUnit || decodeUnit->fullLength <= 0) {
        return DR_OK;
    }
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (!acquire_callback_local_ref(env, &cb, &g_ml.on_video_frame_mid, &mid)) {
        enchron_detach_env(did_attach);
        return DR_OK;
    }

    jbyteArray arr = NULL;
    pthread_mutex_lock(&g_ml.video_lock);
    if (g_ml.video_buf_cap < decodeUnit->fullLength) {
        uint8_t *grown = (uint8_t *)realloc(g_ml.video_buf, (size_t)decodeUnit->fullLength);
        if (!grown) {
            pthread_mutex_unlock(&g_ml.video_lock);
            (*env)->DeleteLocalRef(env, cb);
            enchron_detach_env(did_attach);
            return DR_NEED_IDR;
        }
        g_ml.video_buf = grown;
        g_ml.video_buf_cap = decodeUnit->fullLength;
    }
    int offset = 0;
    for (PLENTRY entry = decodeUnit->bufferList; entry != NULL; entry = entry->next) {
        if (entry->data && entry->length > 0 && offset + entry->length <= g_ml.video_buf_cap) {
            memcpy(g_ml.video_buf + offset, entry->data, (size_t)entry->length);
            offset += entry->length;
        }
    }
    arr = (*env)->NewByteArray(env, offset);
    if (arr) {
        (*env)->SetByteArrayRegion(env, arr, 0, offset, (const jbyte *)g_ml.video_buf);
    } else if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    pthread_mutex_unlock(&g_ml.video_lock);

    int result = DR_NEED_IDR;
    if (arr) {
        jint rc = (*env)->CallIntMethod(
            env,
            cb,
            mid,
            arr,
            (jint)decodeUnit->frameType,
            (jlong)decodeUnit->presentationTimeUs,
            (jlong)decodeUnit->rtpTimestamp
        );
        (*env)->DeleteLocalRef(env, arr);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            result = DR_NEED_IDR;
        } else {
            result = (int)rc;
        }
    }
    (*env)->DeleteLocalRef(env, cb);
    enchron_detach_env(did_attach);
    return result;
}

static int ml_audio_init(int audioConfiguration, const POPUS_MULTISTREAM_CONFIGURATION opusConfig, void *context, int arFlags) {
    (void)audioConfiguration;
    (void)context;
    (void)arFlags;
    if (!opusConfig) {
        return -1;
    }
    pthread_mutex_lock(&g_ml.audio_lock);
    if (g_ml.opus_decoder) {
        opus_multistream_decoder_destroy(g_ml.opus_decoder);
        g_ml.opus_decoder = NULL;
    }
    int err = 0;
    g_ml.opus_decoder = opus_multistream_decoder_create(
        opusConfig->sampleRate,
        opusConfig->channelCount,
        opusConfig->streams,
        opusConfig->coupledStreams,
        opusConfig->mapping,
        &err
    );
    if (err != OPUS_OK || !g_ml.opus_decoder) {
        pthread_mutex_unlock(&g_ml.audio_lock);
        return -1;
    }
    g_ml.audio_sample_rate = opusConfig->sampleRate;
    g_ml.audio_channels = opusConfig->channelCount;
    g_ml.audio_samples_per_frame = opusConfig->samplesPerFrame;
    int total_samples = opusConfig->samplesPerFrame * opusConfig->channelCount;
    free(g_ml.pcm_buf);
    g_ml.pcm_buf = (int16_t *)calloc((size_t)total_samples, sizeof(int16_t));
    if (!g_ml.pcm_buf) {
        opus_multistream_decoder_destroy(g_ml.opus_decoder);
        g_ml.opus_decoder = NULL;
        g_ml.pcm_buf_samples = 0;
        pthread_mutex_unlock(&g_ml.audio_lock);
        return -1;
    }
    g_ml.pcm_buf_samples = total_samples;
    pthread_mutex_unlock(&g_ml.audio_lock);

    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_audio_init_mid, &mid)) {
        (*env)->CallVoidMethod(
            env,
            cb,
            mid,
            (jint)opusConfig->sampleRate,
            (jint)opusConfig->channelCount,
            (jint)opusConfig->samplesPerFrame
        );
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
    return 0;
}

static void ml_audio_start(void) {}
static void ml_audio_stop(void) {}

static void ml_audio_cleanup(void) {
    pthread_mutex_lock(&g_ml.audio_lock);
    if (g_ml.opus_decoder) {
        opus_multistream_decoder_destroy(g_ml.opus_decoder);
        g_ml.opus_decoder = NULL;
    }
    free(g_ml.pcm_buf);
    g_ml.pcm_buf = NULL;
    g_ml.pcm_buf_samples = 0;
    pthread_mutex_unlock(&g_ml.audio_lock);
}

static void ml_audio_decode_and_play(char *sampleData, int sampleLength) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (!acquire_callback_local_ref(env, &cb, &g_ml.on_audio_samples_mid, &mid)) {
        enchron_detach_env(did_attach);
        return;
    }

    jshortArray arr = NULL;
    pthread_mutex_lock(&g_ml.audio_lock);
    if (g_ml.opus_decoder && g_ml.pcm_buf) {
        int decoded = opus_multistream_decode(
            g_ml.opus_decoder,
            (const unsigned char *)sampleData,
            sampleLength,
            g_ml.pcm_buf,
            g_ml.audio_samples_per_frame,
            0
        );
        if (decoded > 0) {
            int count = decoded * g_ml.audio_channels;
            if (count <= g_ml.pcm_buf_samples) {
                arr = (*env)->NewShortArray(env, count);
                if (arr) {
                    (*env)->SetShortArrayRegion(env, arr, 0, count, (const jshort *)g_ml.pcm_buf);
                } else if ((*env)->ExceptionCheck(env)) {
                    (*env)->ExceptionClear(env);
                }
            }
        }
    }
    pthread_mutex_unlock(&g_ml.audio_lock);

    if (arr) {
        (*env)->CallVoidMethod(env, cb, mid, arr);
        (*env)->DeleteLocalRef(env, arr);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, cb);
    enchron_detach_env(did_attach);
}

static void ml_stage_starting(int stage) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_stage_starting_mid, &mid)) {
        const char *name = LiGetStageName(stage);
        jstring jname = (*env)->NewStringUTF(env, name ? name : "unknown");
        if (jname) {
            (*env)->CallVoidMethod(env, cb, mid, (jint)stage, jname);
            (*env)->DeleteLocalRef(env, jname);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        } else if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_stage_complete(int stage) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_stage_complete_mid, &mid)) {
        const char *name = LiGetStageName(stage);
        jstring jname = (*env)->NewStringUTF(env, name ? name : "unknown");
        if (jname) {
            (*env)->CallVoidMethod(env, cb, mid, (jint)stage, jname);
            (*env)->DeleteLocalRef(env, jname);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        } else if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_stage_failed(int stage, int errorCode) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_stage_failed_mid, &mid)) {
        const char *name = LiGetStageName(stage);
        jstring jname = (*env)->NewStringUTF(env, name ? name : "unknown");
        if (jname) {
            (*env)->CallVoidMethod(env, cb, mid, (jint)stage, jname, (jint)errorCode);
            (*env)->DeleteLocalRef(env, jname);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        } else if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_connection_started(void) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_connection_started_mid, &mid)) {
        (*env)->CallVoidMethod(env, cb, mid);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_connection_terminated(int errorCode) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_connection_terminated_mid, &mid)) {
        (*env)->CallVoidMethod(env, cb, mid, (jint)errorCode);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_rumble(unsigned short controllerNumber, unsigned short lowFreqMotor, unsigned short highFreqMotor) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_rumble_mid, &mid)) {
        (*env)->CallVoidMethod(
            env,
            cb,
            mid,
            (jint)controllerNumber,
            (jint)lowFreqMotor,
            (jint)highFreqMotor
        );
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_rumble_triggers(uint16_t controllerNumber, uint16_t leftTriggerMotor, uint16_t rightTriggerMotor) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_rumble_triggers_mid, &mid)) {
        (*env)->CallVoidMethod(
            env,
            cb,
            mid,
            (jint)controllerNumber,
            (jint)leftTriggerMotor,
            (jint)rightTriggerMotor
        );
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_set_motion_event_state(uint16_t controllerNumber, uint8_t motionType, uint16_t reportRateHz) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_set_motion_event_state_mid, &mid)) {
        (*env)->CallVoidMethod(
            env,
            cb,
            mid,
            (jint)controllerNumber,
            (jint)motionType,
            (jint)reportRateHz
        );
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_set_controller_led(uint16_t controllerNumber, uint8_t r, uint8_t g, uint8_t b) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_set_controller_led_mid, &mid)) {
        (*env)->CallVoidMethod(
            env,
            cb,
            mid,
            (jint)controllerNumber,
            (jint)r,
            (jint)g,
            (jint)b
        );
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_connection_status_update(int connectionStatus) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_connection_status_update_mid, &mid)) {
        (*env)->CallVoidMethod(env, cb, mid, (jint)connectionStatus);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_set_hdr_mode(bool enabled) {
    int did_attach = 0;
    JNIEnv *env = enchron_attach_env(&did_attach);
    jobject cb = NULL;
    jmethodID mid = NULL;
    if (acquire_callback_local_ref(env, &cb, &g_ml.on_hdr_mode_mid, &mid)) {
        (*env)->CallVoidMethod(env, cb, mid, enabled ? JNI_TRUE : JNI_FALSE);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cb);
    }
    enchron_detach_env(did_attach);
}

static void ml_log_message(const char *format, ...) {
    va_list ap;
    va_start(ap, format);
    __android_log_vprint(ANDROID_LOG_INFO, "EnchronMoonlight", format, ap);
    va_end(ap);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeStartConnection(
    JNIEnv *env,
    jobject thiz,
    jstring jaddress,
    jstring jappVersion,
    jstring jgfeVersion,
    jstring jrtspUrl,
    jint serverCodecModeSupport,
    jint width,
    jint height,
    jint fps,
    jint bitrateKbps,
    jint packetSize,
    jint streamingRemotely,
    jint audioConfiguration,
    jint supportedVideoFormats,
    jint colorSpace,
    jint colorRange,
    jbyteArray riAesKey,
    jbyteArray riAesIv,
    jobject callbackObj
) {
    (void)thiz;
    if (!jaddress || !jappVersion || !callbackObj) {
        return -1;
    }
    pthread_mutex_lock(&g_ml.conn_lock);
    pthread_mutex_lock(&g_ml.cb_lock);
    clear_callbacks_locked(env);
    jclass cls = (*env)->GetObjectClass(env, callbackObj);
    g_ml.callback_ref = (*env)->NewGlobalRef(env, callbackObj);
    g_ml.on_video_setup_mid = (*env)->GetMethodID(env, cls, "onVideoSetup", "(IIII)V");
    g_ml.on_video_frame_mid = (*env)->GetMethodID(env, cls, "onVideoFrame", "([BIJJ)I");
    g_ml.on_audio_init_mid = (*env)->GetMethodID(env, cls, "onAudioInit", "(III)V");
    g_ml.on_audio_samples_mid = (*env)->GetMethodID(env, cls, "onAudioSamples", "([S)V");
    g_ml.on_stage_starting_mid = (*env)->GetMethodID(env, cls, "onStageStarting", "(ILjava/lang/String;)V");
    g_ml.on_stage_complete_mid = (*env)->GetMethodID(env, cls, "onStageComplete", "(ILjava/lang/String;)V");
    g_ml.on_stage_failed_mid = (*env)->GetMethodID(env, cls, "onStageFailed", "(ILjava/lang/String;I)V");
    g_ml.on_connection_started_mid = (*env)->GetMethodID(env, cls, "onConnectionStarted", "()V");
    g_ml.on_connection_terminated_mid = (*env)->GetMethodID(env, cls, "onConnectionTerminated", "(I)V");
    g_ml.on_rumble_mid = (*env)->GetMethodID(env, cls, "onRumble", "(III)V");
    g_ml.on_rumble_triggers_mid = (*env)->GetMethodID(env, cls, "onRumbleTriggers", "(III)V");
    g_ml.on_set_motion_event_state_mid = (*env)->GetMethodID(env, cls, "onSetMotionEventState", "(III)V");
    g_ml.on_set_controller_led_mid = (*env)->GetMethodID(env, cls, "onSetControllerLed", "(IIII)V");
    g_ml.on_connection_status_update_mid = (*env)->GetMethodID(env, cls, "onConnectionStatusUpdate", "(I)V");
    g_ml.on_hdr_mode_mid = (*env)->GetMethodID(env, cls, "onSetHdrMode", "(Z)V");
    (*env)->DeleteLocalRef(env, cls);
    pthread_mutex_unlock(&g_ml.cb_lock);

    const char *address = (*env)->GetStringUTFChars(env, jaddress, NULL);
    const char *appVer = (*env)->GetStringUTFChars(env, jappVersion, NULL);
    const char *gfeVer = jgfeVersion ? (*env)->GetStringUTFChars(env, jgfeVersion, NULL) : NULL;
    const char *rtspUrl = jrtspUrl ? (*env)->GetStringUTFChars(env, jrtspUrl, NULL) : NULL;

    SERVER_INFORMATION serverInfo;
    LiInitializeServerInformation(&serverInfo);
    serverInfo.address = address;
    serverInfo.serverInfoAppVersion = appVer;
    serverInfo.serverInfoGfeVersion = gfeVer;
    serverInfo.rtspSessionUrl = rtspUrl;
    serverInfo.serverCodecModeSupport = serverCodecModeSupport;

    STREAM_CONFIGURATION streamConfig;
    LiInitializeStreamConfiguration(&streamConfig);
    streamConfig.width = width;
    streamConfig.height = height;
    streamConfig.fps = fps;
    streamConfig.bitrate = bitrateKbps;
    streamConfig.packetSize = packetSize > 0 ? packetSize : 1024;
    streamConfig.streamingRemotely = streamingRemotely;
    streamConfig.audioConfiguration = audioConfiguration;
    streamConfig.supportedVideoFormats = supportedVideoFormats;
    streamConfig.clientRefreshRateX100 = fps * 100;
    streamConfig.colorSpace = colorSpace;
    streamConfig.colorRange = colorRange;
    streamConfig.encryptionFlags = ENCFLG_ALL;
    if (riAesKey && (*env)->GetArrayLength(env, riAesKey) >= 16) {
        (*env)->GetByteArrayRegion(env, riAesKey, 0, 16, (jbyte *)streamConfig.remoteInputAesKey);
    }
    if (riAesIv && (*env)->GetArrayLength(env, riAesIv) >= 16) {
        (*env)->GetByteArrayRegion(env, riAesIv, 0, 16, (jbyte *)streamConfig.remoteInputAesIv);
    }

    CONNECTION_LISTENER_CALLBACKS cl;
    LiInitializeConnectionCallbacks(&cl);
    cl.stageStarting = ml_stage_starting;
    cl.stageComplete = ml_stage_complete;
    cl.stageFailed = ml_stage_failed;
    cl.connectionStarted = ml_connection_started;
    cl.connectionTerminated = ml_connection_terminated;
    cl.logMessage = ml_log_message;
    cl.rumble = ml_rumble;
    cl.connectionStatusUpdate = ml_connection_status_update;
    cl.setHdrMode = ml_set_hdr_mode;
    cl.rumbleTriggers = ml_rumble_triggers;
    cl.setMotionEventState = ml_set_motion_event_state;
    cl.setControllerLED = ml_set_controller_led;

    DECODER_RENDERER_CALLBACKS dr;
    LiInitializeVideoCallbacks(&dr);
    dr.setup = ml_video_setup;
    dr.start = ml_video_start;
    dr.stop = ml_video_stop;
    dr.cleanup = ml_video_cleanup;
    dr.submitDecodeUnit = ml_video_submit_du;
    dr.capabilities = CAPABILITY_REFERENCE_FRAME_INVALIDATION_HEVC |
                      CAPABILITY_REFERENCE_FRAME_INVALIDATION_AV1;

    AUDIO_RENDERER_CALLBACKS ar;
    LiInitializeAudioCallbacks(&ar);
    ar.init = ml_audio_init;
    ar.start = ml_audio_start;
    ar.stop = ml_audio_stop;
    ar.cleanup = ml_audio_cleanup;
    ar.decodeAndPlaySample = ml_audio_decode_and_play;
    ar.capabilities = CAPABILITY_SUPPORTS_ARBITRARY_AUDIO_DURATION;

    int rc = LiStartConnection(&serverInfo, &streamConfig, &cl, &dr, &ar, NULL, 0, NULL, 0);

    (*env)->ReleaseStringUTFChars(env, jaddress, address);
    (*env)->ReleaseStringUTFChars(env, jappVersion, appVer);
    if (gfeVer) (*env)->ReleaseStringUTFChars(env, jgfeVersion, gfeVer);
    if (rtspUrl) (*env)->ReleaseStringUTFChars(env, jrtspUrl, rtspUrl);
    if (rc != 0) {
        LiStopConnection();
        pthread_mutex_lock(&g_ml.cb_lock);
        clear_callbacks_locked(env);
        pthread_mutex_unlock(&g_ml.cb_lock);
    }
    pthread_mutex_unlock(&g_ml.conn_lock);
    return (jint)rc;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeStopConnection(
    JNIEnv *env,
    jobject thiz
) {
    (void)thiz;
    LiInterruptConnection();
    pthread_mutex_lock(&g_ml.conn_lock);
    LiStopConnection();
    pthread_mutex_lock(&g_ml.cb_lock);
    clear_callbacks_locked(env);
    pthread_mutex_unlock(&g_ml.cb_lock);
    pthread_mutex_unlock(&g_ml.conn_lock);
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeInterruptConnection(
    JNIEnv *env,
    jobject thiz
) {
    (void)env;
    (void)thiz;
    LiInterruptConnection();
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendMouseMove(
    JNIEnv *env,
    jobject thiz,
    jshort dx,
    jshort dy
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendMouseMoveEvent(dx, dy);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendMousePosition(
    JNIEnv *env,
    jobject thiz,
    jshort x,
    jshort y,
    jshort refWidth,
    jshort refHeight
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendMousePositionEvent(x, y, refWidth, refHeight);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendMouseButton(
    JNIEnv *env,
    jobject thiz,
    jbyte action,
    jint button
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendMouseButtonEvent((char)action, (int)button);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendScroll(
    JNIEnv *env,
    jobject thiz,
    jbyte scrollClicks
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendScrollEvent((signed char)scrollClicks);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendKeyboardEvent(
    JNIEnv *env,
    jobject thiz,
    jshort keyCode,
    jbyte keyAction,
    jbyte modifiers
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendKeyboardEvent(keyCode, (char)keyAction, (char)modifiers);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendUtf8Text(
    JNIEnv *env,
    jobject thiz,
    jstring jtext
) {
    (void)thiz;
    if (!jtext) return 0;
    const char *text = (*env)->GetStringUTFChars(env, jtext, NULL);
    int rc = LiSendUtf8TextEvent(text, (unsigned int)strlen(text));
    (*env)->ReleaseStringUTFChars(env, jtext, text);
    return (jint)rc;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendMultiControllerEvent(
    JNIEnv *env,
    jobject thiz,
    jshort controllerNumber,
    jshort activeGamepadMask,
    jint buttonFlags,
    jbyte leftTrigger,
    jbyte rightTrigger,
    jshort leftStickX,
    jshort leftStickY,
    jshort rightStickX,
    jshort rightStickY
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendMultiControllerEvent(
        controllerNumber,
        activeGamepadMask,
        buttonFlags,
        (unsigned char)leftTrigger,
        (unsigned char)rightTrigger,
        leftStickX,
        leftStickY,
        rightStickX,
        rightStickY
    );
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendControllerArrival(
    JNIEnv *env,
    jobject thiz,
    jbyte controllerNumber,
    jshort activeGamepadMask,
    jbyte type,
    jint supportedButtonFlags,
    jshort capabilities
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendControllerArrivalEvent(
        (uint8_t)controllerNumber,
        (uint16_t)activeGamepadMask,
        (uint8_t)type,
        (uint32_t)supportedButtonFlags,
        (uint16_t)capabilities
    );
}

JNIEXPORT jintArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeGetEstimatedRttInfo(
    JNIEnv *env,
    jobject thiz
) {
    (void)thiz;
    uint32_t rtt = 0;
    uint32_t variance = 0;
    bool ok = LiGetEstimatedRttInfo(&rtt, &variance);
    jint out[3] = {ok ? 1 : 0, (jint)rtt, (jint)variance};
    jintArray arr = (*env)->NewIntArray(env, 3);
    if (arr) (*env)->SetIntArrayRegion(env, arr, 0, 3, out);
    return arr;
}

JNIEXPORT void JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeRequestIdrFrame(
    JNIEnv *env,
    jobject thiz
) {
    (void)env;
    (void)thiz;
    LiRequestIdrFrame();
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeGetLaunchUrlQueryParameters(
    JNIEnv *env,
    jobject thiz
) {
    (void)thiz;
    const char *params = LiGetLaunchUrlQueryParameters();
    return (*env)->NewStringUTF(env, params ? params : "");
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeFindExternalAddressIp4(
    JNIEnv *env,
    jobject thiz,
    jstring jstunServer,
    jint stunPort
) {
    (void)thiz;
    if (!jstunServer || stunPort <= 0 || stunPort > 65535) {
        return NULL;
    }
    const char *stun_server = (*env)->GetStringUTFChars(env, jstunServer, NULL);
    if (!stun_server) {
        return NULL;
    }
    unsigned int wan_addr = 0;
    int rc = LiFindExternalAddressIP4(stun_server, (unsigned short)stunPort, &wan_addr);
    (*env)->ReleaseStringUTFChars(env, jstunServer, stun_server);
    if (rc != 0) {
        return NULL;
    }
    struct in_addr addr;
    addr.s_addr = (in_addr_t)wan_addr;
    char buf[INET_ADDRSTRLEN];
    if (!inet_ntop(AF_INET, &addr, buf, sizeof(buf))) {
        return NULL;
    }
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jintArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeGetHdrMetadata(
    JNIEnv *env,
    jobject thiz
) {
    (void)thiz;
    SS_HDR_METADATA meta;
    memset(&meta, 0, sizeof(meta));
    if (!LiGetHdrMetadata(&meta)) {
        return NULL;
    }
    jint out[12] = {
        (jint)meta.displayPrimaries[0].x,
        (jint)meta.displayPrimaries[0].y,
        (jint)meta.displayPrimaries[1].x,
        (jint)meta.displayPrimaries[1].y,
        (jint)meta.displayPrimaries[2].x,
        (jint)meta.displayPrimaries[2].y,
        (jint)meta.whitePoint.x,
        (jint)meta.whitePoint.y,
        (jint)meta.maxDisplayLuminance,
        (jint)meta.minDisplayLuminance,
        (jint)meta.maxContentLightLevel,
        (jint)meta.maxFrameAverageLightLevel
    };
    jintArray arr = (*env)->NewIntArray(env, 12);
    if (arr) {
        (*env)->SetIntArrayRegion(env, arr, 0, 12, out);
    }
    return arr;
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendHighResScroll(
    JNIEnv *env,
    jobject thiz,
    jshort scrollAmount
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendHighResScrollEvent(scrollAmount);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendHighResHScroll(
    JNIEnv *env,
    jobject thiz,
    jshort scrollAmount
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendHighResHScrollEvent(scrollAmount);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendKeyboardEvent2(
    JNIEnv *env,
    jobject thiz,
    jshort keyCode,
    jbyte keyAction,
    jbyte modifiers,
    jbyte flags
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendKeyboardEvent2(keyCode, (char)keyAction, (char)modifiers, (char)flags);
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendControllerTouch(
    JNIEnv *env,
    jobject thiz,
    jbyte controllerNumber,
    jbyte eventType,
    jint pointerId,
    jfloat x,
    jfloat y,
    jfloat pressure
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendControllerTouchEvent(
        (uint8_t)controllerNumber,
        (uint8_t)eventType,
        (uint32_t)pointerId,
        x,
        y,
        pressure
    );
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendControllerMotion(
    JNIEnv *env,
    jobject thiz,
    jbyte controllerNumber,
    jbyte motionType,
    jfloat x,
    jfloat y,
    jfloat z
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendControllerMotionEvent(
        (uint8_t)controllerNumber,
        (uint8_t)motionType,
        x,
        y,
        z
    );
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSendControllerBattery(
    JNIEnv *env,
    jobject thiz,
    jbyte controllerNumber,
    jbyte batteryState,
    jbyte batteryPercentage
) {
    (void)env;
    (void)thiz;
    return (jint)LiSendControllerBatteryEvent(
        (uint8_t)controllerNumber,
        (uint8_t)batteryState,
        (uint8_t)batteryPercentage
    );
}

JNIEXPORT jint JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeGetPortFlagsFromStage(
    JNIEnv *env,
    jobject thiz,
    jint stage
) {
    (void)env;
    (void)thiz;
    return (jint)LiGetPortFlagsFromStage((int)stage);
}

JNIEXPORT jstring JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeGenerateClientIdentityJson(
    JNIEnv *env,
    jobject thiz
) {
    (void)thiz;
    EVP_PKEY_CTX *kctx = EVP_PKEY_CTX_new_id(EVP_PKEY_RSA, NULL);
    EVP_PKEY *pkey = NULL;
    X509 *x509 = NULL;
    BIO *cert_bio = NULL;
    BIO *key_bio = NULL;
    EnchronStrBuf sb;
    enchron_sb_init(&sb);

    bool ok = false;
    if (kctx &&
        EVP_PKEY_keygen_init(kctx) > 0 &&
        EVP_PKEY_CTX_set_rsa_keygen_bits(kctx, 2048) > 0 &&
        EVP_PKEY_keygen(kctx, &pkey) > 0) {
        x509 = X509_new();
        if (x509) {
            X509_set_version(x509, 2);
            ASN1_INTEGER_set(X509_get_serialNumber(x509), 1);
            X509_gmtime_adj(X509_getm_notBefore(x509), 0);
            X509_gmtime_adj(X509_getm_notAfter(x509), 60L * 60L * 24L * 365L * 20L);
            X509_set_pubkey(x509, pkey);
            X509_NAME *name = X509_get_subject_name(x509);
            X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, (const unsigned char *)"NVIDIA GameStream Client", -1, -1, 0);
            X509_set_issuer_name(x509, name);
            if (X509_sign(x509, pkey, EVP_sha256()) > 0) {
                cert_bio = BIO_new(BIO_s_mem());
                key_bio = BIO_new(BIO_s_mem());
                if (cert_bio && key_bio &&
                    PEM_write_bio_X509(cert_bio, x509) > 0 &&
                    PEM_write_bio_PrivateKey(key_bio, pkey, NULL, NULL, 0, NULL, NULL) > 0) {
                    char *cert_ptr = NULL;
                    long cert_len = BIO_get_mem_data(cert_bio, &cert_ptr);
                    char *key_ptr = NULL;
                    long key_len = BIO_get_mem_data(key_bio, &key_ptr);
                    char *cert_str = (char *)calloc(1, (size_t)cert_len + 1);
                    char *key_str = (char *)calloc(1, (size_t)key_len + 1);
                    if (cert_str && key_str) {
                        memcpy(cert_str, cert_ptr, (size_t)cert_len);
                        memcpy(key_str, key_ptr, (size_t)key_len);
                        const ASN1_BIT_STRING *sig = NULL;
                        X509_get0_signature(&sig, NULL, x509);
                        enchron_sb_append(&sb, "{\"ok\":true,\"certPem\":");
                        enchron_sb_append_json_str(&sb, cert_str);
                        enchron_sb_append(&sb, ",\"keyPem\":");
                        enchron_sb_append_json_str(&sb, key_str);
                        enchron_sb_append(&sb, ",\"signatureHex\":\"");
                        if (sig && sig->data && sig->length > 0) {
                            for (int i = 0; i < sig->length; ++i) {
                                enchron_sb_append_fmt(&sb, "%02x", sig->data[i]);
                            }
                        }
                        enchron_sb_append(&sb, "\"}");
                        ok = true;
                    }
                    free(cert_str);
                    free(key_str);
                }
            }
        }
    }
    if (!ok) {
        enchron_sb_append(&sb, "{\"ok\":false}");
    }
    if (cert_bio) BIO_free(cert_bio);
    if (key_bio) BIO_free(key_bio);
    if (x509) X509_free(x509);
    if (pkey) EVP_PKEY_free(pkey);
    if (kctx) EVP_PKEY_CTX_free(kctx);

    jstring out = (*env)->NewStringUTF(env, sb.data ? sb.data : "{}");
    enchron_sb_free(&sb);
    return out;
}

JNIEXPORT jbyteArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeAes128Ecb(
    JNIEnv *env,
    jobject thiz,
    jbyteArray key,
    jbyteArray input,
    jboolean encrypt
) {
    (void)thiz;
    if (!key || !input) return NULL;
    jsize key_len = (*env)->GetArrayLength(env, key);
    jsize in_len = (*env)->GetArrayLength(env, input);
    if (key_len != 16 || in_len <= 0 || (in_len % 16) != 0) return NULL;
    uint8_t key_bytes[16];
    (*env)->GetByteArrayRegion(env, key, 0, 16, (jbyte *)key_bytes);
    uint8_t *in_bytes = (uint8_t *)malloc((size_t)in_len);
    uint8_t *out_bytes = (uint8_t *)malloc((size_t)in_len + 16);
    if (!in_bytes || !out_bytes) {
        free(in_bytes);
        free(out_bytes);
        return NULL;
    }
    (*env)->GetByteArrayRegion(env, input, 0, in_len, (jbyte *)in_bytes);
    EVP_CIPHER_CTX *ctx = EVP_CIPHER_CTX_new();
    int out_len = 0, fin_len = 0;
    jbyteArray result = NULL;
    if (ctx &&
        EVP_CipherInit_ex(ctx, EVP_aes_128_ecb(), NULL, key_bytes, NULL, encrypt ? 1 : 0) == 1 &&
        EVP_CIPHER_CTX_set_padding(ctx, 0) == 1 &&
        EVP_CipherUpdate(ctx, out_bytes, &out_len, in_bytes, in_len) == 1 &&
        EVP_CipherFinal_ex(ctx, out_bytes + out_len, &fin_len) == 1) {
        int total = out_len + fin_len;
        result = (*env)->NewByteArray(env, total);
        if (result) {
            (*env)->SetByteArrayRegion(env, result, 0, total, (const jbyte *)out_bytes);
        }
    }
    if (ctx) EVP_CIPHER_CTX_free(ctx);
    free(in_bytes);
    free(out_bytes);
    return result;
}

JNIEXPORT jbyteArray JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeSignSha256Rsa(
    JNIEnv *env,
    jobject thiz,
    jstring jkeyPem,
    jbyteArray data
) {
    (void)thiz;
    if (!jkeyPem || !data) return NULL;
    const char *key_pem = (*env)->GetStringUTFChars(env, jkeyPem, NULL);
    jsize in_len = (*env)->GetArrayLength(env, data);
    uint8_t *in_bytes = (uint8_t *)malloc((size_t)in_len);
    if (!in_bytes) {
        (*env)->ReleaseStringUTFChars(env, jkeyPem, key_pem);
        return NULL;
    }
    (*env)->GetByteArrayRegion(env, data, 0, in_len, (jbyte *)in_bytes);

    BIO *bio = BIO_new_mem_buf(key_pem, -1);
    EVP_PKEY *pkey = bio ? PEM_read_bio_PrivateKey(bio, NULL, NULL, NULL) : NULL;
    EVP_MD_CTX *mctx = EVP_MD_CTX_new();
    jbyteArray out = NULL;
    if (pkey && mctx && EVP_DigestSignInit(mctx, NULL, EVP_sha256(), NULL, pkey) == 1) {
        size_t sig_len = 0;
        if (EVP_DigestSign(mctx, NULL, &sig_len, in_bytes, (size_t)in_len) == 1 && sig_len > 0) {
            uint8_t *sig = (uint8_t *)malloc(sig_len);
            if (sig && EVP_DigestSign(mctx, sig, &sig_len, in_bytes, (size_t)in_len) == 1) {
                out = (*env)->NewByteArray(env, (jsize)sig_len);
                if (out) {
                    (*env)->SetByteArrayRegion(env, out, 0, (jsize)sig_len, (const jbyte *)sig);
                }
            }
            free(sig);
        }
    }
    if (mctx) EVP_MD_CTX_free(mctx);
    if (pkey) EVP_PKEY_free(pkey);
    if (bio) BIO_free(bio);
    free(in_bytes);
    (*env)->ReleaseStringUTFChars(env, jkeyPem, key_pem);
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_xiongzhipeng_enchron_nativemedia_NativeMoonlightBridge_nativeVerifySha256Rsa(
    JNIEnv *env,
    jobject thiz,
    jstring jcertPem,
    jbyteArray data,
    jbyteArray signature
) {
    (void)thiz;
    if (!jcertPem || !data || !signature) return JNI_FALSE;
    const char *cert_pem = (*env)->GetStringUTFChars(env, jcertPem, NULL);
    jsize in_len = (*env)->GetArrayLength(env, data);
    jsize sig_len = (*env)->GetArrayLength(env, signature);
    uint8_t *in_bytes = (uint8_t *)malloc((size_t)in_len);
    uint8_t *sig_bytes = (uint8_t *)malloc((size_t)sig_len);
    if (!in_bytes || !sig_bytes) {
        free(in_bytes);
        free(sig_bytes);
        (*env)->ReleaseStringUTFChars(env, jcertPem, cert_pem);
        return JNI_FALSE;
    }
    (*env)->GetByteArrayRegion(env, data, 0, in_len, (jbyte *)in_bytes);
    (*env)->GetByteArrayRegion(env, signature, 0, sig_len, (jbyte *)sig_bytes);

    BIO *bio = BIO_new_mem_buf(cert_pem, -1);
    X509 *cert = bio ? PEM_read_bio_X509(bio, NULL, NULL, NULL) : NULL;
    EVP_PKEY *pubkey = cert ? X509_get_pubkey(cert) : NULL;
    EVP_MD_CTX *mctx = EVP_MD_CTX_new();
    jboolean ok = JNI_FALSE;
    if (pubkey && mctx &&
        EVP_DigestVerifyInit(mctx, NULL, EVP_sha256(), NULL, pubkey) == 1 &&
        EVP_DigestVerify(mctx, sig_bytes, (size_t)sig_len, in_bytes, (size_t)in_len) == 1) {
        ok = JNI_TRUE;
    }
    if (mctx) EVP_MD_CTX_free(mctx);
    if (pubkey) EVP_PKEY_free(pubkey);
    if (cert) X509_free(cert);
    if (bio) BIO_free(bio);
    free(in_bytes);
    free(sig_bytes);
    (*env)->ReleaseStringUTFChars(env, jcertPem, cert_pem);
    return ok;
}
