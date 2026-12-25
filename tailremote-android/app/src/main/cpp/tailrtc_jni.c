#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#include "tailrtc.h"
#include "tailrtc_android.h"

extern int tailrtc_android_get_sock_fd(tailrtc_t *rtc, uint16_t *out_port);

static JavaVM *g_vm = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

static JNIEnv *attach_env(int *did_attach)
{
    *did_attach = 0;
    if (!g_vm) return NULL;
    JNIEnv *env = NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) {
        return env;
    }
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) == JNI_OK) {
        *did_attach = 1;
        return env;
    }
    return NULL;
}

static void detach_env(int did_attach)
{
    if (did_attach && g_vm) {
        (*g_vm)->DetachCurrentThread(g_vm);
    }
}

/* ========================= HOST (SEND) JNI ========================= */

typedef struct host_jni_ctx_s {
    tailrtc_t *rtc;
    jobject callback_obj;
    jmethodID on_connected;
    jmethodID on_disconnected;
    jmethodID on_request_keyframe;
    jmethodID on_target_bitrate;
    jmethodID on_dc_open;
    jmethodID on_dc_message;
} host_jni_ctx_t;

static void host_on_connected(void *ud)
{
    host_jni_ctx_t *h = (host_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && h->callback_obj && h->on_connected) {
        (*env)->CallVoidMethod(env, h->callback_obj, h->on_connected);
    }
    detach_env(da);
}

static void host_on_disconnected(void *ud)
{
    host_jni_ctx_t *h = (host_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && h->callback_obj && h->on_disconnected) {
        (*env)->CallVoidMethod(env, h->callback_obj, h->on_disconnected);
    }
    detach_env(da);
}

static void host_on_keyframe(void *ud)
{
    host_jni_ctx_t *h = (host_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && h->callback_obj && h->on_request_keyframe) {
        (*env)->CallVoidMethod(env, h->callback_obj, h->on_request_keyframe);
    }
    detach_env(da);
}

static void host_on_bitrate(void *ud, uint32_t bps)
{
    host_jni_ctx_t *h = (host_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && h->callback_obj && h->on_target_bitrate) {
        (*env)->CallVoidMethod(env, h->callback_obj, h->on_target_bitrate, (jint)bps);
    }
    detach_env(da);
}

static void host_on_dc_open(void *ud, const char *label)
{
    host_jni_ctx_t *h = (host_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && h->callback_obj && h->on_dc_open) {
        jstring jl = (*env)->NewStringUTF(env, label ? label : "");
        (*env)->CallVoidMethod(env, h->callback_obj, h->on_dc_open, jl);
        (*env)->DeleteLocalRef(env, jl);
    }
    detach_env(da);
}

static void host_on_dc_msg(void *ud, const uint8_t *data, size_t len)
{
    host_jni_ctx_t *h = (host_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && h->callback_obj && h->on_dc_message && data && len > 0) {
        jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
        if (arr) {
            (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
            (*env)->CallVoidMethod(env, h->callback_obj, h->on_dc_message, arr);
            (*env)->DeleteLocalRef(env, arr);
        }
    }
    detach_env(da);
}

JNIEXPORT jlong JNICALL
Java_com_tailremote_android_rtc_TailRtcHostNative_nativeCreate(
    JNIEnv *env, jobject thiz, jobject callback, jint min_bps, jint max_bps, jint tailscale_only)
{
    (void)thiz;
    host_jni_ctx_t *h = (host_jni_ctx_t *)calloc(1, sizeof(*h));
    if (!h) return 0;
    h->callback_obj = (*env)->NewGlobalRef(env, callback);
    jclass cls = (*env)->GetObjectClass(env, callback);
    h->on_connected = (*env)->GetMethodID(env, cls, "onConnected", "()V");
    h->on_disconnected = (*env)->GetMethodID(env, cls, "onDisconnected", "()V");
    h->on_request_keyframe = (*env)->GetMethodID(env, cls, "onRequestKeyframe", "()V");
    h->on_target_bitrate = (*env)->GetMethodID(env, cls, "onTargetBitrate", "(I)V");
    h->on_dc_open = (*env)->GetMethodID(env, cls, "onDataChannelOpen", "(Ljava/lang/String;)V");
    h->on_dc_message = (*env)->GetMethodID(env, cls, "onDataChannelMessage", "([B)V");
    (*env)->DeleteLocalRef(env, cls);

    tailrtc_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.user_data = h;
    cfg.on_connected = host_on_connected;
    cfg.on_disconnected = host_on_disconnected;
    cfg.on_request_keyframe = host_on_keyframe;
    cfg.on_target_bitrate = host_on_bitrate;
    cfg.on_datachannel_open = host_on_dc_open;
    cfg.on_datachannel_message = host_on_dc_msg;
    cfg.min_bitrate_bps = (uint32_t)min_bps;
    cfg.max_bitrate_bps = (uint32_t)max_bps;
    cfg.mtu = 1200;
    cfg.tailscale_only = tailscale_only ? 1 : 0;

    h->rtc = tailrtc_create(&cfg);
    if (!h->rtc) {
        (*env)->DeleteGlobalRef(env, h->callback_obj);
        free(h);
        return 0;
    }
    return (jlong)(uintptr_t)h;
}

JNIEXPORT jstring JNICALL
Java_com_tailremote_android_rtc_TailRtcHostNative_nativeHandleOffer(
    JNIEnv *env, jobject thiz, jlong handle, jstring offer_sdp, jstring host_ip, jstring pref_codec)
{
    (void)thiz;
    host_jni_ctx_t *h = (host_jni_ctx_t *)(uintptr_t)handle;
    if (!h || !h->rtc) return NULL;
    const char *sdp = (*env)->GetStringUTFChars(env, offer_sdp, NULL);
    const char *ip = (*env)->GetStringUTFChars(env, host_ip, NULL);
    const char *codec = pref_codec ? (*env)->GetStringUTFChars(env, pref_codec, NULL) : NULL;

    if (codec) tailrtc_set_preferred_codec(h->rtc, codec);

    /* Gather STUN srflx BEFORE tailrtc_handle_offer starts the I/O thread (no recvfrom race!) */
    uint16_t local_port = 0;
    int hfd = tailrtc_android_get_sock_fd(h->rtc, &local_port);

    char ip_buf[512];
    snprintf(ip_buf, sizeof(ip_buf), "%s", ip ? ip : "127.0.0.1");
    const char *ips[8];
    size_t ip_count = 0;
    const char *primary_v4 = NULL;
    char *saveptr = NULL;
    char *tok = strtok_r(ip_buf, ",", &saveptr);
    while (tok && ip_count < 8) {
        while (*tok == ' ') tok++;
        if (*tok) {
            ips[ip_count++] = tok;
            if (!primary_v4 && !strchr(tok, ':')) primary_v4 = tok;
        }
        tok = strtok_r(NULL, ",", &saveptr);
    }
    if (ip_count == 0) {
        ips[ip_count++] = "127.0.0.1";
        primary_v4 = "127.0.0.1";
    }
    if (!primary_v4) primary_v4 = ips[0];

    char srflx_ip[64];
    srflx_ip[0] = '\0';
    uint16_t srflx_port = 0;
    int has_srflx = (hfd >= 0 && local_port > 0 &&
                     tailrtc_stun_gather_srflx(hfd, srflx_ip, sizeof(srflx_ip), &srflx_port) == 0 &&
                     strcmp(srflx_ip, primary_v4) != 0);
    __android_log_print(ANDROID_LOG_INFO, "TailRtcJNI", "Host ips=%zu srflx=%d %s:%u (primary %s:%u)",
                        ip_count, has_srflx, srflx_ip, (unsigned)srflx_port, primary_v4, (unsigned)local_port);

    char answer[16384];
    int rc = tailrtc_handle_offer(h->rtc, sdp, ips, ip_count, answer, sizeof(answer));

    if (rc == 0 && has_srflx) {
        const char *cand_pos = strstr(answer, "a=candidate:");
        if (cand_pos) {
            const char *eol = strstr(cand_pos, "\r\n");
            if (eol) {
                char srflx_line[192];
                int slen = snprintf(
                    srflx_line, sizeof(srflx_line),
                    "a=candidate:9 1 udp 1686052607 %s %u typ srflx raddr %s rport %u generation 0\r\n",
                    srflx_ip, (unsigned)srflx_port, primary_v4, (unsigned)local_port
                );
                size_t alen = strlen(answer);
                if (slen > 0 && alen + (size_t)slen + 1 < sizeof(answer)) {
                    size_t insert_off = (size_t)(eol + 2 - answer);
                    memmove(answer + insert_off + (size_t)slen, answer + insert_off, alen - insert_off + 1);
                    memcpy(answer + insert_off, srflx_line, (size_t)slen);
                }
            }
        }
    }

    (*env)->ReleaseStringUTFChars(env, offer_sdp, sdp);
    (*env)->ReleaseStringUTFChars(env, host_ip, ip);
    if (codec) (*env)->ReleaseStringUTFChars(env, pref_codec, codec);
    return (rc == 0) ? (*env)->NewStringUTF(env, answer) : NULL;
}

JNIEXPORT jint JNICALL
Java_com_tailremote_android_rtc_TailRtcHostNative_nativeSendVideoFrame(
    JNIEnv *env, jobject thiz, jlong handle, jint is_h265, jbyteArray data, jint offset, jint len, jlong pts_90khz, jint is_keyframe)
{
    (void)thiz;
    host_jni_ctx_t *h = (host_jni_ctx_t *)(uintptr_t)handle;
    if (!h || !h->rtc || !data || len <= 0) return -1;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return -1;

    tailrtc_video_frame_t vf;
    memset(&vf, 0, sizeof(vf));
    vf.codec = is_h265 ? TAILRTC_CODEC_H265 : TAILRTC_CODEC_H264;
    vf.data = (const uint8_t *)(bytes + offset);
    vf.len = (size_t)len;
    vf.is_avcc = 0;
    vf.rtp_timestamp_90khz = (uint32_t)pts_90khz;
    vf.is_keyframe = is_keyframe ? 1 : 0;

    int rc = tailrtc_send_video_frame_ex(h->rtc, &vf);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_tailremote_android_rtc_TailRtcHostNative_nativeSendVideoBuffer(
    JNIEnv *env, jobject thiz, jlong handle, jint is_h265, jobject direct_buf, jint offset, jint len, jlong pts_90khz, jint is_keyframe)
{
    (void)thiz;
    host_jni_ctx_t *h = (host_jni_ctx_t *)(uintptr_t)handle;
    if (!h || !h->rtc || !direct_buf || len <= 0) return -1;
    uint8_t *addr = (uint8_t *)(*env)->GetDirectBufferAddress(env, direct_buf);
    if (!addr) return -1;

    tailrtc_video_frame_t vf;
    memset(&vf, 0, sizeof(vf));
    vf.codec = is_h265 ? TAILRTC_CODEC_H265 : TAILRTC_CODEC_H264;
    vf.data = addr + offset;
    vf.len = (size_t)len;
    vf.is_avcc = 0;
    vf.rtp_timestamp_90khz = (uint32_t)pts_90khz;
    vf.is_keyframe = is_keyframe ? 1 : 0;

    return tailrtc_send_video_frame_ex(h->rtc, &vf);
}

JNIEXPORT jint JNICALL
Java_com_tailremote_android_rtc_TailRtcHostNative_nativeSendDataBinary(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray data)
{
    (void)thiz;
    host_jni_ctx_t *h = (host_jni_ctx_t *)(uintptr_t)handle;
    if (!h || !h->rtc || !data) return -1;
    jsize len = (*env)->GetArrayLength(env, data);
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return -1;
    int rc = tailrtc_send_datachannel_binary(h->rtc, (const uint8_t *)bytes, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    return rc;
}

JNIEXPORT void JNICALL
Java_com_tailremote_android_rtc_TailRtcHostNative_nativeSetBitrateLimits(
    JNIEnv *env, jobject thiz, jlong handle, jint min_bps, jint max_bps)
{
    (void)env; (void)thiz;
    host_jni_ctx_t *h = (host_jni_ctx_t *)(uintptr_t)handle;
    if (h && h->rtc) tailrtc_set_bitrate_limits(h->rtc, (uint32_t)min_bps, (uint32_t)max_bps);
}

JNIEXPORT void JNICALL
Java_com_tailremote_android_rtc_TailRtcHostNative_nativeDestroy(
    JNIEnv *env, jobject thiz, jlong handle)
{
    (void)thiz;
    host_jni_ctx_t *h = (host_jni_ctx_t *)(uintptr_t)handle;
    if (!h) return;
    if (h->rtc) tailrtc_destroy(h->rtc);
    if (h->callback_obj) (*env)->DeleteGlobalRef(env, h->callback_obj);
    free(h);
}

/* ========================= CLIENT (RECEIVE) JNI ========================= */

typedef struct client_jni_ctx_s {
    tailrtc_android_client_t *client;
    jobject callback_obj;
    jmethodID on_connected;
    jmethodID on_disconnected;
    jmethodID on_dc_open;
    jmethodID on_dc_message;
    jmethodID on_video_frame;
} client_jni_ctx_t;

static void cli_on_connected(void *ud)
{
    client_jni_ctx_t *c = (client_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && c->callback_obj && c->on_connected) {
        (*env)->CallVoidMethod(env, c->callback_obj, c->on_connected);
    }
    detach_env(da);
}

static void cli_on_disconnected(void *ud)
{
    client_jni_ctx_t *c = (client_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && c->callback_obj && c->on_disconnected) {
        (*env)->CallVoidMethod(env, c->callback_obj, c->on_disconnected);
    }
    detach_env(da);
}

static void cli_on_dc_open(void *ud, const char *label)
{
    client_jni_ctx_t *c = (client_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && c->callback_obj && c->on_dc_open) {
        jstring jl = (*env)->NewStringUTF(env, label ? label : "");
        (*env)->CallVoidMethod(env, c->callback_obj, c->on_dc_open, jl);
        (*env)->DeleteLocalRef(env, jl);
    }
    detach_env(da);
}

static void cli_on_dc_msg(void *ud, const uint8_t *data, size_t len, int is_binary)
{
    client_jni_ctx_t *c = (client_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && c->callback_obj && c->on_dc_message && data && len > 0) {
        jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
        if (arr) {
            (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
            (*env)->CallVoidMethod(env, c->callback_obj, c->on_dc_message, arr, (jboolean)(is_binary != 0));
            (*env)->DeleteLocalRef(env, arr);
        }
    }
    detach_env(da);
}

static void cli_on_video_frame(void *ud,
                               tailrtc_video_codec_t codec,
                               const uint8_t *annexb,
                               size_t len,
                               uint32_t rtp_ts_90khz,
                               int is_keyframe)
{
    client_jni_ctx_t *c = (client_jni_ctx_t *)ud;
    int da = 0;
    JNIEnv *env = attach_env(&da);
    if (env && c->callback_obj && c->on_video_frame && annexb && len > 0) {
        /* Zero-copy direct buffer view valid only during this synchronous callback */
        jobject dbuf = (*env)->NewDirectByteBuffer(env, (void *)annexb, (jlong)len);
        if (dbuf) {
            (*env)->CallVoidMethod(
                env, c->callback_obj, c->on_video_frame,
                (jboolean)(codec == TAILRTC_CODEC_H265),
                dbuf,
                (jlong)rtp_ts_90khz,
                (jboolean)(is_keyframe != 0)
            );
            (*env)->DeleteLocalRef(env, dbuf);
        }
    }
    detach_env(da);
}

JNIEXPORT jlong JNICALL
Java_com_tailremote_android_rtc_TailRtcClientNative_nativeCreate(
    JNIEnv *env, jobject thiz, jobject callback, jboolean prefer_h265)
{
    (void)thiz;
    client_jni_ctx_t *c = (client_jni_ctx_t *)calloc(1, sizeof(*c));
    if (!c) return 0;
    c->callback_obj = (*env)->NewGlobalRef(env, callback);
    jclass cls = (*env)->GetObjectClass(env, callback);
    c->on_connected = (*env)->GetMethodID(env, cls, "onConnected", "()V");
    c->on_disconnected = (*env)->GetMethodID(env, cls, "onDisconnected", "()V");
    c->on_dc_open = (*env)->GetMethodID(env, cls, "onDataChannelOpen", "(Ljava/lang/String;)V");
    c->on_dc_message = (*env)->GetMethodID(env, cls, "onDataChannelMessage", "([BZ)V");
    c->on_video_frame = (*env)->GetMethodID(env, cls, "onVideoFrame", "(ZLjava/nio/ByteBuffer;JZ)V");
    (*env)->DeleteLocalRef(env, cls);

    tailrtc_android_client_cfg_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.ctx = c;
    cfg.on_connected = cli_on_connected;
    cfg.on_disconnected = cli_on_disconnected;
    cfg.on_dc_open = cli_on_dc_open;
    cfg.on_dc_message = cli_on_dc_msg;
    cfg.on_video_frame = cli_on_video_frame;
    cfg.prefer_h265 = prefer_h265 ? 1 : 0;

    c->client = tailrtc_client_create(&cfg);
    if (!c->client) {
        (*env)->DeleteGlobalRef(env, c->callback_obj);
        free(c);
        return 0;
    }
    return (jlong)(uintptr_t)c;
}

JNIEXPORT jstring JNICALL
Java_com_tailremote_android_rtc_TailRtcClientNative_nativeCreateOffer(
    JNIEnv *env, jobject thiz, jlong handle, jstring local_ip, jstring global_ipv6)
{
    (void)thiz;
    client_jni_ctx_t *c = (client_jni_ctx_t *)(uintptr_t)handle;
    if (!c || !c->client) return NULL;
    const char *ip = local_ip ? (*env)->GetStringUTFChars(env, local_ip, NULL) : NULL;
    const char *ip6 = global_ipv6 ? (*env)->GetStringUTFChars(env, global_ipv6, NULL) : NULL;
    char offer[8192];
    int rc = tailrtc_client_create_offer_ex(c->client, ip, ip6, offer, sizeof(offer));
    if (ip) (*env)->ReleaseStringUTFChars(env, local_ip, ip);
    if (ip6) (*env)->ReleaseStringUTFChars(env, global_ipv6, ip6);
    return (rc == 0) ? (*env)->NewStringUTF(env, offer) : NULL;
}

JNIEXPORT jint JNICALL
Java_com_tailremote_android_rtc_TailRtcClientNative_nativeSetAnswer(
    JNIEnv *env, jobject thiz, jlong handle, jstring answer_sdp)
{
    (void)thiz;
    client_jni_ctx_t *c = (client_jni_ctx_t *)(uintptr_t)handle;
    if (!c || !c->client || !answer_sdp) return -1;
    const char *sdp = (*env)->GetStringUTFChars(env, answer_sdp, NULL);
    int rc = tailrtc_client_set_answer(c->client, sdp);
    (*env)->ReleaseStringUTFChars(env, answer_sdp, sdp);
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_tailremote_android_rtc_TailRtcClientNative_nativeSendBinary(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray data, jboolean unordered)
{
    (void)thiz;
    client_jni_ctx_t *c = (client_jni_ctx_t *)(uintptr_t)handle;
    if (!c || !c->client || !data) return -1;
    jsize len = (*env)->GetArrayLength(env, data);
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return -1;
    int rc = tailrtc_client_send_binary(c->client, (const uint8_t *)bytes, (size_t)len, unordered ? 1 : 0);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_tailremote_android_rtc_TailRtcClientNative_nativeSendText(
    JNIEnv *env, jobject thiz, jlong handle, jstring text)
{
    (void)thiz;
    client_jni_ctx_t *c = (client_jni_ctx_t *)(uintptr_t)handle;
    if (!c || !c->client || !text) return -1;
    const char *utf8 = (*env)->GetStringUTFChars(env, text, NULL);
    int rc = tailrtc_client_send_text(c->client, utf8, strlen(utf8));
    (*env)->ReleaseStringUTFChars(env, text, utf8);
    return rc;
}

JNIEXPORT void JNICALL
Java_com_tailremote_android_rtc_TailRtcClientNative_nativeRequestKeyframe(
    JNIEnv *env, jobject thiz, jlong handle)
{
    (void)env; (void)thiz;
    client_jni_ctx_t *c = (client_jni_ctx_t *)(uintptr_t)handle;
    if (c && c->client) tailrtc_client_request_keyframe(c->client);
}

JNIEXPORT jboolean JNICALL
Java_com_tailremote_android_rtc_TailRtcClientNative_nativeIsLocalPath(
    JNIEnv *env, jobject thiz, jlong handle)
{
    (void)env; (void)thiz;
    client_jni_ctx_t *c = (client_jni_ctx_t *)(uintptr_t)handle;
    return (c && c->client && tailrtc_client_is_local_path(c->client)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_tailremote_android_rtc_TailRtcClientNative_nativeGetLastRxAgeMs(
    JNIEnv *env, jobject thiz, jlong handle)
{
    (void)env; (void)thiz;
    client_jni_ctx_t *c = (client_jni_ctx_t *)(uintptr_t)handle;
    return (c && c->client) ? (jlong)tailrtc_client_last_rx_age_ms(c->client) : 0L;
}

JNIEXPORT void JNICALL
Java_com_tailremote_android_rtc_TailRtcClientNative_nativeDestroy(
    JNIEnv *env, jobject thiz, jlong handle)
{
    (void)thiz;
    client_jni_ctx_t *c = (client_jni_ctx_t *)(uintptr_t)handle;
    if (!c) return;
    if (c->client) tailrtc_client_destroy(c->client);
    if (c->callback_obj) (*env)->DeleteGlobalRef(env, c->callback_obj);
    free(c);
}
