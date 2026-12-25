#ifndef TAILRTC_ANDROID_H
#define TAILRTC_ANDROID_H

#include "tailrtc_internal.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef void (*tailrtc_android_frame_cb_t)(void *ctx,
                                           tailrtc_video_codec_t codec,
                                           const uint8_t *annexb,
                                           size_t len,
                                           uint32_t rtp_ts_90khz,
                                           int is_keyframe);

typedef struct tailrtc_android_answer_s {
    char remote_ufrag[257];
    char remote_pwd[257];
    char remote_fingerprint[128];
    int remote_is_server;
    tailrtc_video_codec_t video_codec;
    uint8_t video_pt;
    uint32_t remote_video_ssrc;
    tailrtc_sdp_candidate_t candidates[TAILRTC_MAX_CANDIDATES];
    size_t candidate_count;
} tailrtc_android_answer_t;

typedef struct tailrtc_depack_s {
    tailrtc_video_codec_t codec;
    uint8_t *buf;
    size_t len;
    size_t cap;
    uint32_t cur_ts;
    int has_ts;
    int in_fu;
    int is_keyframe;
} tailrtc_depack_t;

typedef struct tailrtc_android_client_s tailrtc_android_client_t;

typedef struct tailrtc_android_client_cfg_s {
    void *ctx;
    void (*on_connected)(void *ctx);
    void (*on_disconnected)(void *ctx);
    void (*on_dc_open)(void *ctx, const char *label);
    void (*on_dc_message)(void *ctx, const uint8_t *data, size_t len, int is_binary);
    tailrtc_android_frame_cb_t on_video_frame;
    int prefer_h265;
} tailrtc_android_client_cfg_t;

int tailrtc_android_build_offer(const char *local_ufrag,
                                const char *local_pwd,
                                const char *local_fingerprint,
                                const char *local_ip,
                                const char *global_ipv6,
                                uint16_t local_port,
                                const char *srflx_ip,
                                uint16_t srflx_port,
                                int prefer_h265,
                                char *out_buf,
                                size_t out_cap);

int tailrtc_stun_gather_srflx(int sock_fd,
                              char *out_ip,
                              size_t out_ip_cap,
                              uint16_t *out_port);

int tailrtc_client_create_offer_ex(tailrtc_android_client_t *c,
                                   const char *local_ip,
                                   const char *global_ipv6,
                                   char *offer_buf,
                                   size_t offer_cap);

int tailrtc_android_parse_answer(const char *sdp, tailrtc_android_answer_t *out);

int tailrtc_depack_init(tailrtc_depack_t *d, tailrtc_video_codec_t codec);
void tailrtc_depack_free(tailrtc_depack_t *d);
void tailrtc_depack_rtp(tailrtc_depack_t *d,
                        const uint8_t *pkt,
                        size_t pkt_len,
                        tailrtc_android_frame_cb_t cb,
                        void *ctx);

tailrtc_android_client_t *tailrtc_client_create(const tailrtc_android_client_cfg_t *cfg);
void tailrtc_client_destroy(tailrtc_android_client_t *c);
int tailrtc_client_create_offer(tailrtc_android_client_t *c,
                                const char *local_ip,
                                char *offer_buf,
                                size_t offer_cap);
int tailrtc_client_set_answer(tailrtc_android_client_t *c, const char *answer_sdp);
int tailrtc_client_send_binary(tailrtc_android_client_t *c, const uint8_t *data, size_t len, int unordered);
int tailrtc_client_send_text(tailrtc_android_client_t *c, const char *utf8, size_t len);
int tailrtc_client_request_keyframe(tailrtc_android_client_t *c);
int tailrtc_client_is_local_path(const tailrtc_android_client_t *c);
uint64_t tailrtc_client_last_rx_age_ms(const tailrtc_android_client_t *c);
int tailrtc_client_set_turn(tailrtc_android_client_t *c,
                            const char *host,
                            uint16_t port,
                            const char *username,
                            const char *password);

#ifdef __cplusplus
}
#endif

#endif /* TAILRTC_ANDROID_H */
