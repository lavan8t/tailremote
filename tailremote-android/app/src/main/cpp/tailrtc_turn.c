#include "tailrtc_turn.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <mbedtls/md.h>
#include <netdb.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#if defined(__ANDROID__)
#include <android/log.h>
#else
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_WARN 5
#define __android_log_print(prio, tag, fmt, ...) ((void)(prio), fprintf(stderr, "[%s] " fmt "\n", tag, ##__VA_ARGS__))
#endif

#define STUN_MAGIC_COOKIE        0x2112A442u
#define TURN_ALLOCATE_REQ        0x0003u
#define TURN_ALLOCATE_RESP       0x0103u
#define TURN_ALLOCATE_ERR        0x0113u
#define TURN_REFRESH_REQ         0x0004u
#define TURN_CREATE_PERM_REQ     0x0008u
#define TURN_SEND_IND            0x0016u
#define TURN_DATA_IND            0x0017u

#define ATTR_USERNAME            0x0006u
#define ATTR_MESSAGE_INTEGRITY   0x0008u
#define ATTR_LIFETIME            0x000Du
#define ATTR_XOR_PEER_ADDR       0x0012u
#define ATTR_DATA                0x0013u
#define ATTR_REALM               0x0014u
#define ATTR_NONCE               0x0015u
#define ATTR_XOR_RELAYED_ADDR    0x0016u
#define ATTR_REQUESTED_TRANSPORT 0x0019u

/* ======== Minimal RFC 1321 MD5 (no extra Mbed TLS config needed) ======== */

typedef struct {
    uint32_t s[4];
    uint64_t bits;
    uint8_t buf[64];
} md5_ctx_t;

static uint32_t md5_rotl(uint32_t x, uint32_t n) { return (x << n) | (x >> (32 - n)); }

static void md5_transform(uint32_t s[4], const uint8_t block[64])
{
    static const uint32_t k[64] = {
        0xd76aa478u,0xe8c7b756u,0x242070dbu,0xc1bdceeeu,0xf57c0fafu,0x4787c62au,0xa8304613u,0xfd469501u,
        0x698098d8u,0x8b44f7afu,0xffff5bb1u,0x895cd7beu,0x6b901122u,0xfd987193u,0xa679438eu,0x49b40821u,
        0xf61e2562u,0xc040b340u,0x265e5a51u,0xe9b6c7aau,0xd62f105du,0x02441453u,0xd8a1e681u,0xe7d3fbc8u,
        0x21e1cde6u,0xc33707d6u,0xf4d50d87u,0x455a14edu,0xa9e3e905u,0xfcefa3f8u,0x676f02d9u,0x8d2a4c8au,
        0xfffa3942u,0x8771f681u,0x6d9d6122u,0xfde5380cu,0xa4beea44u,0x4bdecfa9u,0xf6bb4b60u,0xbebfbc70u,
        0x289b7ec6u,0xeaa127fau,0xd4ef3085u,0x04881d05u,0xd9d4d039u,0xe6db99e5u,0x1fa27cf8u,0xc4ac5665u,
        0xf4292244u,0x432aff97u,0xab9423a7u,0xfc93a039u,0x655b59c3u,0x8f0ccc92u,0xffeff47du,0x85845dd1u,
        0x6fa87e4fu,0xfe2ce6e0u,0xa3014314u,0x4e0811a1u,0xf7537e82u,0xbd3af235u,0x2ad7d2bbu,0xeb86d391u,
    };
    static const uint32_t r[64] = {
        7,12,17,22,7,12,17,22,7,12,17,22,7,12,17,22,
        5, 9,14,20,5, 9,14,20,5, 9,14,20,5, 9,14,20,
        4,11,16,23,4,11,16,23,4,11,16,23,4,11,16,23,
        6,10,15,21,6,10,15,21,6,10,15,21,6,10,15,21,
    };
    uint32_t m[16];
    for (int i = 0; i < 16; i++) {
        m[i] = (uint32_t)block[i*4] | ((uint32_t)block[i*4+1] << 8) |
               ((uint32_t)block[i*4+2] << 16) | ((uint32_t)block[i*4+3] << 24);
    }
    uint32_t a = s[0], b = s[1], c = s[2], d = s[3];
    for (uint32_t i = 0; i < 64; i++) {
        uint32_t f, g;
        if (i < 16)      { f = (b & c) | (~b & d); g = i; }
        else if (i < 32) { f = (d & b) | (~d & c); g = (5 * i + 1) % 16; }
        else if (i < 48) { f = b ^ c ^ d;          g = (3 * i + 5) % 16; }
        else             { f = c ^ (b | ~d);       g = (7 * i) % 16; }
        uint32_t tmp = d;
        d = c; c = b;
        b = b + md5_rotl(a + f + k[i] + m[g], r[i]);
        a = tmp;
    }
    s[0] += a; s[1] += b; s[2] += c; s[3] += d;
}

static void md5_bytes(const uint8_t *in, size_t len, uint8_t out[16])
{
    md5_ctx_t ctx;
    ctx.s[0] = 0x67452301u; ctx.s[1] = 0xefcdab89u;
    ctx.s[2] = 0x98badcfeu; ctx.s[3] = 0x10325476u;
    ctx.bits = (uint64_t)len * 8ULL;
    size_t off = 0;
    while (len - off >= 64) { md5_transform(ctx.s, in + off); off += 64; }
    size_t rem = len - off;
    memset(ctx.buf, 0, sizeof(ctx.buf));
    if (rem > 0) memcpy(ctx.buf, in + off, rem);
    ctx.buf[rem++] = 0x80;
    if (rem > 56) { md5_transform(ctx.s, ctx.buf); memset(ctx.buf, 0, sizeof(ctx.buf)); }
    for (int i = 0; i < 8; i++) ctx.buf[56 + i] = (uint8_t)((ctx.bits >> (8 * i)) & 0xFFu);
    md5_transform(ctx.s, ctx.buf);
    for (int i = 0; i < 4; i++) {
        out[i*4]   = (uint8_t)(ctx.s[i] & 0xFFu);
        out[i*4+1] = (uint8_t)((ctx.s[i] >> 8) & 0xFFu);
        out[i*4+2] = (uint8_t)((ctx.s[i] >> 16) & 0xFFu);
        out[i*4+3] = (uint8_t)((ctx.s[i] >> 24) & 0xFFu);
    }
}

/* ======== Helpers ======== */

struct tailrtc_turn_s {
    int sock_fd;
    struct sockaddr_in server_addr;
    char relay_ip[64];
    uint16_t relay_port;
    char username[128];
    char password[128];
    char realm[128];
    char nonce[128];
    uint8_t ha1[16];
    uint64_t last_refresh_ms;
};

static uint64_t turn_now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

static void wr16(uint8_t *p, uint16_t v) { p[0] = (uint8_t)(v >> 8); p[1] = (uint8_t)(v & 0xFFu); }
static void wr32(uint8_t *p, uint32_t v) { p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16); p[2] = (uint8_t)(v >> 8); p[3] = (uint8_t)v; }
static uint16_t rd16(const uint8_t *p) { return (uint16_t)(((uint16_t)p[0] << 8) | p[1]); }
static uint32_t rd32(const uint8_t *p) { return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3]; }

static void turn_rand(uint8_t *out, size_t len)
{
    int fd = open("/dev/urandom", O_RDONLY);
    if (fd >= 0) {
        size_t got = 0;
        while (got < len) {
            ssize_t n = read(fd, out + got, len - got);
            if (n <= 0) break;
            got += (size_t)n;
        }
        close(fd);
    } else {
        uint64_t t = turn_now_ms();
        for (size_t i = 0; i < len; i++) out[i] = (uint8_t)((t >> (i & 7)) ^ (i * 37));
    }
}

static size_t append_attr(uint8_t *buf, size_t off, uint16_t type, const void *val, uint16_t len)
{
    wr16(buf + off, type);
    wr16(buf + off + 2, len);
    off += 4;
    if (len > 0) memcpy(buf + off, val, len);
    off += len;
    while (off & 3u) buf[off++] = 0;
    return off;
}

static size_t append_xor_addr(uint8_t *buf, size_t off, uint16_t type, const struct in_addr *ip4, uint16_t port)
{
    uint8_t v[8];
    v[0] = 0;
    v[1] = 0x01; /* IPv4 */
    wr16(v + 2, port ^ (uint16_t)(STUN_MAGIC_COOKIE >> 16));
    uint32_t ip_n = ntohl(ip4->s_addr) ^ STUN_MAGIC_COOKIE;
    wr32(v + 4, ip_n);
    return append_attr(buf, off, type, v, 8);
}

static size_t append_integrity(uint8_t *pkt, size_t off, const uint8_t ha1[16])
{
    /* Length header must include MESSAGE-INTEGRITY (24 bytes) before HMAC. */
    wr16(pkt + 2, (uint16_t)((off - 20u) + 24u));
    uint8_t mac[20];
    const mbedtls_md_info_t *info = mbedtls_md_info_from_type(MBEDTLS_MD_SHA1);
    mbedtls_md_hmac(info, ha1, 16, pkt, off, mac);
    return append_attr(pkt, off, ATTR_MESSAGE_INTEGRITY, mac, 20);
}

static void init_hdr(uint8_t *pkt, uint16_t type, uint8_t tx[12])
{
    wr16(pkt, type);
    wr16(pkt + 2, 0);
    wr32(pkt + 4, STUN_MAGIC_COOKIE);
    turn_rand(tx, 12);
    memcpy(pkt + 8, tx, 12);
}

static void compute_ha1(tailrtc_turn_t *t)
{
    char s[400];
    int n = snprintf(s, sizeof(s), "%s:%s:%s", t->username, t->realm, t->password);
    if (n > 0) md5_bytes((const uint8_t *)s, (size_t)n, t->ha1);
}

static int parse_attr_str(const uint8_t *pkt, size_t len, uint16_t wanted, char *out, size_t out_cap)
{
    if (len < 20) return -1;
    size_t end = 20u + rd16(pkt + 2);
    if (end > len) end = len;
    for (size_t off = 20; off + 4 <= end; ) {
        uint16_t at = rd16(pkt + off);
        uint16_t al = rd16(pkt + off + 2);
        off += 4;
        if (off + al > end) break;
        if (at == wanted) {
            size_t c = al < out_cap - 1 ? al : out_cap - 1;
            memcpy(out, pkt + off, c);
            out[c] = '\0';
            return 0;
        }
        off += (al + 3u) & ~3u;
    }
    return -1;
}

static int parse_xor_addr(const uint8_t *pkt, size_t len, uint16_t wanted, struct in_addr *out_ip, uint16_t *out_port)
{
    if (len < 20) return -1;
    size_t end = 20u + rd16(pkt + 2);
    if (end > len) end = len;
    for (size_t off = 20; off + 4 <= end; ) {
        uint16_t at = rd16(pkt + off);
        uint16_t al = rd16(pkt + off + 2);
        off += 4;
        if (off + al > end) break;
        if (at == wanted && al >= 8 && pkt[off + 1] == 0x01) {
            uint16_t p = rd16(pkt + off + 2) ^ (uint16_t)(STUN_MAGIC_COOKIE >> 16);
            uint32_t ip_h = rd32(pkt + off + 4) ^ STUN_MAGIC_COOKIE;
            out_ip->s_addr = htonl(ip_h);
            *out_port = p;
            return 0;
        }
        off += (al + 3u) & ~3u;
    }
    return -1;
}

static int wait_resp(tailrtc_turn_t *t, const uint8_t tx[12], uint8_t *rx, size_t rx_cap, int timeout_ms)
{
    uint64_t deadline = turn_now_ms() + (uint64_t)timeout_ms;
    while (turn_now_ms() < deadline) {
        int rem = (int)(deadline - turn_now_ms());
        if (rem < 10) rem = 10;
        struct pollfd pfd = { t->sock_fd, POLLIN, 0 };
        if (poll(&pfd, 1, rem) <= 0 || !(pfd.revents & POLLIN)) continue;
        struct sockaddr_storage from;
        socklen_t fl = sizeof(from);
        ssize_t n = recvfrom(t->sock_fd, rx, rx_cap, 0, (struct sockaddr *)&from, &fl);
        if (n >= 20 && rd32(rx + 4) == STUN_MAGIC_COOKIE && memcmp(rx + 8, tx, 12) == 0) {
            return (int)n;
        }
    }
    return -1;
}

tailrtc_turn_t *tailrtc_turn_allocate(const char *host, uint16_t port, const char *username, const char *password)
{
    if (!host || !host[0] || !username || !username[0] || !password || !password[0] || port == 0) return NULL;
    char port_s[16];
    snprintf(port_s, sizeof(port_s), "%u", (unsigned)port);
    struct addrinfo hints;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_DGRAM;
    struct addrinfo *res = NULL;
    if (getaddrinfo(host, port_s, &hints, &res) != 0 || !res) {
        __android_log_print(ANDROID_LOG_WARN, "TailRtcTURN", "DNS failed for %s:%s", host, port_s);
        return NULL;
    }

    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) { freeaddrinfo(res); return NULL; }
    int fl = fcntl(fd, F_GETFL, 0);
    fcntl(fd, F_SETFL, fl | O_NONBLOCK);

    tailrtc_turn_t *t = (tailrtc_turn_t *)calloc(1, sizeof(*t));
    if (!t) { close(fd); freeaddrinfo(res); return NULL; }
    t->sock_fd = fd;
    memcpy(&t->server_addr, res->ai_addr, sizeof(struct sockaddr_in));
    freeaddrinfo(res);
    snprintf(t->username, sizeof(t->username), "%s", username);
    snprintf(t->password, sizeof(t->password), "%s", password);

    /* Step 1: Unauthenticated Allocate to obtain REALM + NONCE */
    uint8_t pkt[512], rx[1024], tx[12];
    init_hdr(pkt, TURN_ALLOCATE_REQ, tx);
    uint8_t tr[4] = { 17, 0, 0, 0 }; /* UDP */
    size_t off = append_attr(pkt, 20, ATTR_REQUESTED_TRANSPORT, tr, 4);
    wr16(pkt + 2, (uint16_t)(off - 20));
    sendto(t->sock_fd, pkt, off, 0, (struct sockaddr *)&t->server_addr, sizeof(t->server_addr));

    int rn = wait_resp(t, tx, rx, sizeof(rx), 1500);
    if (rn < 20 || rd16(rx) != TURN_ALLOCATE_ERR ||
        parse_attr_str(rx, (size_t)rn, ATTR_REALM, t->realm, sizeof(t->realm)) != 0 ||
        parse_attr_str(rx, (size_t)rn, ATTR_NONCE, t->nonce, sizeof(t->nonce)) != 0) {
        __android_log_print(ANDROID_LOG_WARN, "TailRtcTURN", "Allocate challenge failed rn=%d", rn);
        tailrtc_turn_destroy(t);
        return NULL;
    }

    compute_ha1(t);

    /* Step 2: Authenticated Allocate */
    init_hdr(pkt, TURN_ALLOCATE_REQ, tx);
    off = append_attr(pkt, 20, ATTR_REQUESTED_TRANSPORT, tr, 4);
    uint8_t lt[4]; wr32(lt, 600);
    off = append_attr(pkt, off, ATTR_LIFETIME, lt, 4);
    off = append_attr(pkt, off, ATTR_USERNAME, t->username, (uint16_t)strlen(t->username));
    off = append_attr(pkt, off, ATTR_REALM, t->realm, (uint16_t)strlen(t->realm));
    off = append_attr(pkt, off, ATTR_NONCE, t->nonce, (uint16_t)strlen(t->nonce));
    off = append_integrity(pkt, off, t->ha1);
    sendto(t->sock_fd, pkt, off, 0, (struct sockaddr *)&t->server_addr, sizeof(t->server_addr));

    rn = wait_resp(t, tx, rx, sizeof(rx), 1800);
    struct in_addr rip;
    uint16_t rport = 0;
    if (rn < 20 || rd16(rx) != TURN_ALLOCATE_RESP ||
        parse_xor_addr(rx, (size_t)rn, ATTR_XOR_RELAYED_ADDR, &rip, &rport) != 0) {
        __android_log_print(ANDROID_LOG_WARN, "TailRtcTURN", "Allocate auth failed rn=%d type=0x%04x",
                            rn, rn >= 2 ? rd16(rx) : 0);
        tailrtc_turn_destroy(t);
        return NULL;
    }

    inet_ntop(AF_INET, &rip, t->relay_ip, sizeof(t->relay_ip));
    t->relay_port = rport;
    t->last_refresh_ms = turn_now_ms();
    __android_log_print(ANDROID_LOG_INFO, "TailRtcTURN", "Allocated relay %s:%u via %s:%u",
                        t->relay_ip, (unsigned)t->relay_port, host, (unsigned)port);
    return t;
}

int tailrtc_turn_create_permission(tailrtc_turn_t *t, const char *peer_ip)
{
    if (!t || !peer_ip || !peer_ip[0]) return -1;
    struct in_addr ip4;
    if (inet_pton(AF_INET, peer_ip, &ip4) != 1) return -1;
    uint8_t pkt[512], tx[12];
    init_hdr(pkt, TURN_CREATE_PERM_REQ, tx);
    size_t off = append_xor_addr(pkt, 20, ATTR_XOR_PEER_ADDR, &ip4, 0);
    off = append_attr(pkt, off, ATTR_USERNAME, t->username, (uint16_t)strlen(t->username));
    off = append_attr(pkt, off, ATTR_REALM, t->realm, (uint16_t)strlen(t->realm));
    off = append_attr(pkt, off, ATTR_NONCE, t->nonce, (uint16_t)strlen(t->nonce));
    off = append_integrity(pkt, off, t->ha1);
    return (sendto(t->sock_fd, pkt, off, 0, (struct sockaddr *)&t->server_addr, sizeof(t->server_addr)) > 0) ? 0 : -1;
}

int tailrtc_turn_refresh(tailrtc_turn_t *t)
{
    if (!t) return -1;
    uint8_t pkt[512], tx[12];
    init_hdr(pkt, TURN_REFRESH_REQ, tx);
    uint8_t lt[4]; wr32(lt, 600);
    size_t off = append_attr(pkt, 20, ATTR_LIFETIME, lt, 4);
    off = append_attr(pkt, off, ATTR_USERNAME, t->username, (uint16_t)strlen(t->username));
    off = append_attr(pkt, off, ATTR_REALM, t->realm, (uint16_t)strlen(t->realm));
    off = append_attr(pkt, off, ATTR_NONCE, t->nonce, (uint16_t)strlen(t->nonce));
    off = append_integrity(pkt, off, t->ha1);
    t->last_refresh_ms = turn_now_ms();
    return (sendto(t->sock_fd, pkt, off, 0, (struct sockaddr *)&t->server_addr, sizeof(t->server_addr)) > 0) ? 0 : -1;
}

int tailrtc_turn_send(tailrtc_turn_t *t, const struct sockaddr *peer_addr, const uint8_t *data, size_t len)
{
    if (!t || !peer_addr || !data || len == 0 || len > 1600) return -1;
    struct in_addr ip4;
    uint16_t port = 0;
    if (peer_addr->sa_family == AF_INET) {
        const struct sockaddr_in *s4 = (const struct sockaddr_in *)peer_addr;
        ip4 = s4->sin_addr;
        port = ntohs(s4->sin_port);
    } else if (peer_addr->sa_family == AF_INET6) {
        const struct sockaddr_in6 *s6 = (const struct sockaddr_in6 *)peer_addr;
        const uint8_t *b = s6->sin6_addr.s6_addr;
        if (b[10] != 0xFF || b[11] != 0xFF) return -1;
        memcpy(&ip4, b + 12, 4);
        port = ntohs(s6->sin6_port);
    } else {
        return -1;
    }

    uint8_t pkt[1800], tx[12];
    init_hdr(pkt, TURN_SEND_IND, tx);
    size_t off = append_xor_addr(pkt, 20, ATTR_XOR_PEER_ADDR, &ip4, port);
    off = append_attr(pkt, off, ATTR_DATA, data, (uint16_t)len);
    wr16(pkt + 2, (uint16_t)(off - 20));
    ssize_t sn = sendto(t->sock_fd, pkt, off, 0, (struct sockaddr *)&t->server_addr, sizeof(t->server_addr));
    return (sn < 0) ? -1 : (int)len;
}

int tailrtc_turn_recv(tailrtc_turn_t *t, uint8_t *out_data, size_t out_cap,
                      struct sockaddr_storage *out_peer, socklen_t *out_peer_len)
{
    if (!t || !out_data || out_cap == 0) return -1;
    uint8_t rx[2048];
    struct sockaddr_storage from;
    socklen_t fl = sizeof(from);
    ssize_t n = recvfrom(t->sock_fd, rx, sizeof(rx), 0, (struct sockaddr *)&from, &fl);
    if (n <= 0) return (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) ? 0 : -1;
    if (n < 20 || rd32(rx + 4) != STUN_MAGIC_COOKIE || rd16(rx) != TURN_DATA_IND) return 0;

    size_t end = 20u + rd16(rx + 2);
    if (end > (size_t)n) end = (size_t)n;
    struct in_addr ip4;
    uint16_t port = 0;
    int got_peer = 0;
    const uint8_t *pay = NULL;
    size_t pay_len = 0;
    for (size_t off = 20; off + 4 <= end; ) {
        uint16_t at = rd16(rx + off);
        uint16_t al = rd16(rx + off + 2);
        off += 4;
        if (off + al > end) break;
        if (at == ATTR_XOR_PEER_ADDR && al >= 8 && rx[off + 1] == 0x01) {
            port = rd16(rx + off + 2) ^ (uint16_t)(STUN_MAGIC_COOKIE >> 16);
            ip4.s_addr = htonl(rd32(rx + off + 4) ^ STUN_MAGIC_COOKIE);
            got_peer = 1;
        } else if (at == ATTR_DATA) {
            pay = rx + off;
            pay_len = al;
        }
        off += (al + 3u) & ~3u;
    }
    if (!got_peer || !pay || pay_len == 0 || pay_len > out_cap) return 0;
    memcpy(out_data, pay, pay_len);
    if (out_peer && out_peer_len) {
        memset(out_peer, 0, sizeof(*out_peer));
        struct sockaddr_in *s4 = (struct sockaddr_in *)out_peer;
        s4->sin_family = AF_INET;
        s4->sin_addr = ip4;
        s4->sin_port = htons(port);
        *out_peer_len = sizeof(*s4);
    }
    return (int)pay_len;
}

int tailrtc_turn_fd(const tailrtc_turn_t *t) { return t ? t->sock_fd : -1; }
const char *tailrtc_turn_relay_ip(const tailrtc_turn_t *t) { return t ? t->relay_ip : ""; }
uint16_t tailrtc_turn_relay_port(const tailrtc_turn_t *t) { return t ? t->relay_port : 0; }
uint64_t tailrtc_turn_last_refresh_ms(const tailrtc_turn_t *t) { return t ? t->last_refresh_ms : 0; }

void tailrtc_turn_destroy(tailrtc_turn_t *t)
{
    if (!t) return;
    if (t->sock_fd >= 0) close(t->sock_fd);
    free(t);
}

int tailrtc_sdp_append_relay_candidate(char *sdp, size_t sdp_cap,
                                       const char *relay_ip, uint16_t relay_port,
                                       const char *raddr, uint16_t rport)
{
    if (!sdp || !relay_ip || !relay_ip[0] || relay_port == 0) return -1;
    char line[192];
    int l = snprintf(line, sizeof(line),
                     "a=candidate:12 1 udp 16777215 %s %u typ relay raddr %s rport %u generation 0\r\n",
                     relay_ip, (unsigned)relay_port,
                     (raddr && raddr[0]) ? raddr : "0.0.0.0", (unsigned)rport);
    if (l <= 0) return -1;

    char *pos = sdp;
    int added = 0;
    while ((pos = strstr(pos, "a=candidate:")) != NULL) {
        char *eol = strstr(pos, "\r\n");
        if (!eol) break;
        /* Advance to the end of this consecutive candidate block */
        while (eol && strncmp(eol + 2, "a=candidate:", 12) == 0) {
            eol = strstr(eol + 2, "\r\n");
        }
        if (!eol) break;
        size_t slen = strlen(sdp);
        if (slen + (size_t)l + 1 >= sdp_cap) break;
        size_t off = (size_t)(eol + 2 - sdp);
        memmove(sdp + off + (size_t)l, sdp + off, slen - off + 1);
        memcpy(sdp + off, line, (size_t)l);
        pos = sdp + off + (size_t)l;
        added++;
    }
    return added > 0 ? 0 : -1;
}
