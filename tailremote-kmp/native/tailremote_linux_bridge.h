#ifndef TAILREMOTE_LINUX_BRIDGE_H
#define TAILREMOTE_LINUX_BRIDGE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ======== Crypto / Compression (100% compatible with Android TailRemoteRelayClient) ======== */
void tr_sha256(const uint8_t *in, size_t len, uint8_t out32[32]);
int tr_random_bytes(uint8_t *out, size_t len);
/* Encrypts UTF-8 plaintext -> base64(0x01 || 12-byte IV || AES-256-GCM(gzip(plaintext)) || 16-byte tag) */
int tr_relay_encrypt(const uint8_t key32[32], const char *plaintext, char *out_b64, size_t out_cap);
/* Decrypts base64 payload (supports both 0x01-gzipped and legacy raw) -> UTF-8 plaintext */
int tr_relay_decrypt(const uint8_t key32[32], const char *b64, char *out_plain, size_t out_cap);

/* ======== Network info ======== */
/* Writes comma-separated IPv4s (Tailscale > Wi-Fi/LAN > other) */
int tr_local_ipv4_csv(char *out, size_t out_cap);
/* Writes first global IPv6 address (or empty string) */
int tr_global_ipv6(char *out, size_t out_cap);
/* Writes system hostname */
int tr_hostname(char *out, size_t out_cap);

/* ======== HTTPS / SSE via libcurl (zero JVM) ======== */
int tr_http_post_text(const char *url, const char *body, long timeout_ms);
/* Opens a blocking SSE stream; invokes cb(line, ud) for each `data:` line. Returns 0 on normal stop, <0 on error. */
typedef void (*tr_sse_line_cb)(const char *data_json, void *ud);
int tr_http_sse_listen(const char *url, long timeout_ms, volatile int *cancel_flag, tr_sse_line_cb cb, void *ud);

/* ======== TailRTC Client (Viewer) — pure C11, direct callback ======== */
typedef void (*tr_cli_connected_cb)(void *ud);
typedef void (*tr_cli_disconnected_cb)(void *ud);
typedef void (*tr_cli_dc_open_cb)(void *ud, const char *label);
typedef void (*tr_cli_dc_msg_cb)(void *ud, const uint8_t *data, size_t len, int is_binary);
typedef void (*tr_cli_video_cb)(void *ud, int is_h265, const uint8_t *annexb, size_t len, uint32_t rtp_ts_90khz, int is_keyframe);

typedef struct tr_cli_handle tr_cli_handle_t;
tr_cli_handle_t *tr_cli_create(int prefer_h265,
                               tr_cli_connected_cb on_conn,
                               tr_cli_disconnected_cb on_disc,
                               tr_cli_dc_open_cb on_dc_open,
                               tr_cli_dc_msg_cb on_dc_msg,
                               tr_cli_video_cb on_video,
                               void *ud);
int tr_cli_create_offer(tr_cli_handle_t *h, const char *local_ips, const char *global_ipv6, char *out_sdp, size_t out_cap);
int tr_cli_set_answer(tr_cli_handle_t *h, const char *answer_sdp);
int tr_cli_send_binary(tr_cli_handle_t *h, const uint8_t *data, size_t len, int unordered);
int tr_cli_send_text(tr_cli_handle_t *h, const char *text);
void tr_cli_request_keyframe(tr_cli_handle_t *h);
int tr_cli_is_local_path(tr_cli_handle_t *h);
uint64_t tr_cli_last_rx_age_ms(tr_cli_handle_t *h);
void tr_cli_destroy(tr_cli_handle_t *h);

/* ======== TailRTC Host (Share) — pure C11 ======== */
typedef void (*tr_host_connected_cb)(void *ud);
typedef void (*tr_host_disconnected_cb)(void *ud);
typedef void (*tr_host_keyframe_cb)(void *ud);
typedef void (*tr_host_bitrate_cb)(void *ud, uint32_t bps);
typedef void (*tr_host_dc_open_cb)(void *ud, const char *label);
typedef void (*tr_host_dc_msg_cb)(void *ud, const uint8_t *data, size_t len);

typedef struct tr_host_handle tr_host_handle_t;
tr_host_handle_t *tr_host_create(uint32_t min_bps, uint32_t max_bps,
                                 tr_host_connected_cb on_conn,
                                 tr_host_disconnected_cb on_disc,
                                 tr_host_keyframe_cb on_kf,
                                 tr_host_bitrate_cb on_br,
                                 tr_host_dc_open_cb on_dc_open,
                                 tr_host_dc_msg_cb on_dc_msg,
                                 void *ud);
int tr_host_handle_offer(tr_host_handle_t *h, const char *offer_sdp, const char *host_ips_csv, const char *pref_codec, char *out_answer, size_t out_cap);
int tr_host_send_video(tr_host_handle_t *h, int is_h265, const uint8_t *annexb, size_t len, uint32_t pts_90khz, int is_keyframe);
int tr_host_send_data_binary(tr_host_handle_t *h, const uint8_t *data, size_t len);
void tr_host_set_bitrate_limits(tr_host_handle_t *h, uint32_t min_bps, uint32_t max_bps);
void tr_host_destroy(tr_host_handle_t *h);

/* ======== Non-blocking POSIX helpers for FFmpeg/wf-recorder/clipboard ======== */
int tr_file_read_all(const char *path, char *out, size_t out_cap);
int tr_file_write_all(const char *path, const char *data);
int tr_mkdir_p(const char *path);

/* Non-blocking BGRA video decoder backed by /usr/bin/ffmpeg subprocess */
typedef struct tr_vdec tr_vdec_t;
tr_vdec_t *tr_vdec_create(int is_h265, int out_w, int out_h);
int tr_vdec_feed(tr_vdec_t *d, const uint8_t *annexb, size_t len);
/* Copies latest decoded BGRA frame if a new one arrived. Returns 1 if copied, 0 if no new frame. */
int tr_vdec_take_bgra(tr_vdec_t *d, uint8_t *out_bgra, size_t out_cap, int *out_w, int *out_h, uint64_t *out_seq);
void tr_vdec_destroy(tr_vdec_t *d);

/* ======== Wayland / Hyprland Host Capture (wf-recorder) & Input (ydotool/wtype) ======== */
typedef void (*tr_venc_frame_cb)(void *ud, const uint8_t *annexb, size_t len, uint32_t pts_90khz, int is_keyframe);
typedef struct tr_venc tr_venc_t;
tr_venc_t *tr_venc_create(int max_dim, int fps, int bitrate_kbps, tr_venc_frame_cb cb, void *ud);
void tr_venc_destroy(tr_venc_t *e);

void tr_screen_size(int *out_w, int *out_h);
void tr_input_mouse_move(int abs_x, int abs_y);
void tr_input_mouse_button(int is_down, int button);
void tr_input_wheel(int dx, int dy);
void tr_input_text(const char *utf8);
void tr_input_key(int is_down, const char *code);

#ifdef __cplusplus
}
#endif

#endif
