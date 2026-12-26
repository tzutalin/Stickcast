/*
 * JNI bridge between UxPlay's protocol core (lib/raop, lib/dnssd with the internal
 * mdnsd backend) and com.tzuta.firetvmirror.nativebridge.AirPlayNative.
 *
 * Startup mirrors UxPlay's uxplay.cpp (main -> start_dnssd -> start_raop_server ->
 * raop_set_lang -> register_dnssd). UxPlay calls every callback on its own native
 * threads; this file only forwards them to the Kotlin listener. Those threads are
 * attached to the JVM lazily and detached by a pthread key destructor when they exit.
 *
 * Do not call AirPlayNative.stop() from inside a listener callback: stop() joins the
 * UxPlay threads that deliver the callbacks.
 */

#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "raop.h"
#include "dnssd.h"
#include "logger.h"
#include "stream.h"

#define LOG_TAG "AirPlayNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

#define EXPORT __attribute__((visibility("default")))
#define UNUSED(x) (void) (x)

#define LISTENER_CLASS "com/tzuta/firetvmirror/nativebridge/AirPlayNative$Listener"
#define HW_ADDR_LEN 6
#define NS_PER_US 1000ULL

/* ---------------------------------------------------------------------------------- */
/* JVM / thread attachment                                                            */

static JavaVM *g_vm;
static pthread_key_t g_env_key;
static bool g_env_key_ok;

static void detach_thread(void *value) {
    UNUSED(value);
    if (g_vm) {
        (*g_vm)->DetachCurrentThread(g_vm);
    }
}

/* Returns a JNIEnv for the calling thread, attaching it (once) if needed. */
static JNIEnv *get_env(void) {
    JNIEnv *env = NULL;
    if (!g_vm) {
        return NULL;
    }
    jint res = (*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6);
    if (res == JNI_OK) {
        return env;
    }
    if (res != JNI_EDETACHED || !g_env_key_ok) {
        return NULL;
    }
    JavaVMAttachArgs args = { JNI_VERSION_1_6, "AirPlayNative", NULL };
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, &args) != JNI_OK) {
        LOGE("AttachCurrentThread failed");
        return NULL;
    }
    /* A non-NULL value makes the key destructor run (and detach) on thread exit. */
    pthread_setspecific(g_env_key, env);
    return env;
}

/* ---------------------------------------------------------------------------------- */
/* Listener state                                                                     */

typedef struct {
    jobject listener;               /* global ref */
    jclass string_class;            /* global ref, java/lang/String */
    jmethodID string_ctor;          /* String(byte[], String charsetName) */
    jstring utf8_name;              /* global ref, "UTF-8" */
    jmethodID on_connection_opened;
    jmethodID on_connection_closed;
    jmethodID on_video_format;
    jmethodID on_video_data;
    jmethodID on_video_reset;
    jmethodID on_audio_format;
    jmethodID on_audio_data;
    jmethodID on_audio_flush;
    jmethodID on_volume;
    jmethodID on_hls_play;
    jmethodID on_hls_scrub;
    jmethodID on_hls_rate;
    jmethodID on_hls_stop;
    jmethodID hls_playback_info;
} bridge_jni_t;

static bridge_jni_t g_jni;
/* Readers: callbacks while they use g_jni. Writer: start/stop while (un)setting it. */
static pthread_rwlock_t g_jni_lock = PTHREAD_RWLOCK_INITIALIZER;

/* Serialises start/stop/isRunning. */
static pthread_mutex_t g_lifecycle_lock = PTHREAD_MUTEX_INITIALIZER;
static raop_t *g_raop;
static dnssd_t *g_dnssd;
static bool g_hls;

/* Callback-thread state (UxPlay may call from several threads). */
static pthread_mutex_t g_state_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_open_connections;
static double g_volume_db;     /* reported to clients as the initial volume */

/* raop keeps this pointer (raop_set_lang); UxPlay asserts it is non-empty for HLS. */
static const char g_lang_system[] = "en";

static void clear_exception(JNIEnv *env, const char *where) {
    if ((*env)->ExceptionCheck(env)) {
        LOGE("Java exception in listener %s", where);
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

/*
 * Every callback brackets its Java calls with listener_begin()/listener_end().
 * listener_begin returns NULL (and holds no lock) when no listener is installed.
 */
static JNIEnv *listener_begin(void) {
    pthread_rwlock_rdlock(&g_jni_lock);
    if (!g_jni.listener) {
        pthread_rwlock_unlock(&g_jni_lock);
        return NULL;
    }
    JNIEnv *env = get_env();
    if (!env || (*env)->PushLocalFrame(env, 8) != JNI_OK) {
        if (env) clear_exception(env, "PushLocalFrame");
        pthread_rwlock_unlock(&g_jni_lock);
        return NULL;
    }
    return env;
}

static void listener_end(JNIEnv *env) {
    (*env)->PopLocalFrame(env, NULL);
    pthread_rwlock_unlock(&g_jni_lock);
}

static void call_void(const char *name, jmethodID mid, ...) {
    JNIEnv *env = listener_begin();
    if (!env) return;
    va_list ap;
    va_start(ap, mid);
    (*env)->CallVoidMethodV(env, g_jni.listener, mid, ap);
    va_end(ap);
    clear_exception(env, name);
    listener_end(env);
}

static void call_with_bytes(const char *name, jmethodID mid, const unsigned char *data, int len,
                            jlong pts_us) {
    if (!data || len <= 0) return;
    JNIEnv *env = listener_begin();
    if (!env) return;
    jbyteArray array = (*env)->NewByteArray(env, len);
    if (array) {
        (*env)->SetByteArrayRegion(env, array, 0, len, (const jbyte *) data);
        (*env)->CallVoidMethod(env, g_jni.listener, mid, array, pts_us);
    }
    clear_exception(env, name);
    listener_end(env);
}

/* NewStringUTF needs *modified* UTF-8; go through String(byte[], "UTF-8") for non-ASCII. */
static jstring new_string_utf8(JNIEnv *env, const char *str) {
    size_t len = strlen(str);
    bool ascii = true;
    for (size_t i = 0; i < len; i++) {
        if ((unsigned char) str[i] >= 0x80) {
            ascii = false;
            break;
        }
    }
    if (ascii) {
        return (*env)->NewStringUTF(env, str);
    }
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize) len);
    if (!bytes) return NULL;
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize) len, (const jbyte *) str);
    return (jstring) (*env)->NewObject(env, g_jni.string_class, g_jni.string_ctor, bytes, g_jni.utf8_name);
}

/* Converts a Java String to a malloc'ed standard UTF-8 C string (handles surrogate pairs). */
static char *dup_utf8(JNIEnv *env, jstring jstr) {
    if (!jstr) return NULL;
    jsize n = (*env)->GetStringLength(env, jstr);
    const jchar *chars = (*env)->GetStringChars(env, jstr, NULL);
    if (!chars) return NULL;
    char *out = (char *) malloc((size_t) n * 3 + 1);
    if (!out) {
        (*env)->ReleaseStringChars(env, jstr, chars);
        return NULL;
    }
    size_t o = 0;
    for (jsize i = 0; i < n; i++) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n && chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
            cp = 0x10000 + ((cp - 0xD800) << 10) + (chars[i + 1] - 0xDC00);
            i++;
        } else if (cp >= 0xD800 && cp <= 0xDFFF) {
            cp = 0xFFFD; /* lone surrogate */
        }
        if (cp < 0x80) {
            out[o++] = (char) cp;
        } else if (cp < 0x800) {
            out[o++] = (char) (0xC0 | (cp >> 6));
            out[o++] = (char) (0x80 | (cp & 0x3F));
        } else if (cp < 0x10000) {
            out[o++] = (char) (0xE0 | (cp >> 12));
            out[o++] = (char) (0x80 | ((cp >> 6) & 0x3F));
            out[o++] = (char) (0x80 | (cp & 0x3F));
        } else {
            out[o++] = (char) (0xF0 | (cp >> 18));
            out[o++] = (char) (0x80 | ((cp >> 12) & 0x3F));
            out[o++] = (char) (0x80 | ((cp >> 6) & 0x3F));
            out[o++] = (char) (0x80 | (cp & 0x3F));
        }
    }
    out[o] = '\0';
    (*env)->ReleaseStringChars(env, jstr, chars);
    return out;
}

/* Reads [durationSec, positionSec, rate] from the listener; returns false if unavailable. */
static bool get_hls_playback_info(float out[3]) {
    out[0] = out[1] = out[2] = 0.0f;
    JNIEnv *env = listener_begin();
    if (!env) return false;
    bool ok = false;
    jfloatArray info = (jfloatArray) (*env)->CallObjectMethod(env, g_jni.listener, g_jni.hls_playback_info);
    if ((*env)->ExceptionCheck(env)) {
        clear_exception(env, "hlsPlaybackInfo");
    } else if (info && (*env)->GetArrayLength(env, info) >= 3) {
        (*env)->GetFloatArrayRegion(env, info, 0, 3, out);
        ok = true;
    } else {
        LOGW("hlsPlaybackInfo returned null or fewer than 3 values");
    }
    listener_end(env);
    return ok;
}

static jlong ntp_to_us(uint64_t ntp_time_local) {
    /* UxPlay ntp times are nanoseconds (CLOCK_REALTIME based, see raop_ntp.c). */
    uint64_t ns = ntp_time_local ? ntp_time_local : get_local_time();
    return (jlong) (ns / NS_PER_US);
}

/* ---------------------------------------------------------------------------------- */
/* UxPlay callbacks                                                                   */

static void cb_log(void *cls, int level, const char *msg) {
    UNUSED(cls);
    int prio;
    switch (level) {
    case LOGGER_EMERG:
    case LOGGER_ALERT:
    case LOGGER_CRIT:
    case LOGGER_ERR:
        prio = ANDROID_LOG_ERROR;
        break;
    case LOGGER_WARNING:
        prio = ANDROID_LOG_WARN;
        break;
    case LOGGER_NOTICE:
    case LOGGER_INFO:
        prio = ANDROID_LOG_INFO;
        break;
    default:
        prio = ANDROID_LOG_DEBUG;
        break;
    }
    __android_log_print(prio, LOG_TAG, "%s", msg);
}

static void cb_conn_init(void *cls) {
    UNUSED(cls);
    pthread_mutex_lock(&g_state_lock);
    int open = ++g_open_connections;
    pthread_mutex_unlock(&g_state_lock);
    LOGD("open connections: %d", open);
    call_void("onConnectionOpened", g_jni.on_connection_opened);
}

static void cb_conn_destroy(void *cls) {
    UNUSED(cls);
    pthread_mutex_lock(&g_state_lock);
    int open = --g_open_connections;
    if (open < 0) open = g_open_connections = 0;
    pthread_mutex_unlock(&g_state_lock);
    LOGD("open connections: %d", open);
    if (open == 0) {
        call_void("onConnectionClosed", g_jni.on_connection_closed, (jint) 0);
    }
}

static void cb_conn_reset(void *cls, int reason) {
    UNUSED(cls);
    /* 1 = lost connection with client, 2 = unsupported HLS source (see uxplay.cpp) */
    LOGI("conn_reset: reason %d", reason);
    call_void("onConnectionClosed", g_jni.on_connection_closed, (jint) reason);
}

static void cb_conn_feedback(void *cls) {
    UNUSED(cls); /* client heartbeat */
}

static void cb_report_client_request(void *cls, char *deviceid, char *model, char *name, bool *admit) {
    UNUSED(cls);
    LOGD("connection request from %s (%s) with deviceID = %s", name ? name : "?", model ? model : "?",
         deviceid ? deviceid : "(no DeviceID)");
    *admit = true;
}

static void cb_display_pin(void *cls, char *pin) {
    UNUSED(cls);
    LOGI("display_pin requested (pin access control is disabled): %s", pin ? pin : "");
}

static void cb_register_client(void *cls, const char *device_id, const char *pk_str, const char *name) {
    UNUSED(cls); UNUSED(device_id); UNUSED(pk_str); UNUSED(name);
}

static bool cb_check_register(void *cls, const char *pk_str) {
    UNUSED(cls); UNUSED(pk_str);
    return true; /* no registration list is maintained */
}

static const char *cb_passwd(void *cls, int *len) {
    UNUSED(cls);
    *len = 0; /* no authentication */
    return NULL;
}

static void cb_export_dacp(void *cls, const char *active_remote, const char *dacp_id) {
    UNUSED(cls); UNUSED(active_remote); UNUSED(dacp_id);
}

static void cb_get_custom_profile(void *cls, const char **custom_profile) {
    UNUSED(cls);
    *custom_profile = NULL;
}

static int cb_video_set_codec_and_size(void *cls, video_codec_t codec, unsigned short width_source,
                                       unsigned short height_source, unsigned short x_offset,
                                       unsigned short y_offset, unsigned short width, unsigned short height) {
    UNUSED(cls);
    LOGI("video codec %d source %ux%u offset %u,%u size %ux%u", (int) codec, width_source, height_source,
         x_offset, y_offset, width, height);
    if (codec != VIDEO_CODEC_H264) {
        LOGE("rejecting non-H.264 video codec %d", (int) codec);
        return -1;
    }
    call_void("onVideoFormat", g_jni.on_video_format, (jint) width, (jint) height);
    return 0;
}

static void cb_video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data) {
    UNUSED(cls); UNUSED(ntp);
    if (data->is_h265 || !data->data || data->data_len <= 0) return;
    /* UxPlay marks undecryptable packets by setting the first start-code byte to 0x01 */
    if (data->data[0]) {
        LOGD("dropping invalid video packet");
        return;
    }
    call_with_bytes("onVideoData", g_jni.on_video_data, data->data, data->data_len,
                    ntp_to_us(data->ntp_time_local));
}

static void cb_video_pause(void *cls) { UNUSED(cls); }
static void cb_video_resume(void *cls) { UNUSED(cls); }
static void cb_video_flush(void *cls) { UNUSED(cls); }

static void cb_video_reset(void *cls, reset_type_t type) {
    UNUSED(cls);
    LOGI("video_reset: type %d", (int) type);
    /* Protocol-state housekeeping done by uxplay.cpp's video_reset (renderer parts are Kotlin's). */
    raop_t *raop = g_raop;
    if (raop) {
        switch (type) {
        case RESET_TYPE_NOHOLD:
            if (g_hls) raop_destroy_airplay_video(raop, -1);
            break;
        case RESET_TYPE_HLS_SHUTDOWN:
            if (g_hls) raop_destroy_airplay_video(raop, -1);
            raop_remove_hls_connections(raop);
            break;
        default:
            break;
        }
    }
    call_void("onVideoReset", g_jni.on_video_reset, (jint) type);
}

static void cb_audio_get_format(void *cls, unsigned char *ct, unsigned short *spf, bool *usingScreen,
                                bool *isMedia, uint64_t *audioFormat) {
    UNUSED(cls);
    LOGI("ct=%d spf=%d usingScreen=%d isMedia=%d audioFormat=0x%llx", *ct, *spf, *usingScreen, *isMedia,
         (unsigned long long) *audioFormat);
    call_void("onAudioFormat", g_jni.on_audio_format, (jint) *ct, (jint) *spf);
}

static void cb_audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data) {
    UNUSED(cls); UNUSED(ntp);
    call_with_bytes("onAudioData", g_jni.on_audio_data, data->data, data->data_len,
                    ntp_to_us(data->ntp_time_local));
}

static void cb_audio_flush(void *cls) {
    UNUSED(cls);
    call_void("onAudioFlush", g_jni.on_audio_flush);
}

static double cb_audio_set_client_volume(void *cls) {
    UNUSED(cls);
    pthread_mutex_lock(&g_state_lock);
    double v = g_volume_db;
    pthread_mutex_unlock(&g_state_lock);
    return v;
}

static void cb_audio_set_volume(void *cls, float volume) {
    UNUSED(cls);
    pthread_mutex_lock(&g_state_lock);
    g_volume_db = (double) volume;
    pthread_mutex_unlock(&g_state_lock);
    LOGI("AirPlay volume %.1f dB", (double) volume);
    call_void("onVolume", g_jni.on_volume, (jfloat) volume);
}

static void cb_on_video_play(void *cls, const char *location, const float start_position) {
    UNUSED(cls);
    if (!location) return;
    LOGD("on_video_play: location = %s, start position %f", location, (double) start_position);
    JNIEnv *env = listener_begin();
    if (!env) return;
    jstring url = new_string_utf8(env, location);
    if (url) {
        (*env)->CallVoidMethod(env, g_jni.listener, g_jni.on_hls_play, url, (jfloat) start_position);
    }
    clear_exception(env, "onHlsPlay");
    listener_end(env);
}

static void cb_on_video_scrub(void *cls, const float position) {
    UNUSED(cls);
    LOGI("on_video_scrub: position = %f", (double) position);
    call_void("onHlsScrub", g_jni.on_hls_scrub, (jfloat) position);
}

static void cb_on_video_rate(void *cls, const float rate) {
    UNUSED(cls);
    LOGI("on_video_rate: %f", (double) rate);
    call_void("onHlsRate", g_jni.on_hls_rate, (jfloat) rate);
}

static void cb_on_video_stop(void *cls) {
    UNUSED(cls);
    LOGI("on_video_stop");
    call_void("onHlsStop", g_jni.on_hls_stop);
}

/* uxplay.cpp pauses the player and returns its position so the playlist can resume there. */
static float cb_on_video_playlist_remove(void *cls) {
    UNUSED(cls);
    LOGI("on_video_playlist_remove");
    call_void("onHlsRate", g_jni.on_hls_rate, (jfloat) 0.0f);
    float info[3];
    get_hls_playback_info(info);
    return info[1] > 0.0f ? info[1] : 0.0f;
}

/*
 * The caller (http_handlers.h) sets stallcount and the time-range arrays itself.
 * duration == -1 tells UxPlay playback has finished (it then resets with HLS_SHUTDOWN);
 * position == -1 means "not available". Kotlin signals "finished" with a negative duration.
 */
static void cb_on_video_acquire_playback_info(void *cls, playback_info_t *pi) {
    UNUSED(cls);
    float info[3];
    get_hls_playback_info(info);
    double duration = (double) info[0];
    double position = (double) info[1];
    bool have_media = duration > 0.0;

    if (duration < 0.0) {
        duration = -1.0;
        position = -1.0;
    }
    pi->duration = duration;
    pi->position = position;
    pi->seek_start = 0.0;
    pi->seek_duration = have_media ? duration : 0.0;
    pi->rate = info[2];
    pi->ready_to_play = have_media;
    pi->playback_likely_to_keep_up = have_media;
    pi->playback_buffer_empty = !have_media;
    pi->playback_buffer_full = false;
    pi->num_loaded_time_ranges = 0;
    pi->num_seekable_time_ranges = 0;
    pi->loadedTimeRanges = NULL;
    pi->seekableTimeRanges = NULL;
}

/* ---------------------------------------------------------------------------------- */
/* Setup helpers                                                                      */

static bool parse_hw_addr(const char *mac, char out[HW_ADDR_LEN]) {
    unsigned int b[HW_ADDR_LEN];
    char tail;
    if (sscanf(mac, "%2x:%2x:%2x:%2x:%2x:%2x%c", &b[0], &b[1], &b[2], &b[3], &b[4], &b[5], &tail) != HW_ADDR_LEN) {
        return false;
    }
    if (strlen(mac) != 17) return false;
    for (int i = 0; i < HW_ADDR_LEN; i++) out[i] = (char) b[i];
    return true;
}

static void release_jni(JNIEnv *env) {
    pthread_rwlock_wrlock(&g_jni_lock);
    bridge_jni_t old = g_jni;
    memset(&g_jni, 0, sizeof(g_jni));
    pthread_rwlock_unlock(&g_jni_lock);
    if (old.listener) (*env)->DeleteGlobalRef(env, old.listener);
    if (old.string_class) (*env)->DeleteGlobalRef(env, old.string_class);
    if (old.utf8_name) (*env)->DeleteGlobalRef(env, old.utf8_name);
}

static bool init_jni(JNIEnv *env, jobject listener) {
    bridge_jni_t j;
    memset(&j, 0, sizeof(j));
    bool ok = false;

    jclass cls = (*env)->FindClass(env, LISTENER_CLASS);
    jclass string_cls = (*env)->FindClass(env, "java/lang/String");
    jstring utf8 = (*env)->NewStringUTF(env, "UTF-8");
    if (!cls || !string_cls || !utf8) goto done;

#define MID(field, name, sig) \
    if (!(j.field = (*env)->GetMethodID(env, cls, name, sig))) goto done;
    MID(on_connection_opened, "onConnectionOpened", "()V");
    MID(on_connection_closed, "onConnectionClosed", "(I)V");
    MID(on_video_format, "onVideoFormat", "(II)V");
    MID(on_video_data, "onVideoData", "([BJ)V");
    MID(on_video_reset, "onVideoReset", "(I)V");
    MID(on_audio_format, "onAudioFormat", "(II)V");
    MID(on_audio_data, "onAudioData", "([BJ)V");
    MID(on_audio_flush, "onAudioFlush", "()V");
    MID(on_volume, "onVolume", "(F)V");
    MID(on_hls_play, "onHlsPlay", "(Ljava/lang/String;F)V");
    MID(on_hls_scrub, "onHlsScrub", "(F)V");
    MID(on_hls_rate, "onHlsRate", "(F)V");
    MID(on_hls_stop, "onHlsStop", "()V");
    MID(hls_playback_info, "hlsPlaybackInfo", "()[F");
#undef MID
    if (!(j.string_ctor = (*env)->GetMethodID(env, string_cls, "<init>", "([BLjava/lang/String;)V"))) goto done;

    j.listener = (*env)->NewGlobalRef(env, listener);
    j.string_class = (jclass) (*env)->NewGlobalRef(env, string_cls);
    j.utf8_name = (jstring) (*env)->NewGlobalRef(env, utf8);
    ok = j.listener && j.string_class && j.utf8_name;

done:
    clear_exception(env, "init");
    if (cls) (*env)->DeleteLocalRef(env, cls);
    if (string_cls) (*env)->DeleteLocalRef(env, string_cls);
    if (utf8) (*env)->DeleteLocalRef(env, utf8);
    if (!ok) {
        LOGE("failed to resolve listener methods");
        if (j.listener) (*env)->DeleteGlobalRef(env, j.listener);
        if (j.string_class) (*env)->DeleteGlobalRef(env, j.string_class);
        if (j.utf8_name) (*env)->DeleteGlobalRef(env, j.utf8_name);
        return false;
    }
    pthread_rwlock_wrlock(&g_jni_lock);
    g_jni = j;
    pthread_rwlock_unlock(&g_jni_lock);
    return true;
}

/* Feature bits exactly as uxplay.cpp start_dnssd(), with HLS bits 0 and 4 = hls. */
static void set_airplay_features(dnssd_t *dnssd, bool hls) {
    static const int features[32] = {
        0, 1, 1, 0,   0, 1, 1, 1,
        0, 1, 1, 1,   1, 1, 1, 1,
        1, 1, 1, 1,   1, 1, 1, 0,
        0, 1, 0, 1,   1, 0, 1, 0,
    };
    for (int bit = 0; bit < 32; bit++) {
        dnssd_set_airplay_features(dnssd, bit, features[bit]);
    }
    /* needed for HLS video support */
    dnssd_set_airplay_features(dnssd, 0, (int) hls);
    dnssd_set_airplay_features(dnssd, 4, (int) hls);
    /* h265 not supported (bit 42, Supports Screen Multi Codec) */
    dnssd_set_airplay_features(dnssd, 42, 0);
    /* bit 27: legacy pairing; uxplay.cpp default setup_legacy_pairing = false */
    dnssd_set_airplay_features(dnssd, 27, 0);
}

/* Tears down whatever start() created. Caller holds g_lifecycle_lock. */
static void teardown(JNIEnv *env) {
    if (g_dnssd) {
        dnssd_unregister_raop(g_dnssd);
        dnssd_unregister_airplay(g_dnssd);
    }
    if (g_raop) {
        raop_t *raop = g_raop;
        raop_stop_httpd(raop);
        raop_destroy(raop);   /* joins UxPlay threads; no callbacks after this */
        g_raop = NULL;
    }
    if (g_dnssd) {
        dnssd_destroy(g_dnssd);
        g_dnssd = NULL;
    }
    release_jni(env);
    pthread_mutex_lock(&g_state_lock);
    g_open_connections = 0;
    pthread_mutex_unlock(&g_state_lock);
}

/* ---------------------------------------------------------------------------------- */
/* JNI entry points                                                                   */

EXPORT JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    UNUSED(reserved);
    g_vm = vm;
    g_env_key_ok = pthread_key_create(&g_env_key, detach_thread) == 0;
    if (!g_env_key_ok) {
        LOGE("pthread_key_create failed");
        return JNI_ERR;
    }
    ntp_global_init();
    return JNI_VERSION_1_6;
}

EXPORT JNIEXPORT jboolean JNICALL
Java_com_tzuta_firetvmirror_nativebridge_AirPlayNative_start(JNIEnv *env, jobject thiz, jstring jname,
                                                              jstring jmac, jstring jkeyfile,
                                                              jboolean jhls, jobject listener) {
    UNUSED(thiz);
    bool ok = false;
    char *name = NULL, *mac = NULL, *keyfile = NULL;
    char hw_addr[HW_ADDR_LEN];
    bool hls = jhls == JNI_TRUE;

    pthread_mutex_lock(&g_lifecycle_lock);
    if (g_raop || g_dnssd) {
        LOGW("start: already running");
        pthread_mutex_unlock(&g_lifecycle_lock);
        return JNI_FALSE;
    }
    if (!jname || !jmac || !jkeyfile || !listener) {
        LOGE("start: null argument");
        goto out;
    }
    name = dup_utf8(env, jname);
    mac = dup_utf8(env, jmac);
    keyfile = dup_utf8(env, jkeyfile);
    if (!name || !mac || !keyfile || !name[0]) {
        LOGE("start: invalid string argument");
        goto out;
    }
    if (!parse_hw_addr(mac, hw_addr)) {
        LOGE("start: invalid MAC address \"%s\"", mac);
        goto out;
    }
    if (!init_jni(env, listener)) goto out;

    g_hls = hls;
    pthread_mutex_lock(&g_state_lock);
    g_open_connections = 0;
    g_volume_db = 0.0; /* uxplay.cpp initial_volume */
    pthread_mutex_unlock(&g_state_lock);

    /* start_dnssd(): pin_pw = 0 (no access control) */
    int dnssd_error = 0;
    g_dnssd = dnssd_init(name, (int) strlen(name), hw_addr, HW_ADDR_LEN, 0, &dnssd_error);
    if (!g_dnssd || dnssd_error) {
        LOGE("dnssd_init failed: error %d", dnssd_error);
        if (g_dnssd) {
            dnssd_destroy(g_dnssd);
            g_dnssd = NULL;
        }
        goto out;
    }
    set_airplay_features(g_dnssd, hls);

    /* start_raop_server() */
    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.conn_init = cb_conn_init;
    cbs.conn_destroy = cb_conn_destroy;
    cbs.conn_reset = cb_conn_reset;
    cbs.conn_feedback = cb_conn_feedback;
    cbs.audio_process = cb_audio_process;
    cbs.video_process = cb_video_process;
    cbs.audio_flush = cb_audio_flush;
    cbs.video_flush = cb_video_flush;
    cbs.video_pause = cb_video_pause;
    cbs.video_resume = cb_video_resume;
    cbs.audio_set_client_volume = cb_audio_set_client_volume;
    cbs.audio_set_volume = cb_audio_set_volume;
    cbs.audio_get_format = cb_audio_get_format;
    cbs.report_client_request = cb_report_client_request;
    cbs.display_pin = cb_display_pin;
    cbs.register_client = cb_register_client;
    cbs.check_register = cb_check_register;
    cbs.passwd = cb_passwd;
    cbs.export_dacp = cb_export_dacp;
    cbs.video_reset = cb_video_reset;
    cbs.video_set_codec_and_size = cb_video_set_codec_and_size;
    cbs.get_custom_profile = cb_get_custom_profile;
    cbs.on_video_play = cb_on_video_play;
    cbs.on_video_scrub = cb_on_video_scrub;
    cbs.on_video_rate = cb_on_video_rate;
    cbs.on_video_stop = cb_on_video_stop;
    cbs.on_video_playlist_remove = cb_on_video_playlist_remove;
    cbs.on_video_acquire_playback_info = cb_on_video_acquire_playback_info;
    /* left NULL (guarded by UxPlay): audio_set_metadata, audio_set_coverart,
       audio_stop_coverart_rendering, audio_remote_control_id, audio_set_progress,
       mirror_video_running */

    raop_t *raop = raop_init(&cbs);
    if (!raop) {
        LOGE("raop_init failed");
        goto out;
    }
    raop_set_log_callback(raop, cb_log, NULL);
    raop_set_log_level(raop, LOGGER_INFO);
    /* nohold = 1: a new client may take over from the current one */
    if (raop_init2(raop, 1, mac, keyfile)) {
        LOGE("raop_init2 failed");
        /* As uxplay.cpp: raop_destroy() would assert on the NULL httpd, so a plain free() is used. That
           leaks the logger and other raop_init internals; accepted because this path is a one-off at
           startup and the process keeps running only if the caller retries (bounded by the service). */
        free(raop);
        goto out;
    }
    g_raop = raop;

    raop_set_plist(raop, "width", 1920);
    raop_set_plist(raop, "height", 1080);
    raop_set_plist(raop, "refreshRate", 60);
    raop_set_plist(raop, "maxFPS", 60);
    if (hls) raop_set_plist(raop, "hls", 1);

    /* all ports 0 = dynamically assigned (uxplay.cpp default) */
    unsigned short tcp[3] = { 0, 0, 0 };
    unsigned short udp[3] = { 0, 0, 0 };
    raop_set_tcp_ports(raop, tcp);
    raop_set_udp_ports(raop, udp);

    unsigned short port = raop_get_port(raop);
    if (raop_start_httpd(raop, &port) < 0) {
        LOGE("raop_start_httpd failed");
        goto out;
    }
    raop_set_port(raop, port);
    raop_set_dnssd(raop, g_dnssd);
    if (hls) raop_set_lang(raop, NULL, NULL, g_lang_system);

    /* register_dnssd(): airplay_port = raop_port */
    int err = dnssd_register_raop(g_dnssd, port);
    if (err) {
        LOGE("dnssd_register_raop failed with error code %d", err);
        goto out;
    }
    err = dnssd_register_airplay(g_dnssd, port);
    if (err) {
        LOGE("dnssd_register_airplay failed with error code %d", err);
        goto out;
    }
    LOGI("AirPlay receiver \"%s\" started on port %u (features 0x%llX, hls=%d)", name, port,
         (unsigned long long) dnssd_get_airplay_features(g_dnssd), (int) hls);
    ok = true;

out:
    if (!ok) teardown(env);
    pthread_mutex_unlock(&g_lifecycle_lock);
    free(name);
    free(mac);
    free(keyfile);
    return ok ? JNI_TRUE : JNI_FALSE;
}

EXPORT JNIEXPORT void JNICALL
Java_com_tzuta_firetvmirror_nativebridge_AirPlayNative_stop(JNIEnv *env, jobject thiz) {
    UNUSED(thiz);
    pthread_mutex_lock(&g_lifecycle_lock);
    if (g_raop || g_dnssd) {
        teardown(env);
        LOGI("AirPlay receiver stopped");
    }
    pthread_mutex_unlock(&g_lifecycle_lock);
}

/* Drops every connected sender (marks all known connections pending_remove, the same call UxPlay's NOHOLD
 * path makes). The server and mDNS stay up; conn_destroy then reports onConnectionClosed. */
EXPORT JNIEXPORT void JNICALL
Java_com_tzuta_firetvmirror_nativebridge_AirPlayNative_disconnectClients(JNIEnv *env, jobject thiz) {
    UNUSED(env); UNUSED(thiz);
    pthread_mutex_lock(&g_lifecycle_lock);
    if (g_raop) {
        raop_remove_known_connections(g_raop);
        LOGI("disconnecting clients");
    }
    pthread_mutex_unlock(&g_lifecycle_lock);
}

EXPORT JNIEXPORT jboolean JNICALL
Java_com_tzuta_firetvmirror_nativebridge_AirPlayNative_isRunning(JNIEnv *env, jobject thiz) {
    UNUSED(env); UNUSED(thiz);
    pthread_mutex_lock(&g_lifecycle_lock);
    bool running = g_raop && raop_is_running(g_raop);
    pthread_mutex_unlock(&g_lifecycle_lock);
    return running ? JNI_TRUE : JNI_FALSE;
}
