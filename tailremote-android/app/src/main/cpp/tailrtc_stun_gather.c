#include "tailrtc_android.h"

#include <arpa/inet.h>
#include <errno.h>
#include <netdb.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#if defined(__ANDROID__)
#include <android/log.h>
#else
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_WARN 5
#define __android_log_print(prio, tag, fmt, ...) ((void)(prio), fprintf(stderr, "[%s] " fmt "\n", tag, ##__VA_ARGS__))
#endif

#define STUN_MAGIC_COOKIE 0x2112A442u
#define STUN_BINDING_REQUEST 0x0001u
#define STUN_BINDING_RESPONSE 0x0101u
#define STUN_ATTR_MAPPED_ADDR 0x0001u
#define STUN_ATTR_XOR_MAPPED_ADDR 0x0020u

static uint64_t stun_now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

static int parse_stun_response(const uint8_t *buf, size_t len, const uint8_t tx_id[12],
                               char *out_ip, size_t out_ip_cap, uint16_t *out_port)
{
    if (len < 20) return -1;
    uint16_t msg_type = (uint16_t)(((uint16_t)buf[0] << 8) | buf[1]);
    uint16_t msg_len = (uint16_t)(((uint16_t)buf[2] << 8) | buf[3]);
    uint32_t cookie = ((uint32_t)buf[4] << 24) | ((uint32_t)buf[5] << 16) |
                      ((uint32_t)buf[6] << 8) | buf[7];
    if (msg_type != STUN_BINDING_RESPONSE || cookie != STUN_MAGIC_COOKIE) return -1;
    if (memcmp(buf + 8, tx_id, 12) != 0) return -1;
    size_t end = 20u + msg_len;
    if (end > len) end = len;

    size_t off = 20u;
    int found = 0;
    while (off + 4u <= end) {
        uint16_t atype = (uint16_t)(((uint16_t)buf[off] << 8) | buf[off + 1]);
        uint16_t alen = (uint16_t)(((uint16_t)buf[off + 2] << 8) | buf[off + 3]);
        off += 4u;
        if (off + alen > end) break;
        if ((atype == STUN_ATTR_XOR_MAPPED_ADDR || atype == STUN_ATTR_MAPPED_ADDR) && alen >= 8u) {
            uint8_t family = buf[off + 1];
            if (family == 0x01u) {
                uint16_t port = (uint16_t)(((uint16_t)buf[off + 2] << 8) | buf[off + 3]);
                uint8_t ip[4] = { buf[off + 4], buf[off + 5], buf[off + 6], buf[off + 7] };
                if (atype == STUN_ATTR_XOR_MAPPED_ADDR) {
                    port ^= (uint16_t)(STUN_MAGIC_COOKIE >> 16);
                    ip[0] ^= 0x21u;
                    ip[1] ^= 0x12u;
                    ip[2] ^= 0xA4u;
                    ip[3] ^= 0x42u;
                }
                if (port > 0 && snprintf(out_ip, out_ip_cap, "%u.%u.%u.%u",
                                         ip[0], ip[1], ip[2], ip[3]) > 0) {
                    *out_port = port;
                    found = 1;
                    if (atype == STUN_ATTR_XOR_MAPPED_ADDR) return 0;
                }
            }
        }
        off += (alen + 3u) & ~3u;
    }
    return found ? 0 : -1;
}

static int query_one_stun(int sock_fd, const char *host, const char *port_str,
                          char *out_ip, size_t out_ip_cap, uint16_t *out_port)
{
    struct addrinfo hints;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_DGRAM;
    struct addrinfo *res = NULL;
    if (getaddrinfo(host, port_str, &hints, &res) != 0 || !res) {
        __android_log_print(ANDROID_LOG_WARN, "TailRtcSTUN", "DNS failed for %s:%s", host, port_str);
        return -1;
    }

    struct sockaddr_storage local_sa;
    socklen_t local_len = sizeof(local_sa);
    int is_v6_sock = (getsockname(sock_fd, (struct sockaddr *)&local_sa, &local_len) == 0 &&
                      local_sa.ss_family == AF_INET6);

    struct sockaddr_storage dest_ss;
    socklen_t dest_len = 0;
    if (is_v6_sock && res->ai_family == AF_INET) {
        const struct sockaddr_in *s4 = (const struct sockaddr_in *)res->ai_addr;
        struct sockaddr_in6 *s6 = (struct sockaddr_in6 *)&dest_ss;
        memset(s6, 0, sizeof(*s6));
        s6->sin6_family = AF_INET6;
        s6->sin6_port = s4->sin_port;
        s6->sin6_addr.s6_addr[10] = 0xFF;
        s6->sin6_addr.s6_addr[11] = 0xFF;
        memcpy(&s6->sin6_addr.s6_addr[12], &s4->sin_addr, 4);
        dest_len = sizeof(*s6);
    } else {
        memcpy(&dest_ss, res->ai_addr, res->ai_addrlen);
        dest_len = (socklen_t)res->ai_addrlen;
    }

    uint8_t req[20];
    memset(req, 0, sizeof(req));
    req[0] = (uint8_t)(STUN_BINDING_REQUEST >> 8);
    req[1] = (uint8_t)(STUN_BINDING_REQUEST & 0xFFu);
    req[4] = 0x21u; req[5] = 0x12u; req[6] = 0xA4u; req[7] = 0x42u;
    tailrtc_random_bytes(req + 8, 12);

    uint64_t start = stun_now_ms();
    uint64_t last_send = 0;
    uint8_t rx[512];
    int rc = -1;
    int last_errno = 0;

    while (stun_now_ms() - start < 550ULL) {
        uint64_t now = stun_now_ms();
        if (last_send == 0 || now - last_send >= 180ULL) {
            ssize_t sn = sendto(sock_fd, req, sizeof(req), 0, (const struct sockaddr *)&dest_ss, dest_len);
            if (sn < 0) last_errno = errno;
            last_send = now;
        }
        struct pollfd pfd = { sock_fd, POLLIN, 0 };
        if (poll(&pfd, 1, 60) > 0 && (pfd.revents & POLLIN)) {
            struct sockaddr_storage from;
            socklen_t flen = sizeof(from);
            ssize_t n = recvfrom(sock_fd, rx, sizeof(rx), 0, (struct sockaddr *)&from, &flen);
            if (n >= 20 && parse_stun_response(rx, (size_t)n, req + 8, out_ip, out_ip_cap, out_port) == 0) {
                rc = 0;
                break;
            }
        }
    }

    if (rc != 0) {
        __android_log_print(ANDROID_LOG_WARN, "TailRtcSTUN", "STUN %s:%s failed (v6=%d errno=%d)",
                            host, port_str, is_v6_sock, last_errno);
    }
    freeaddrinfo(res);
    return rc;
}

int tailrtc_stun_gather_srflx(int sock_fd,
                              char *out_ip,
                              size_t out_ip_cap,
                              uint16_t *out_port)
{
    if (sock_fd < 0 || !out_ip || out_ip_cap < 16 || !out_port) return -1;
    out_ip[0] = '\0';
    *out_port = 0;
    if (query_one_stun(sock_fd, "stun.cloudflare.com", "3478", out_ip, out_ip_cap, out_port) == 0) {
        return 0;
    }
    return query_one_stun(sock_fd, "stun.l.google.com", "19302", out_ip, out_ip_cap, out_port);
}
