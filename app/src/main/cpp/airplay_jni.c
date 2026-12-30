/**
 * JNI Bridge connecting FDH2/UxPlay's C AirPlay/RAOP/FairPlay server to Android Java layer
 * (com.xgimi.airplay.AirPlayNativeBridge).
 */

#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <stdint.h>
#include <stdbool.h>
#include <pthread.h>
#include <android/log.h>

#include "raop.h"
#include "dnssd.h"
#include "stream.h"
#include "logger.h"

#define LOG_TAG "XgimiAirPlayJNI"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef struct {
    raop_t *raop;
    dnssd_t *dnssd;
    jobject bridge_obj;
    unsigned short raop_port;
    unsigned short airplay_port;
    bool hevc_enabled;
} airplay_ctx_t;

static JavaVM *g_jvm = NULL;
static pthread_key_t g_jni_env_key;
static pthread_once_t g_key_once = PTHREAD_ONCE_INIT;

static jmethodID g_mid_connected = NULL;
static jmethodID g_mid_disconnected = NULL;
static jmethodID g_mid_video_frame = NULL;
static jmethodID g_mid_video_flush = NULL;
static jmethodID g_mid_video_size = NULL;
static jmethodID g_mid_audio_frame = NULL;
static jmethodID g_mid_audio_flush = NULL;
static jmethodID g_mid_audio_volume = NULL;
static jmethodID g_mid_audio_metadata = NULL;
static jmethodID g_mid_audio_coverart = NULL;

static void jni_thread_detach(void *arg) {
    (void) arg;
    if (g_jvm != NULL) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
}

static void create_jni_key(void) {
    pthread_key_create(&g_jni_env_key, jni_thread_detach);
}

static JNIEnv *get_jni_env(void) {
    if (!g_jvm) return NULL;
    JNIEnv *env = NULL;
    jint status = (*g_jvm)->GetEnv(g_jvm, (void **) &env, JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK) {
            return NULL;
        }
        pthread_once(&g_key_once, create_jni_key);
        pthread_setspecific(g_jni_env_key, env);
    } else if (status != JNI_OK) {
        return NULL;
    }
    return env;
}

jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    g_jvm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }

    jclass cls = (*env)->FindClass(env, "com/xgimi/airplay/AirPlayNativeBridge");
    if (!cls) return JNI_ERR;

    g_mid_connected      = (*env)->GetMethodID(env, cls, "onNativeClientConnected", "(Ljava/lang/String;)V");
    g_mid_disconnected   = (*env)->GetMethodID(env, cls, "onNativeClientDisconnected", "()V");
    g_mid_video_frame    = (*env)->GetMethodID(env, cls, "onNativeVideoFrame", "([BIJIZ)V");
    g_mid_video_flush    = (*env)->GetMethodID(env, cls, "onNativeVideoFlush", "()V");
    g_mid_video_size     = (*env)->GetMethodID(env, cls, "onNativeVideoReportSize", "(II)V");
    g_mid_audio_frame    = (*env)->GetMethodID(env, cls, "onNativeAudioFrame", "([BIJI)V");
    g_mid_audio_flush    = (*env)->GetMethodID(env, cls, "onNativeAudioFlush", "()V");
    g_mid_audio_volume   = (*env)->GetMethodID(env, cls, "onNativeAudioSetVolume", "(F)V");
    g_mid_audio_metadata = (*env)->GetMethodID(env, cls, "onNativeAudioMetadata",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    g_mid_audio_coverart = (*env)->GetMethodID(env, cls, "onNativeAudioCoverArt", "([B)V");

    (*env)->DeleteLocalRef(env, cls);
    return JNI_VERSION_1_6;
}

// ---- UxPlay RAOP Callbacks ----

static void raop_log_cb(void *cls, int level, const char *msg) {
    (void) cls;
    if (!msg) return;
    switch (level) {
        case LOGGER_ERR:
        case LOGGER_CRIT:
            LOGE("[UxPlay] %s", msg);
            break;
        case LOGGER_WARNING:
            LOGW("[UxPlay] %s", msg);
            break;
        case LOGGER_INFO:
            LOGI("[UxPlay] %s", msg);
            break;
        default:
            LOGD("[UxPlay] %s", msg);
            break;
    }
}

static void cb_conn_init(void *cls) {
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    JNIEnv *env = get_jni_env();
    if (!env || !ctx || !ctx->bridge_obj) return;
    jstring name = (*env)->NewStringUTF(env, "iPhone");
    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_connected, name);
    (*env)->DeleteLocalRef(env, name);
}

static void cb_conn_destroy(void *cls) {
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    JNIEnv *env = get_jni_env();
    if (!env || !ctx || !ctx->bridge_obj) return;
    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_disconnected);
}

static void cb_video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data) {
    (void) ntp;
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    if (!ctx || !ctx->bridge_obj || !data || !data->data || data->data_len <= 0) return;
    JNIEnv *env = get_jni_env();
    if (!env) return;

    jbyteArray arr = (*env)->NewByteArray(env, data->data_len);
    if (!arr) return;
    (*env)->SetByteArrayRegion(env, arr, 0, data->data_len, (const jbyte *) data->data);

    jlong remote_ntp_ns = (jlong) data->ntp_time_remote;
    jboolean is_hevc = data->is_h265 ? JNI_TRUE : JNI_FALSE;

    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_video_frame,
                           arr, (jint) data->data_len, remote_ntp_ns,
                           (jint) data->nal_count, is_hevc);
    (*env)->DeleteLocalRef(env, arr);
}

static void cb_video_flush(void *cls) {
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    JNIEnv *env = get_jni_env();
    if (!env || !ctx || !ctx->bridge_obj) return;
    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_video_flush);
}

static int cb_video_set_codec_and_size(void *cls, video_codec_t codec,
                                       unsigned short width_source, unsigned short height_source,
                                       unsigned short x_offset, unsigned short y_offset,
                                       unsigned short width, unsigned short height) {
    (void) codec;
    (void) width_source;
    (void) height_source;
    (void) x_offset;
    (void) y_offset;
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    JNIEnv *env = get_jni_env();
    if (!env || !ctx || !ctx->bridge_obj) return 0;
    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_video_size, (jint) width, (jint) height);
    return 0;
}

static void cb_audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data) {
    (void) ntp;
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    if (!ctx || !ctx->bridge_obj || !data || !data->data || data->data_len <= 0) return;
    JNIEnv *env = get_jni_env();
    if (!env) return;

    jbyteArray arr = (*env)->NewByteArray(env, data->data_len);
    if (!arr) return;
    (*env)->SetByteArrayRegion(env, arr, 0, data->data_len, (const jbyte *) data->data);

    jlong remote_ntp_ns = (jlong) data->ntp_time_remote;
    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_audio_frame,
                           arr, (jint) data->data_len, remote_ntp_ns, (jint) data->ct);
    (*env)->DeleteLocalRef(env, arr);
}

static void cb_audio_flush(void *cls) {
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    JNIEnv *env = get_jni_env();
    if (!env || !ctx || !ctx->bridge_obj) return;
    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_audio_flush);
}

static void cb_audio_set_volume(void *cls, float volume) {
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    JNIEnv *env = get_jni_env();
    if (!env || !ctx || !ctx->bridge_obj) return;
    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_audio_volume, (jfloat) volume);
}

static void cb_audio_set_coverart(void *cls, const void *buffer, int buflen) {
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    if (!ctx || !ctx->bridge_obj || !buffer || buflen <= 0) return;
    JNIEnv *env = get_jni_env();
    if (!env) return;

    jbyteArray arr = (*env)->NewByteArray(env, buflen);
    if (!arr) return;
    (*env)->SetByteArrayRegion(env, arr, 0, buflen, (const jbyte *) buffer);
    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_audio_coverart, arr);
    (*env)->DeleteLocalRef(env, arr);
}

static void extract_dmap_tag(const uint8_t *buf, int len, const char tag[4], char *out, size_t out_sz) {
    out[0] = '\0';
    int i = 0;
    while (i + 8 <= len) {
        uint32_t atom_len = ((uint32_t) buf[i + 4] << 24) |
                            ((uint32_t) buf[i + 5] << 16) |
                            ((uint32_t) buf[i + 6] << 8)  |
                            ((uint32_t) buf[i + 7]);
        if (memcmp(buf + i, "mlit", 4) == 0) {
            i += 8;
            continue;
        }
        if (i + 8 + (int) atom_len > len) break;
        if (memcmp(buf + i, tag, 4) == 0) {
            size_t copy_len = atom_len < (out_sz - 1) ? atom_len : (out_sz - 1);
            memcpy(out, buf + i + 8, copy_len);
            out[copy_len] = '\0';
            return;
        }
        i += 8 + (int) atom_len;
    }
}

static void cb_audio_set_metadata(void *cls, const void *buffer, int buflen) {
    airplay_ctx_t *ctx = (airplay_ctx_t *) cls;
    if (!ctx || !ctx->bridge_obj || !buffer || buflen <= 8) return;
    JNIEnv *env = get_jni_env();
    if (!env) return;

    char title[256], artist[256], album[256];
    extract_dmap_tag((const uint8_t *) buffer, buflen, "minm", title, sizeof(title));
    extract_dmap_tag((const uint8_t *) buffer, buflen, "asar", artist, sizeof(artist));
    extract_dmap_tag((const uint8_t *) buffer, buflen, "asal", album, sizeof(album));

    jstring j_title  = (*env)->NewStringUTF(env, title);
    jstring j_artist = (*env)->NewStringUTF(env, artist);
    jstring j_album  = (*env)->NewStringUTF(env, album);
    (*env)->CallVoidMethod(env, ctx->bridge_obj, g_mid_audio_metadata, j_title, j_artist, j_album);
    (*env)->DeleteLocalRef(env, j_title);
    (*env)->DeleteLocalRef(env, j_artist);
    (*env)->DeleteLocalRef(env, j_album);
}

static void cb_report_client_request(void *cls, char *deviceid, char *model, char *name, bool *admit) {
    (void) cls;
    (void) deviceid;
    (void) model;
    (void) name;
    if (admit) *admit = true;
}

// ---- JNI Entrypoints ----

JNIEXPORT jlong JNICALL
Java_com_xgimi_airplay_AirPlayNativeBridge_nativeStart(
        JNIEnv *env,
        jobject thiz,
        jstring j_server_name,
        jbyteArray j_hw_addr,
        jint width,
        jint height,
        jint refresh_rate,
        jboolean enable_hevc,
        jstring j_key_file_path
) {
    const char *server_name = (*env)->GetStringUTFChars(env, j_server_name, NULL);
    const char *key_path = j_key_file_path ? (*env)->GetStringUTFChars(env, j_key_file_path, NULL) : "";
    jsize hw_len = (*env)->GetArrayLength(env, j_hw_addr);
    jbyte *hw_bytes = (*env)->GetByteArrayElements(env, j_hw_addr, NULL);

    airplay_ctx_t *ctx = (airplay_ctx_t *) calloc(1, sizeof(airplay_ctx_t));
    if (!ctx) {
        goto fail;
    }

    ctx->bridge_obj = (*env)->NewGlobalRef(env, thiz);
    ctx->hevc_enabled = (enable_hevc == JNI_TRUE);

    char mac_str[24];
    unsigned char b[6] = {0};
    for (int i = 0; i < 6 && i < hw_len; i++) {
        b[i] = (unsigned char) hw_bytes[i];
    }
    snprintf(mac_str, sizeof(mac_str), "%02x:%02x:%02x:%02x:%02x:%02x",
             b[0], b[1], b[2], b[3], b[4], b[5]);

    ntp_global_init();

    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.cls = ctx;
    cbs.conn_init = cb_conn_init;
    cbs.conn_destroy = cb_conn_destroy;
    cbs.video_process = cb_video_process;
    cbs.video_flush = cb_video_flush;
    cbs.video_set_codec_and_size = cb_video_set_codec_and_size;
    cbs.audio_process = cb_audio_process;
    cbs.audio_flush = cb_audio_flush;
    cbs.audio_set_volume = cb_audio_set_volume;
    cbs.audio_set_metadata = cb_audio_set_metadata;
    cbs.audio_set_coverart = cb_audio_set_coverart;
    cbs.report_client_request = cb_report_client_request;

    ctx->raop = raop_init(&cbs);
    if (!ctx->raop) {
        LOGE("raop_init failed");
        goto fail;
    }

    raop_set_log_callback(ctx->raop, raop_log_cb, NULL);
    raop_set_log_level(ctx->raop, LOGGER_INFO);

    // Initialize Ed25519 keypair + device ID (nohold=1 drops stale client when new iPhone connects)
    if (raop_init2(ctx->raop, 1, mac_str, key_path) != 0) {
        LOGE("raop_init2 failed");
        goto fail;
    }

    raop_set_plist(ctx->raop, "width", (int) width);
    raop_set_plist(ctx->raop, "height", (int) height);
    raop_set_plist(ctx->raop, "refreshRate", (int) refresh_rate);
    raop_set_plist(ctx->raop, "maxFPS", (int) refresh_rate);

    int dnssd_err = 0;
    ctx->dnssd = dnssd_init(server_name, (int) strlen(server_name),
                            (const char *) hw_bytes, (int) hw_len,
                            0 /* pin_pw */, &dnssd_err);
    if (!ctx->dnssd || dnssd_err != 0) {
        LOGE("dnssd_init failed: %d", dnssd_err);
        goto fail;
    }

    if (ctx->hevc_enabled) {
        // Advertise HEVC capability bit if enabled
        dnssd_set_airplay_features(ctx->dnssd, 42, 1);
    }

    raop_set_dnssd(ctx->raop, ctx->dnssd);

    unsigned short port = 7000;
    if (raop_start_httpd(ctx->raop, &port) < 0) {
        LOGE("raop_start_httpd failed");
        goto fail;
    }
    ctx->raop_port = port;
    ctx->airplay_port = port;
    raop_set_port(ctx->raop, port);
    dnssd_register_raop(ctx->dnssd, ctx->raop_port);
    dnssd_register_airplay(ctx->dnssd, ctx->airplay_port);

    LOGI("UxPlay native receiver started: '%s' on port %u (%dx%d@%d, hevc=%d)",
         server_name, port, (int) width, (int) height, (int) refresh_rate, ctx->hevc_enabled ? 1 : 0);

    (*env)->ReleaseByteArrayElements(env, j_hw_addr, hw_bytes, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, j_server_name, server_name);
    if (j_key_file_path) (*env)->ReleaseStringUTFChars(env, j_key_file_path, key_path);
    return (jlong) (intptr_t) ctx;

fail:
    if (ctx) {
        if (ctx->raop) raop_destroy(ctx->raop);
        if (ctx->dnssd) dnssd_destroy(ctx->dnssd);
        if (ctx->bridge_obj) (*env)->DeleteGlobalRef(env, ctx->bridge_obj);
        free(ctx);
    }
    if (hw_bytes) (*env)->ReleaseByteArrayElements(env, j_hw_addr, hw_bytes, JNI_ABORT);
    if (server_name) (*env)->ReleaseStringUTFChars(env, j_server_name, server_name);
    if (j_key_file_path && key_path) (*env)->ReleaseStringUTFChars(env, j_key_file_path, key_path);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_xgimi_airplay_AirPlayNativeBridge_nativeStop(JNIEnv *env, jobject thiz, jlong handle) {
    (void) thiz;
    airplay_ctx_t *ctx = (airplay_ctx_t *) (intptr_t) handle;
    if (!ctx) return;

    LOGI("Stopping UxPlay native receiver");
    if (ctx->raop) {
        raop_stop_httpd(ctx->raop);
        raop_destroy(ctx->raop);
    }
    if (ctx->dnssd) {
        dnssd_unregister_raop(ctx->dnssd);
        dnssd_unregister_airplay(ctx->dnssd);
        dnssd_destroy(ctx->dnssd);
    }
    if (ctx->bridge_obj) {
        (*env)->DeleteGlobalRef(env, ctx->bridge_obj);
    }
    free(ctx);
}

JNIEXPORT jint JNICALL
Java_com_xgimi_airplay_AirPlayNativeBridge_nativeGetRaopPort(JNIEnv *env, jobject thiz, jlong handle) {
    (void) env;
    (void) thiz;
    airplay_ctx_t *ctx = (airplay_ctx_t *) (intptr_t) handle;
    return ctx ? (jint) ctx->raop_port : 7000;
}

JNIEXPORT jint JNICALL
Java_com_xgimi_airplay_AirPlayNativeBridge_nativeGetAirPlayPort(JNIEnv *env, jobject thiz, jlong handle) {
    (void) env;
    (void) thiz;
    airplay_ctx_t *ctx = (airplay_ctx_t *) (intptr_t) handle;
    return ctx ? (jint) ctx->airplay_port : 7000;
}

JNIEXPORT jstring JNICALL
Java_com_xgimi_airplay_AirPlayNativeBridge_nativeGetAirPlayTxt(JNIEnv *env, jobject thiz, jlong handle) {
    (void) thiz;
    airplay_ctx_t *ctx = (airplay_ctx_t *) (intptr_t) handle;
    if (!ctx || !ctx->dnssd) return (*env)->NewStringUTF(env, "");
    int len = 0;
    const char *txt = dnssd_get_airplay_txt(ctx->dnssd, &len);
    return (*env)->NewStringUTF(env, txt ? txt : "");
}

JNIEXPORT jstring JNICALL
Java_com_xgimi_airplay_AirPlayNativeBridge_nativeGetRaopTxt(JNIEnv *env, jobject thiz, jlong handle) {
    (void) thiz;
    airplay_ctx_t *ctx = (airplay_ctx_t *) (intptr_t) handle;
    if (!ctx || !ctx->dnssd) return (*env)->NewStringUTF(env, "");
    int len = 0;
    const char *txt = dnssd_get_raop_txt(ctx->dnssd, &len);
    return (*env)->NewStringUTF(env, txt ? txt : "");
}
