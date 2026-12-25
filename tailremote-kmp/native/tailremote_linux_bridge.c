#define _GNU_SOURCE
#include "tailremote_linux_bridge.h"

#include "tailrtc.h"
#include "tailrtc_android.h"

#include <arpa/inet.h>
#include <curl/curl.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <openssl/evp.h>
#include <openssl/rand.h>
#include <openssl/sha.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>
#include <zlib.h>

extern int tailrtc_android_get_sock_fd(tailrtc_t *rtc, uint16_t *out_port);

/* ======== Crypto / Compression ======== */

void tr_sha256(const uint8_t *in, size_t len, uint8_t out32[32])
{
    SHA256(in, len, out32);
}

int tr_random_bytes(uint8_t *out, size_t len)
{
    return (RAND_bytes(out, (int)len) == 1) ? 0 : -1;
}

static int gzip_compress_mem(const uint8_t *in, size_t in_len, uint8_t **out, size_t *out_len)
{
    z_stream zs;
    memset(&zs, 0, sizeof(zs));
    if (deflateInit2(&zs, Z_DEFAULT_COMPRESSION, Z_DEFLATED, 15 + 16, 8, Z_DEFAULT_STRATEGY) != Z_OK) {
        return -1;
    }
    size_t cap = deflateBound(&zs, (uLong)in_len) + 32;
    uint8_t *buf = (uint8_t *)malloc(cap);
    if (!buf) { deflateEnd(&zs); return -1; }
    zs.next_in = (Bytef *)in;
    zs.avail_in = (uInt)in_len;
    zs.next_out = buf;
    zs.avail_out = (uInt)cap;
    int rc = deflate(&zs, Z_FINISH);
    *out_len = zs.total_out;
    deflateEnd(&zs);
    if (rc != Z_STREAM_END) { free(buf); return -1; }
    *out = buf;
    return 0;
}

static int gzip_decompress_mem(const uint8_t *in, size_t in_len, uint8_t *out, size_t out_cap, size_t *out_len)
{
    z_stream zs;
    memset(&zs, 0, sizeof(zs));
    if (inflateInit2(&zs, 15 + 16) != Z_OK) return -1;
    zs.next_in = (Bytef *)in;
    zs.avail_in = (uInt)in_len;
    zs.next_out = out;
    zs.avail_out = (uInt)(out_cap > 0 ? out_cap - 1 : 0);
    int rc = inflate(&zs, Z_FINISH);
    *out_len = zs.total_out;
    inflateEnd(&zs);
    if (rc != Z_STREAM_END) return -1;
    out[*out_len] = '\0';
    return 0;
}

int tr_relay_encrypt(const uint8_t key32[32], const char *plaintext, char *out_b64, size_t out_cap)
{
    if (!key32 || !plaintext || !out_b64) return -1;
    uint8_t *gz = NULL;
    size_t gz_len = 0;
    if (gzip_compress_mem((const uint8_t *)plaintext, strlen(plaintext), &gz, &gz_len) != 0) return -1;

    uint8_t iv[12];
    if (RAND_bytes(iv, sizeof(iv)) != 1) { free(gz); return -1; }

    size_t raw_cap = 1 + 12 + gz_len + 16;
    uint8_t *raw = (uint8_t *)malloc(raw_cap);
    if (!raw) { free(gz); return -1; }
    raw[0] = 0x01;
    memcpy(raw + 1, iv, 12);

    EVP_CIPHER_CTX *ctx = EVP_CIPHER_CTX_new();
    int len1 = 0, len2 = 0, ok = 0;
    if (ctx &&
        EVP_EncryptInit_ex(ctx, EVP_aes_256_gcm(), NULL, NULL, NULL) == 1 &&
        EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_GCM_SET_IVLEN, 12, NULL) == 1 &&
        EVP_EncryptInit_ex(ctx, NULL, NULL, key32, iv) == 1 &&
        EVP_EncryptUpdate(ctx, raw + 13, &len1, gz, (int)gz_len) == 1 &&
        EVP_EncryptFinal_ex(ctx, raw + 13 + len1, &len2) == 1 &&
        EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_GCM_GET_TAG, 16, raw + 13 + len1 + len2) == 1) {
        ok = 1;
    }
    if (ctx) EVP_CIPHER_CTX_free(ctx);
    free(gz);
    if (!ok) { free(raw); return -1; }

    size_t raw_len = 13 + (size_t)len1 + (size_t)len2 + 16;
    size_t b64_need = 4 * ((raw_len + 2) / 3) + 1;
    if (b64_need > out_cap) { free(raw); return -2; }
    int b64_len = EVP_EncodeBlock((unsigned char *)out_b64, raw, (int)raw_len);
    free(raw);
    if (b64_len < 0) return -1;
    out_b64[b64_len] = '\0';
    return b64_len;
}

int tr_relay_decrypt(const uint8_t key32[32], const char *b64, char *out_plain, size_t out_cap)
{
    if (!key32 || !b64 || !out_plain || out_cap < 2) return -1;
    size_t blen = strlen(b64);
    uint8_t *raw = (uint8_t *)malloc(blen + 4);
    if (!raw) return -1;
    /* Strip whitespace */
    char *clean = (char *)malloc(blen + 1);
    if (!clean) { free(raw); return -1; }
    size_t clen = 0;
    for (size_t i = 0; i < blen; i++) {
        char c = b64[i];
        if (c != '\n' && c != '\r' && c != ' ' && c != '\t') clean[clen++] = c;
    }
    clean[clen] = '\0';
    int rlen = EVP_DecodeBlock(raw, (const unsigned char *)clean, (int)clen);
    if (rlen < 0) { free(clean); free(raw); return -1; }
    /* Remove padding bytes */
    if (clen >= 1 && clean[clen - 1] == '=') rlen--;
    if (clen >= 2 && clean[clen - 2] == '=') rlen--;
    free(clean);

    int compressed = (rlen > 0 && raw[0] == 0x01);
    size_t hdr = compressed ? 1 : 0;
    if ((size_t)rlen <= hdr + 12 + 16) { free(raw); return -1; }
    const uint8_t *iv = raw + hdr;
    const uint8_t *ct = raw + hdr + 12;
    size_t ct_len = (size_t)rlen - hdr - 12 - 16;
    const uint8_t *tag = raw + rlen - 16;

    uint8_t *pt = (uint8_t *)malloc(ct_len + 16);
    if (!pt) { free(raw); return -1; }

    EVP_CIPHER_CTX *ctx = EVP_CIPHER_CTX_new();
    int len1 = 0, len2 = 0, ok = 0;
    if (ctx &&
        EVP_DecryptInit_ex(ctx, EVP_aes_256_gcm(), NULL, NULL, NULL) == 1 &&
        EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_GCM_SET_IVLEN, 12, NULL) == 1 &&
        EVP_DecryptInit_ex(ctx, NULL, NULL, key32, iv) == 1 &&
        EVP_DecryptUpdate(ctx, pt, &len1, ct, (int)ct_len) == 1 &&
        EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_GCM_SET_TAG, 16, (void *)tag) == 1 &&
        EVP_DecryptFinal_ex(ctx, pt + len1, &len2) == 1) {
        ok = 1;
    }
    if (ctx) EVP_CIPHER_CTX_free(ctx);
    free(raw);
    if (!ok) { free(pt); return -1; }

    size_t pt_len = (size_t)len1 + (size_t)len2;
    int rc = -1;
    if (compressed) {
        size_t dec_len = 0;
        if (gzip_decompress_mem(pt, pt_len, (uint8_t *)out_plain, out_cap, &dec_len) == 0) {
            rc = (int)dec_len;
        }
    } else if (pt_len + 1 <= out_cap) {
        memcpy(out_plain, pt, pt_len);
        out_plain[pt_len] = '\0';
        rc = (int)pt_len;
    }
    free(pt);
    return rc;
}

/* ======== Network info ======== */

static int is_ts_ipv4(const char *ip)
{
    int a = 0, b = 0, c = 0, d = 0;
    if (sscanf(ip, "%d.%d.%d.%d", &a, &b, &c, &d) != 4) return 0;
    return a == 100 && b >= 64 && b <= 127;
}

int tr_local_ipv4_csv(char *out, size_t out_cap)
{
    if (!out || out_cap < 16) return -1;
    out[0] = '\0';
    struct ifaddrs *ifaddr = NULL;
    if (getifaddrs(&ifaddr) != 0) return -1;

    char list[8][64];
    int prios[8];
    int count = 0;
    for (struct ifaddrs *ifa = ifaddr; ifa && count < 8; ifa = ifa->ifa_next) {
        if (!ifa->ifa_addr || ifa->ifa_addr->sa_family != AF_INET) continue;
        if (!(ifa->ifa_flags & IFF_UP) || (ifa->ifa_flags & IFF_LOOPBACK)) continue;
        char ip[INET_ADDRSTRLEN];
        const struct sockaddr_in *s4 = (const struct sockaddr_in *)ifa->ifa_addr;
        if (!inet_ntop(AF_INET, &s4->sin_addr, ip, sizeof(ip))) continue;
        int prio = 1;
        if (is_ts_ipv4(ip) || (ifa->ifa_name && strncmp(ifa->ifa_name, "tailscale", 9) == 0)) prio = 3;
        else if (ifa->ifa_name && (strncmp(ifa->ifa_name, "wl", 2) == 0 || strncmp(ifa->ifa_name, "en", 2) == 0 || strncmp(ifa->ifa_name, "eth", 3) == 0)) prio = 2;
        if (ifa->ifa_name && strncmp(ifa->ifa_name, "waydroid", 8) == 0) prio = 0;
        snprintf(list[count], sizeof(list[0]), "%s", ip);
        prios[count] = prio;
        count++;
    }
    freeifaddrs(ifaddr);

    /* Simple bubble sort descending by priority */
    for (int i = 0; i < count; i++) {
        for (int j = i + 1; j < count; j++) {
            if (prios[j] > prios[i]) {
                int tp = prios[i]; prios[i] = prios[j]; prios[j] = tp;
                char tmp[64];
                memcpy(tmp, list[i], 64);
                memcpy(list[i], list[j], 64);
                memcpy(list[j], tmp, 64);
            }
        }
    }

    size_t pos = 0;
    for (int i = 0; i < count && pos + 2 < out_cap; i++) {
        int m = snprintf(out + pos, out_cap - pos, "%s%s", (i == 0 ? "" : ","), list[i]);
        if (m > 0 && (size_t)m < out_cap - pos) pos += (size_t)m;
    }
    if (pos == 0) snprintf(out, out_cap, "127.0.0.1");
    return 0;
}

int tr_global_ipv6(char *out, size_t out_cap)
{
    if (!out || out_cap < 2) return -1;
    out[0] = '\0';
    struct ifaddrs *ifaddr = NULL;
    if (getifaddrs(&ifaddr) != 0) return -1;
    for (struct ifaddrs *ifa = ifaddr; ifa; ifa = ifa->ifa_next) {
        if (!ifa->ifa_addr || ifa->ifa_addr->sa_family != AF_INET6) continue;
        if (!(ifa->ifa_flags & IFF_UP) || (ifa->ifa_flags & IFF_LOOPBACK)) continue;
        const struct sockaddr_in6 *s6 = (const struct sockaddr_in6 *)ifa->ifa_addr;
        const uint8_t *b = s6->sin6_addr.s6_addr;
        if (IN6_IS_ADDR_LOOPBACK(&s6->sin6_addr) || IN6_IS_ADDR_LINKLOCAL(&s6->sin6_addr) || IN6_IS_ADDR_MULTICAST(&s6->sin6_addr)) continue;
        if ((b[0] & 0xFE) == 0xFC) continue; /* ULA */
        if (inet_ntop(AF_INET6, &s6->sin6_addr, out, (socklen_t)out_cap)) {
            freeifaddrs(ifaddr);
            return 0;
        }
    }
    freeifaddrs(ifaddr);
    return -1;
}

int tr_hostname(char *out, size_t out_cap)
{
    if (!out || out_cap < 2) return -1;
    if (gethostname(out, out_cap - 1) != 0) {
        snprintf(out, out_cap, "Linux");
        return -1;
    }
    out[out_cap - 1] = '\0';
    return 0;
}

/* ======== HTTPS / SSE via libcurl ======== */

static size_t discard_write_cb(void *ptr, size_t size, size_t nmemb, void *ud)
{
    (void)ptr; (void)ud;
    return size * nmemb;
}

int tr_http_post_text(const char *url, const char *body, long timeout_ms)
{
    CURL *curl = curl_easy_init();
    if (!curl) return -1;
    struct curl_slist *headers = NULL;
    headers = curl_slist_append(headers, "Content-Type: text/plain");
    headers = curl_slist_append(headers, "Cache: no");
    curl_easy_setopt(curl, CURLOPT_URL, url);
    curl_easy_setopt(curl, CURLOPT_POST, 1L);
    curl_easy_setopt(curl, CURLOPT_POSTFIELDS, body);
    curl_easy_setopt(curl, CURLOPT_HTTPHEADER, headers);
    curl_easy_setopt(curl, CURLOPT_TIMEOUT_MS, timeout_ms);
    curl_easy_setopt(curl, CURLOPT_CONNECTTIMEOUT_MS, 8000L);
    curl_easy_setopt(curl, CURLOPT_WRITEFUNCTION, discard_write_cb);
    curl_easy_setopt(curl, CURLOPT_NOSIGNAL, 1L);

    CURLcode res = curl_easy_perform(curl);
    long code = 0;
    curl_easy_getinfo(curl, CURLINFO_RESPONSE_CODE, &code);
    curl_slist_free_all(headers);
    curl_easy_cleanup(curl);
    if (res != CURLE_OK) return -1;
    return (code >= 200 && code <= 299) ? 0 : -(int)code;
}

typedef struct sse_ctx {
    char *buf;
    size_t len;
    size_t cap;
    volatile int *cancel_flag;
    tr_sse_line_cb cb;
    void *ud;
} sse_ctx_t;

static size_t sse_write_cb(char *ptr, size_t size, size_t nmemb, void *userdata)
{
    sse_ctx_t *s = (sse_ctx_t *)userdata;
    size_t n = size * nmemb;
    if (s->cancel_flag && *s->cancel_flag) return 0;
    if (s->len + n + 1 > s->cap) {
        size_t ncap = (s->cap + n + 1) * 2;
        if (ncap > 256 * 1024) { s->len = 0; return n; }
        char *nb = (char *)realloc(s->buf, ncap);
        if (!nb) return 0;
        s->buf = nb;
        s->cap = ncap;
    }
    memcpy(s->buf + s->len, ptr, n);
    s->len += n;
    s->buf[s->len] = '\0';

    char *start = s->buf;
    char *nl;
    while ((nl = strchr(start, '\n')) != NULL) {
        *nl = '\0';
        size_t l = strlen(start);
        if (l > 0 && start[l - 1] == '\r') start[--l] = '\0';
        if (strncmp(start, "data:", 5) == 0 && s->cb) {
            char *p = start + 5;
            while (*p == ' ') p++;
            s->cb(p, s->ud);
        }
        start = nl + 1;
        if (s->cancel_flag && *s->cancel_flag) return 0;
    }
    size_t rem = strlen(start);
    memmove(s->buf, start, rem);
    s->len = rem;
    s->buf[rem] = '\0';
    return n;
}

static int sse_xfer_cb(void *clientp, curl_off_t dltotal, curl_off_t dlnow, curl_off_t ultotal, curl_off_t ulnow)
{
    (void)dltotal; (void)dlnow; (void)ultotal; (void)ulnow;
    sse_ctx_t *s = (sse_ctx_t *)clientp;
    return (s->cancel_flag && *s->cancel_flag) ? 1 : 0;
}

int tr_http_sse_listen(const char *url, long timeout_ms, volatile int *cancel_flag, tr_sse_line_cb cb, void *ud)
{
    CURL *curl = curl_easy_init();
    if (!curl) return -1;
    sse_ctx_t s;
    memset(&s, 0, sizeof(s));
    s.cap = 16384;
    s.buf = (char *)malloc(s.cap);
    if (!s.buf) { curl_easy_cleanup(curl); return -1; }
    s.buf[0] = '\0';
    s.cancel_flag = cancel_flag;
    s.cb = cb;
    s.ud = ud;

    struct curl_slist *headers = curl_slist_append(NULL, "Accept: text/event-stream");
    curl_easy_setopt(curl, CURLOPT_URL, url);
    curl_easy_setopt(curl, CURLOPT_HTTPHEADER, headers);
    curl_easy_setopt(curl, CURLOPT_WRITEFUNCTION, sse_write_cb);
    curl_easy_setopt(curl, CURLOPT_WRITEDATA, &s);
    curl_easy_setopt(curl, CURLOPT_XFERINFOFUNCTION, sse_xfer_cb);
    curl_easy_setopt(curl, CURLOPT_XFERINFODATA, &s);
    curl_easy_setopt(curl, CURLOPT_NOPROGRESS, 0L);
    curl_easy_setopt(curl, CURLOPT_CONNECTTIMEOUT_MS, 10000L);
    if (timeout_ms > 0) curl_easy_setopt(curl, CURLOPT_TIMEOUT_MS, timeout_ms);
    curl_easy_setopt(curl, CURLOPT_NOSIGNAL, 1L);

    CURLcode res = curl_easy_perform(curl);
    long code = 0;
    curl_easy_getinfo(curl, CURLINFO_RESPONSE_CODE, &code);
    curl_slist_free_all(headers);
    curl_easy_cleanup(curl);
    free(s.buf);

    if (cancel_flag && *cancel_flag) return 0;
    if (res == CURLE_OPERATION_TIMEDOUT) return 0;
    if (res != CURLE_OK) return -1;
    return (code >= 200 && code <= 299) ? 0 : -(int)code;
}

/* ======== TailRTC Client wrapper ======== */

struct tr_cli_handle {
    tailrtc_android_client_t *cli;
    tr_cli_connected_cb on_conn;
    tr_cli_disconnected_cb on_disc;
    tr_cli_dc_open_cb on_dc_open;
    tr_cli_dc_msg_cb on_dc_msg;
    tr_cli_video_cb on_video;
    void *ud;
};

static void cli_cb_conn(void *ctx) { tr_cli_handle_t *h = (tr_cli_handle_t *)ctx; if (h->on_conn) h->on_conn(h->ud); }
static void cli_cb_disc(void *ctx) { tr_cli_handle_t *h = (tr_cli_handle_t *)ctx; if (h->on_disc) h->on_disc(h->ud); }
static void cli_cb_dco(void *ctx, const char *l) { tr_cli_handle_t *h = (tr_cli_handle_t *)ctx; if (h->on_dc_open) h->on_dc_open(h->ud, l); }
static void cli_cb_dcm(void *ctx, const uint8_t *d, size_t n, int b) { tr_cli_handle_t *h = (tr_cli_handle_t *)ctx; if (h->on_dc_msg) h->on_dc_msg(h->ud, d, n, b); }
static void cli_cb_vid(void *ctx, tailrtc_video_codec_t c, const uint8_t *d, size_t n, uint32_t ts, int kf) {
    tr_cli_handle_t *h = (tr_cli_handle_t *)ctx;
    if (h->on_video) h->on_video(h->ud, c == TAILRTC_CODEC_H265 ? 1 : 0, d, n, ts, kf);
}

tr_cli_handle_t *tr_cli_create(int prefer_h265, tr_cli_connected_cb on_conn, tr_cli_disconnected_cb on_disc,
                               tr_cli_dc_open_cb on_dc_open, tr_cli_dc_msg_cb on_dc_msg, tr_cli_video_cb on_video, void *ud)
{
    tr_cli_handle_t *h = (tr_cli_handle_t *)calloc(1, sizeof(*h));
    if (!h) return NULL;
    h->on_conn = on_conn; h->on_disc = on_disc; h->on_dc_open = on_dc_open;
    h->on_dc_msg = on_dc_msg; h->on_video = on_video; h->ud = ud;

    tailrtc_android_client_cfg_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.ctx = h;
    cfg.on_connected = cli_cb_conn;
    cfg.on_disconnected = cli_cb_disc;
    cfg.on_dc_open = cli_cb_dco;
    cfg.on_dc_message = cli_cb_dcm;
    cfg.on_video_frame = cli_cb_vid;
    cfg.prefer_h265 = prefer_h265;
    h->cli = tailrtc_client_create(&cfg);
    if (!h->cli) { free(h); return NULL; }
    return h;
}

int tr_cli_create_offer(tr_cli_handle_t *h, const char *local_ips, const char *global_ipv6, char *out_sdp, size_t out_cap)
{
    return (h && h->cli) ? tailrtc_client_create_offer_ex(h->cli, local_ips, global_ipv6, out_sdp, out_cap) : -1;
}

int tr_cli_set_answer(tr_cli_handle_t *h, const char *answer_sdp)
{
    return (h && h->cli) ? tailrtc_client_set_answer(h->cli, answer_sdp) : -1;
}

int tr_cli_send_binary(tr_cli_handle_t *h, const uint8_t *data, size_t len, int unordered)
{
    return (h && h->cli) ? tailrtc_client_send_binary(h->cli, data, len, unordered) : -1;
}

int tr_cli_send_text(tr_cli_handle_t *h, const char *text)
{
    return (h && h->cli && text) ? tailrtc_client_send_text(h->cli, text, strlen(text)) : -1;
}

void tr_cli_request_keyframe(tr_cli_handle_t *h) { if (h && h->cli) tailrtc_client_request_keyframe(h->cli); }
int tr_cli_is_local_path(tr_cli_handle_t *h) { return (h && h->cli) ? tailrtc_client_is_local_path(h->cli) : 0; }
uint64_t tr_cli_last_rx_age_ms(tr_cli_handle_t *h) { return (h && h->cli) ? tailrtc_client_last_rx_age_ms(h->cli) : 0; }
void tr_cli_destroy(tr_cli_handle_t *h) { if (!h) return; if (h->cli) tailrtc_client_destroy(h->cli); free(h); }

/* ======== TailRTC Host wrapper ======== */

struct tr_host_handle {
    tailrtc_t *rtc;
    tr_host_connected_cb on_conn;
    tr_host_disconnected_cb on_disc;
    tr_host_keyframe_cb on_kf;
    tr_host_bitrate_cb on_br;
    tr_host_dc_open_cb on_dc_open;
    tr_host_dc_msg_cb on_dc_msg;
    void *ud;
};

static void host_cb_conn(void *ctx) { tr_host_handle_t *h = (tr_host_handle_t *)ctx; if (h->on_conn) h->on_conn(h->ud); }
static void host_cb_disc(void *ctx) { tr_host_handle_t *h = (tr_host_handle_t *)ctx; if (h->on_disc) h->on_disc(h->ud); }
static void host_cb_kf(void *ctx) { tr_host_handle_t *h = (tr_host_handle_t *)ctx; if (h->on_kf) h->on_kf(h->ud); }
static void host_cb_br(void *ctx, uint32_t bps) { tr_host_handle_t *h = (tr_host_handle_t *)ctx; if (h->on_br) h->on_br(h->ud, bps); }
static void host_cb_dco(void *ctx, const char *l) { tr_host_handle_t *h = (tr_host_handle_t *)ctx; if (h->on_dc_open) h->on_dc_open(h->ud, l); }
static void host_cb_dcm(void *ctx, const uint8_t *d, size_t n) { tr_host_handle_t *h = (tr_host_handle_t *)ctx; if (h->on_dc_msg) h->on_dc_msg(h->ud, d, n); }

tr_host_handle_t *tr_host_create(uint32_t min_bps, uint32_t max_bps,
                                 tr_host_connected_cb on_conn, tr_host_disconnected_cb on_disc,
                                 tr_host_keyframe_cb on_kf, tr_host_bitrate_cb on_br,
                                 tr_host_dc_open_cb on_dc_open, tr_host_dc_msg_cb on_dc_msg, void *ud)
{
    tr_host_handle_t *h = (tr_host_handle_t *)calloc(1, sizeof(*h));
    if (!h) return NULL;
    h->on_conn = on_conn; h->on_disc = on_disc; h->on_kf = on_kf;
    h->on_br = on_br; h->on_dc_open = on_dc_open; h->on_dc_msg = on_dc_msg; h->ud = ud;

    tailrtc_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.user_data = h;
    cfg.on_connected = host_cb_conn;
    cfg.on_disconnected = host_cb_disc;
    cfg.on_request_keyframe = host_cb_kf;
    cfg.on_target_bitrate = host_cb_br;
    cfg.on_datachannel_open = host_cb_dco;
    cfg.on_datachannel_message = host_cb_dcm;
    cfg.min_bitrate_bps = min_bps;
    cfg.max_bitrate_bps = max_bps;
    cfg.mtu = 1200;
    h->rtc = tailrtc_create(&cfg);
    if (!h->rtc) { free(h); return NULL; }
    return h;
}

int tr_host_handle_offer(tr_host_handle_t *h, const char *offer_sdp, const char *host_ips_csv, const char *pref_codec, char *out_answer, size_t out_cap)
{
    if (!h || !h->rtc || !offer_sdp || !out_answer) return -1;
    if (pref_codec && pref_codec[0]) tailrtc_set_preferred_codec(h->rtc, pref_codec);

    char ip_buf[512];
    snprintf(ip_buf, sizeof(ip_buf), "%s", host_ips_csv ? host_ips_csv : "127.0.0.1");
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
    if (ip_count == 0) { ips[ip_count++] = "127.0.0.1"; primary_v4 = "127.0.0.1"; }
    if (!primary_v4) primary_v4 = ips[0];

    uint16_t local_port = 0;
    int hfd = tailrtc_android_get_sock_fd(h->rtc, &local_port);
    char srflx_ip[64]; srflx_ip[0] = '\0';
    uint16_t srflx_port = 0;
    int has_srflx = (hfd >= 0 && local_port > 0 &&
                     tailrtc_stun_gather_srflx(hfd, srflx_ip, sizeof(srflx_ip), &srflx_port) == 0 &&
                     strcmp(srflx_ip, primary_v4) != 0);

    int rc = tailrtc_handle_offer(h->rtc, offer_sdp, ips, ip_count, out_answer, out_cap);
    if (rc == 0 && has_srflx) {
        const char *cand_pos = strstr(out_answer, "a=candidate:");
        if (cand_pos) {
            const char *eol = strstr(cand_pos, "\r\n");
            if (eol) {
                char srflx_line[192];
                int slen = snprintf(srflx_line, sizeof(srflx_line),
                                    "a=candidate:9 1 udp 1686052607 %s %u typ srflx raddr %s rport %u generation 0\r\n",
                                    srflx_ip, (unsigned)srflx_port, primary_v4, (unsigned)local_port);
                size_t alen = strlen(out_answer);
                if (slen > 0 && alen + (size_t)slen + 1 < out_cap) {
                    size_t off = (size_t)(eol + 2 - out_answer);
                    memmove(out_answer + off + (size_t)slen, out_answer + off, alen - off + 1);
                    memcpy(out_answer + off, srflx_line, (size_t)slen);
                }
            }
        }
    }
    return rc;
}

int tr_host_send_video(tr_host_handle_t *h, int is_h265, const uint8_t *annexb, size_t len, uint32_t pts_90khz, int is_keyframe)
{
    if (!h || !h->rtc || !annexb || len == 0) return -1;
    tailrtc_video_frame_t vf;
    memset(&vf, 0, sizeof(vf));
    vf.codec = is_h265 ? TAILRTC_CODEC_H265 : TAILRTC_CODEC_H264;
    vf.data = annexb;
    vf.len = len;
    vf.rtp_timestamp_90khz = pts_90khz;
    vf.is_keyframe = is_keyframe;
    return tailrtc_send_video_frame_ex(h->rtc, &vf);
}

int tr_host_send_data_binary(tr_host_handle_t *h, const uint8_t *data, size_t len)
{
    return (h && h->rtc && data) ? tailrtc_send_datachannel_binary(h->rtc, data, len) : -1;
}

void tr_host_set_bitrate_limits(tr_host_handle_t *h, uint32_t min_bps, uint32_t max_bps)
{
    if (h && h->rtc) tailrtc_set_bitrate_limits(h->rtc, min_bps, max_bps);
}

void tr_host_destroy(tr_host_handle_t *h)
{
    if (!h) return;
    if (h->rtc) tailrtc_destroy(h->rtc);
    free(h);
}

/* ======== Simple POSIX file helpers ======== */

int tr_file_read_all(const char *path, char *out, size_t out_cap)
{
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    size_t n = fread(out, 1, out_cap - 1, f);
    out[n] = '\0';
    fclose(f);
    return (int)n;
}

int tr_file_write_all(const char *path, const char *data)
{
    FILE *f = fopen(path, "wb");
    if (!f) return -1;
    size_t len = strlen(data);
    size_t w = fwrite(data, 1, len, f);
    fclose(f);
    return (w == len) ? 0 : -1;
}

int tr_mkdir_p(const char *path)
{
    char tmp[512];
    snprintf(tmp, sizeof(tmp), "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            mkdir(tmp, 0700);
            *p = '/';
        }
    }
    return (mkdir(tmp, 0700) == 0 || errno == EEXIST) ? 0 : -1;
}

/* ======== Low-latency BGRA video decoder via /usr/bin/ffmpeg subprocess ======== */

struct tr_vdec {
    pid_t pid;
    int in_fd;
    int out_fd;
    int width;
    int height;
    int frame_bytes;
    uint8_t *frame_buf;
    uint8_t *read_buf;
    size_t read_pos;
    uint64_t seq;
    atomic_int running;
    pthread_t rx_thread;
    pthread_mutex_t lock;
};

static void *vdec_reader_thread(void *arg)
{
    tr_vdec_t *d = (tr_vdec_t *)arg;
    while (atomic_load(&d->running)) {
        size_t need = (size_t)d->frame_bytes - d->read_pos;
        ssize_t n = read(d->out_fd, d->read_buf + d->read_pos, need);
        if (n <= 0) {
            if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
            break;
        }
        d->read_pos += (size_t)n;
        if (d->read_pos >= (size_t)d->frame_bytes) {
            pthread_mutex_lock(&d->lock);
            memcpy(d->frame_buf, d->read_buf, (size_t)d->frame_bytes);
            d->seq++;
            pthread_mutex_unlock(&d->lock);
            d->read_pos = 0;
        }
    }
    return NULL;
}

tr_vdec_t *tr_vdec_create(int is_h265, int out_w, int out_h)
{
    if (out_w < 64) out_w = 540;
    if (out_h < 64) out_h = 960;
    /* Keep even dims */
    out_w &= ~1;
    out_h &= ~1;

    int in_p[2], out_p[2];
    if (pipe(in_p) != 0) return NULL;
    if (pipe(out_p) != 0) { close(in_p[0]); close(in_p[1]); return NULL; }

    pid_t pid = fork();
    if (pid < 0) {
        close(in_p[0]); close(in_p[1]); close(out_p[0]); close(out_p[1]);
        return NULL;
    }
    if (pid == 0) {
        dup2(in_p[0], STDIN_FILENO);
        dup2(out_p[1], STDOUT_FILENO);
        int devnull = open("/dev/null", O_WRONLY);
        if (devnull >= 0) { dup2(devnull, STDERR_FILENO); close(devnull); }
        close(in_p[0]); close(in_p[1]); close(out_p[0]); close(out_p[1]);

        char scale_arg[64];
        snprintf(scale_arg, sizeof(scale_arg), "scale=%d:%d:flags=fast_bilinear", out_w, out_h);
        const char *fmt = is_h265 ? "hevc" : "h264";
        char *const argv[] = {
            (char *)"ffmpeg",
            (char *)"-loglevel", (char *)"quiet",
            (char *)"-fflags", (char *)"nobuffer+discardcorrupt",
            (char *)"-flags", (char *)"low_delay",
            (char *)"-probesize", (char *)"32768",
            (char *)"-analyzeduration", (char *)"0",
            (char *)"-f", (char *)fmt,
            (char *)"-i", (char *)"pipe:0",
            (char *)"-vf", scale_arg,
            (char *)"-f", (char *)"rawvideo",
            (char *)"-pix_fmt", (char *)"bgra",
            (char *)"pipe:1",
            NULL
        };
        execvp("ffmpeg", argv);
        _exit(127);
    }

    close(in_p[0]);
    close(out_p[1]);
    /* Non-blocking stdin write so network thread never stalls */
    int fl = fcntl(in_p[1], F_GETFL, 0);
    fcntl(in_p[1], F_SETFL, fl | O_NONBLOCK);
    signal(SIGPIPE, SIG_IGN);

    tr_vdec_t *d = (tr_vdec_t *)calloc(1, sizeof(*d));
    if (!d) {
        close(in_p[1]); close(out_p[0]); kill(pid, SIGKILL); waitpid(pid, NULL, 0);
        return NULL;
    }
    d->pid = pid;
    d->in_fd = in_p[1];
    d->out_fd = out_p[0];
    d->width = out_w;
    d->height = out_h;
    d->frame_bytes = out_w * out_h * 4;
    d->frame_buf = (uint8_t *)malloc((size_t)d->frame_bytes);
    d->read_buf = (uint8_t *)malloc((size_t)d->frame_bytes);
    pthread_mutex_init(&d->lock, NULL);
    atomic_init(&d->running, 1);
    pthread_create(&d->rx_thread, NULL, vdec_reader_thread, d);
    return d;
}

int tr_vdec_feed(tr_vdec_t *d, const uint8_t *annexb, size_t len)
{
    if (!d || d->in_fd < 0 || !annexb || len == 0) return -1;
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = write(d->in_fd, annexb + sent, len - sent);
        if (n > 0) sent += (size_t)n;
        else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        else return -1;
    }
    return (int)sent;
}

int tr_vdec_take_bgra(tr_vdec_t *d, uint8_t *out_bgra, size_t out_cap, int *out_w, int *out_h, uint64_t *out_seq)
{
    if (!d || !out_bgra || out_cap < (size_t)d->frame_bytes) return 0;
    pthread_mutex_lock(&d->lock);
    uint64_t cur = d->seq;
    if (cur == 0 || (out_seq && cur == *out_seq)) {
        pthread_mutex_unlock(&d->lock);
        return 0;
    }
    memcpy(out_bgra, d->frame_buf, (size_t)d->frame_bytes);
    if (out_w) *out_w = d->width;
    if (out_h) *out_h = d->height;
    if (out_seq) *out_seq = cur;
    pthread_mutex_unlock(&d->lock);
    return 1;
}

void tr_vdec_destroy(tr_vdec_t *d)
{
    if (!d) return;
    atomic_store(&d->running, 0);
    if (d->in_fd >= 0) { close(d->in_fd); d->in_fd = -1; }
    if (d->out_fd >= 0) { close(d->out_fd); d->out_fd = -1; }
    if (d->pid > 0) {
        kill(d->pid, SIGTERM);
        waitpid(d->pid, NULL, 0);
        d->pid = -1;
    }
    pthread_join(d->rx_thread, NULL);
    pthread_mutex_destroy(&d->lock);
    free(d->frame_buf);
    free(d->read_buf);
    free(d);
}

/* ======== Wayland / Hyprland Host Capture (wf-recorder) & Input (ydotool/wtype) ======== */

static uint64_t host_now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

struct tr_venc {
    pid_t pid;
    int out_fd;
    int fps;
    atomic_int running;
    pthread_t rx_thread;
    tr_venc_frame_cb cb;
    void *ud;
};

static size_t find_start_code(const uint8_t *buf, size_t len, size_t from, size_t *sc_len)
{
    for (size_t i = from; i + 3 < len; i++) {
        if (buf[i] == 0 && buf[i + 1] == 0) {
            if (buf[i + 2] == 1) { *sc_len = 3; return i; }
            if (i + 4 < len && buf[i + 2] == 0 && buf[i + 3] == 1) { *sc_len = 4; return i; }
        }
    }
    return len;
}

static void *venc_reader_thread(void *arg)
{
    tr_venc_t *e = (tr_venc_t *)arg;
    size_t cap = 512 * 1024;
    size_t len = 0;
    uint8_t *buf = (uint8_t *)malloc(cap);
    if (!buf) return NULL;
    uint64_t start_ms = host_now_ms();
    int have_sps = 0;
    uint8_t *au = (uint8_t *)malloc(cap);
    size_t au_len = 0;
    int au_key = 0;
    int au_has_vcl = 0;

    while (atomic_load(&e->running)) {
        if (len + 65536 > cap) {
            if (cap >= 4 * 1024 * 1024) { len = 0; au_len = 0; au_has_vcl = 0; }
            else {
                cap *= 2;
                uint8_t *nb = (uint8_t *)realloc(buf, cap);
                uint8_t *na = (uint8_t *)realloc(au, cap);
                if (!nb || !na) break;
                buf = nb; au = na;
            }
        }
        ssize_t n = read(e->out_fd, buf + len, 65536);
        if (n <= 0) {
            if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
            break;
        }
        len += (size_t)n;

        /* Split complete NALs (keep trailing incomplete NAL in buf) */
        size_t sc1 = 0;
        size_t p1 = find_start_code(buf, len, 0, &sc1);
        while (p1 < len) {
            size_t sc2 = 0;
            size_t p2 = find_start_code(buf, len, p1 + sc1, &sc2);
            if (p2 >= len) break; /* wait for next start code */
            size_t nal_len = p2 - p1;
            const uint8_t *nal = buf + p1;
            uint8_t nal_type = (nal_len > sc1) ? (nal[sc1] & 0x1Fu) : 0;

            /* Flush accumulated AU when a new frame header (SPS/AUD) or a new frame's FIRST slice arrives.
             * In H.264 Exp-Golomb, first_mb_in_slice == 0 iff MSB of the first RBSP byte is 1. */
            int is_vcl = (nal_type == 1 || nal_type == 5);
            int is_first_slice = is_vcl && nal_len > sc1 + 1 && ((nal[sc1 + 1] & 0x80u) != 0);
            int is_boundary = (nal_type == 7 || nal_type == 9);
            if (au_has_vcl && (is_boundary || is_first_slice)) {
                if (e->cb && au_len > 0) {
                    uint32_t pts90 = (uint32_t)((host_now_ms() - start_ms) * 90ULL);
                    e->cb(e->ud, au, au_len, pts90, au_key);
                }
                au_len = 0; au_key = 0; au_has_vcl = 0;
            }
            if (nal_type == 7) have_sps = 1;
            if (nal_type == 5) au_key = 1;
            if (is_vcl) au_has_vcl = 1;
            if (au_len + nal_len <= cap) {
                memcpy(au + au_len, nal, nal_len);
                au_len += nal_len;
            }
            p1 = p2;
            sc1 = sc2;
            (void)have_sps;
        }
        if (p1 > 0 && p1 <= len) {
            memmove(buf, buf + p1, len - p1);
            len -= p1;
        }
    }
    free(au);
    free(buf);
    return NULL;
}

tr_venc_t *tr_venc_create(int max_dim, int fps, int bitrate_kbps, tr_venc_frame_cb cb, void *ud)
{
    if (fps < 10) fps = 30;
    if (fps > 60) fps = 60;
    if (bitrate_kbps < 500) bitrate_kbps = 2500;
    int out_p[2];
    if (pipe(out_p) != 0) return NULL;

    pid_t pid = fork();
    if (pid < 0) { close(out_p[0]); close(out_p[1]); return NULL; }
    if (pid == 0) {
        dup2(out_p[1], STDOUT_FILENO);
        int devnull = open("/dev/null", O_WRONLY);
        if (devnull >= 0) { dup2(devnull, STDERR_FILENO); close(devnull); }
        close(out_p[0]); close(out_p[1]);

        char fps_s[16], g_s[24], br_s[32], max_s[32], buf_s[32], filter_s[96], x264_s[256];
        int vbv_buf = (bitrate_kbps / 2 > 400) ? (bitrate_kbps / 2) : 400;
        snprintf(fps_s, sizeof(fps_s), "%d", fps);
        snprintf(g_s, sizeof(g_s), "g=%d", fps);
        snprintf(br_s, sizeof(br_s), "b=%dk", bitrate_kbps);
        snprintf(max_s, sizeof(max_s), "maxrate=%dk", bitrate_kbps);
        snprintf(buf_s, sizeof(buf_s), "bufsize=%dk", vbv_buf);
        snprintf(x264_s, sizeof(x264_s),
                 "x264-params=repeat-headers=1:colorprim=bt709:transfer=bt709:colormatrix=bt709:fullrange=off:scenecut=0:rc-lookahead=0:slices=1:sliced-threads=0:vbv-maxrate=%d:vbv-bufsize=%d",
                 bitrate_kbps, vbv_buf);
        int sw = 1920, sh = 1080;
        tr_screen_size(&sw, &sh);
        if (max_dim > 0 && (sw > max_dim || sh > max_dim)) {
            int dw = (sw >= sh) ? max_dim : (int)((long)sw * max_dim / sh);
            int dh = (sh >= sw) ? max_dim : (int)((long)sh * max_dim / sw);
            dw &= ~1; dh &= ~1;
            snprintf(filter_s, sizeof(filter_s), "scale=%d:%d:out_color_matrix=bt709:out_range=tv,format=yuv420p", dw, dh);
        } else {
            snprintf(filter_s, sizeof(filter_s), "scale=out_color_matrix=bt709:out_range=tv,format=yuv420p");
        }
        char *const argv[] = {
            (char *)"wf-recorder", (char *)"-y", (char *)"-D",
            (char *)"-m", (char *)"h264", (char *)"-c", (char *)"libx264",
            (char *)"-x", (char *)"yuv420p", (char *)"-r", fps_s, (char *)"-b", (char *)"0",
            (char *)"-F", filter_s,
            (char *)"-p", (char *)"preset=ultrafast",
            (char *)"-p", (char *)"tune=zerolatency",
            (char *)"-p", (char *)"repeat-headers=1",
            (char *)"-p", (char *)"crf=26",
            (char *)"-p", g_s,
            (char *)"-p", br_s,
            (char *)"-p", max_s,
            (char *)"-p", buf_s,
            (char *)"-p", x264_s,
            (char *)"-f", (char *)"/dev/stdout", NULL
        };
        execvp("wf-recorder", argv);
        _exit(127);
    }

    close(out_p[1]);
    tr_venc_t *e = (tr_venc_t *)calloc(1, sizeof(*e));
    if (!e) { close(out_p[0]); kill(pid, SIGTERM); waitpid(pid, NULL, 0); return NULL; }
    e->pid = pid;
    e->out_fd = out_p[0];
    e->fps = fps;
    e->cb = cb;
    e->ud = ud;
    atomic_init(&e->running, 1);
    pthread_create(&e->rx_thread, NULL, venc_reader_thread, e);
    return e;
}

void tr_venc_destroy(tr_venc_t *e)
{
    if (!e) return;
    atomic_store(&e->running, 0);
    if (e->out_fd >= 0) { close(e->out_fd); e->out_fd = -1; }
    if (e->pid > 0) {
        kill(e->pid, SIGINT);
        usleep(100000);
        kill(e->pid, SIGTERM);
        waitpid(e->pid, NULL, 0);
        e->pid = -1;
    }
    pthread_join(e->rx_thread, NULL);
    free(e);
}

void tr_screen_size(int *out_w, int *out_h)
{
    int w = 1920, h = 1080;
    FILE *p = popen("hyprctl monitors -j 2>/dev/null", "r");
    if (p) {
        char buf[8192];
        size_t n = fread(buf, 1, sizeof(buf) - 1, p);
        buf[n] = '\0';
        pclose(p);
        const char *pw = strstr(buf, "\"width\"");
        const char *ph = strstr(buf, "\"height\"");
        if (pw) sscanf(pw, "\"width\": %d", &w);
        if (ph) sscanf(ph, "\"height\": %d", &h);
    }
    if (w < 100) w = 1920;
    if (h < 100) h = 1080;
    if (out_w) *out_w = w;
    if (out_h) *out_h = h;
}

static void spawn_detached(char *const argv[])
{
    pid_t pid = fork();
    if (pid == 0) {
        pid_t grand = fork();
        if (grand == 0) {
            if (!getenv("YDOTOOL_SOCKET")) {
                char sock[128];
                const char *rt = getenv("XDG_RUNTIME_DIR");
                snprintf(sock, sizeof(sock), "%s/.ydotool_socket", rt ? rt : "/run/user/1000");
                setenv("YDOTOOL_SOCKET", sock, 0);
            }
            int devnull = open("/dev/null", O_RDWR);
            if (devnull >= 0) {
                dup2(devnull, STDIN_FILENO);
                dup2(devnull, STDOUT_FILENO);
                dup2(devnull, STDERR_FILENO);
                close(devnull);
            }
            execvp(argv[0], argv);
            _exit(127);
        }
        _exit(0);
    }
    if (pid > 0) waitpid(pid, NULL, 0);
}

void tr_input_mouse_move(int abs_x, int abs_y)
{
    char sx[16], sy[16];
    snprintf(sx, sizeof(sx), "%d", abs_x);
    snprintf(sy, sizeof(sy), "%d", abs_y);
    char *const argv[] = { (char *)"ydotool", (char *)"mousemove", (char *)"-a", (char *)"-x", sx, (char *)"-y", sy, NULL };
    spawn_detached(argv);
}

void tr_input_mouse_button(int is_down, int button)
{
    /* ydotool: 0x00=left, 0x01=right, 0x02=middle; 0x40=down, 0x80=up */
    int btn = (button == 2) ? 0x01 : (button == 1 ? 0x02 : 0x00);
    int flag = is_down ? 0x40 : 0x80;
    char code[16];
    snprintf(code, sizeof(code), "0x%x", flag | btn);
    char *const argv[] = { (char *)"ydotool", (char *)"click", code, NULL };
    spawn_detached(argv);
}

void tr_input_wheel(int dx, int dy)
{
    char sx[16], sy[16];
    snprintf(sx, sizeof(sx), "%d", dx);
    snprintf(sy, sizeof(sy), "%d", dy);
    char *const argv[] = { (char *)"ydotool", (char *)"mousemove", (char *)"-w", (char *)"-x", sx, (char *)"-y", sy, NULL };
    spawn_detached(argv);
}

void tr_input_text(const char *utf8)
{
    if (!utf8 || !utf8[0]) return;
    char *const argv[] = { (char *)"wtype", (char *)"--", (char *)utf8, NULL };
    spawn_detached(argv);
}

void tr_input_key(int is_down, const char *code)
{
    if (!code) return;
    int key = 0;
    if (strcmp(code, "Enter") == 0) key = 28;
    else if (strcmp(code, "Backspace") == 0) key = 14;
    else if (strcmp(code, "Tab") == 0) key = 15;
    else if (strcmp(code, "Escape") == 0) key = 1;
    else if (strcmp(code, "Space") == 0) key = 57;
    else if (strcmp(code, "ArrowUp") == 0) key = 103;
    else if (strcmp(code, "ArrowDown") == 0) key = 108;
    else if (strcmp(code, "ArrowLeft") == 0) key = 105;
    else if (strcmp(code, "ArrowRight") == 0) key = 106;
    if (key == 0) return;
    char ks[24];
    snprintf(ks, sizeof(ks), "%d:%d", key, is_down ? 1 : 0);
    char *const argv[] = { (char *)"ydotool", (char *)"key", ks, NULL };
    spawn_detached(argv);
}
