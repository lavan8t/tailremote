#define _GNU_SOURCE
#include "tailrtc_android.h"
#include "tailrtc_turn.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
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

#define RX_BATCH_SIZE 32

#define DCEP_TYPE_OPEN 0x03u
#define SCTP_PPID_DCEP 50u
#define SCTP_PPID_STRING 51u
#define SCTP_PPID_BINARY 53u

struct tailrtc_android_client_s {
    tailrtc_android_client_cfg_t cfg;
    int sock_fd;
    int is_dual_stack;
    uint16_t local_port;
    int running;
    pthread_t thread;
    int thread_started;

    char local_ufrag[17];
    char local_pwd[33];
    uint32_t local_ssrc;

    tailrtc_android_answer_t answer;
    struct sockaddr_storage remote_addr;
    socklen_t remote_addr_len;
    int has_remote;
    int remote_via_turn;
    int ice_connected;
    int dtls_started;
    int dtls_connected;
    int sctp_started;
    int dc_opened;
    int input_open_sent;
    int mouse_open_sent;

    tailrtc_turn_t *turn;
    char turn_host[128];
    uint16_t turn_port;
    char turn_user[128];
    char turn_pass[128];

    tailrtc_dtls_t *dtls;
    tailrtc_srtp_t *srtp;
    tailrtc_sctp_t *sctp;
    tailrtc_depack_t depack;
    int depack_ready;

    uint64_t last_stun_ms;
    uint64_t last_pli_ms;
    uint64_t last_rr_ms;
    uint64_t last_rx_ms;
    int is_local_path;
    uint16_t last_rtp_seq;
    int has_rtp_seq;
    atomic_int need_pli;
    tailrtc_stun_tx_t last_tx;
    int has_tx;
};

static uint64_t now_ms_mono(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

static void random_alnum(char *out, size_t n)
{
    static const char k_chars[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    uint8_t raw[64];
    size_t k = n < sizeof(raw) ? n : sizeof(raw);
    tailrtc_random_bytes(raw, k);
    for (size_t i = 0; i < k; i++) {
        out[i] = k_chars[raw[i] % (sizeof(k_chars) - 1)];
    }
    out[k] = '\0';
}

static int client_udp_send(void *ctx, const uint8_t *buf, size_t len)
{
    tailrtc_android_client_t *c = (tailrtc_android_client_t *)ctx;
    if (!c || !c->has_remote || c->sock_fd < 0) return -1;
    if (c->remote_via_turn && c->turn) {
        return tailrtc_turn_send(c->turn, (const struct sockaddr *)&c->remote_addr, buf, len);
    }
    ssize_t n = sendto(c->sock_fd, buf, len, 0,
                       (const struct sockaddr *)&c->remote_addr, c->remote_addr_len);
    return (n < 0) ? -1 : (int)n;
}

static int client_sctp_send_cb(void *ctx, const uint8_t *buf, size_t len)
{
    tailrtc_android_client_t *c = (tailrtc_android_client_t *)ctx;
    if (!c || !c->dtls || !c->dtls_connected) return -1;
    return tailrtc_dtls_write_app_data(c->dtls, buf, len);
}

static void client_on_dc_open(void *ctx, uint16_t stream_id, const char *label)
{
    tailrtc_android_client_t *c = (tailrtc_android_client_t *)ctx;
    (void)stream_id;
    if (!c) return;
    if (c->cfg.on_dc_open) {
        c->cfg.on_dc_open(c->cfg.ctx, label ? label : "input");
    }
}

static void client_on_dc_msg(void *ctx, uint16_t stream_id, uint32_t ppid,
                             const uint8_t *data, size_t len)
{
    tailrtc_android_client_t *c = (tailrtc_android_client_t *)ctx;
    (void)stream_id;
    if (!c || !c->cfg.on_dc_message) return;
    int is_binary = (ppid == SCTP_PPID_BINARY || ppid == 57u);
    c->cfg.on_dc_message(c->cfg.ctx, data, len, is_binary);
}

static void send_dcep_open(tailrtc_android_client_t *c,
                           uint16_t stream_id,
                           uint8_t channel_type,
                           uint32_t reliability_param,
                           const char *label,
                           uint64_t now_ms)
{
    size_t l_len = strlen(label);
    uint8_t buf[64];
    if (12u + l_len > sizeof(buf)) return;
    memset(buf, 0, 12u + l_len);
    buf[0] = DCEP_TYPE_OPEN;
    buf[1] = channel_type;
    /* priority = 256 */
    buf[2] = 0x01; buf[3] = 0x00;
    buf[4] = (uint8_t)((reliability_param >> 24) & 0xFFu);
    buf[5] = (uint8_t)((reliability_param >> 16) & 0xFFu);
    buf[6] = (uint8_t)((reliability_param >> 8) & 0xFFu);
    buf[7] = (uint8_t)(reliability_param & 0xFFu);
    buf[8] = (uint8_t)((l_len >> 8) & 0xFFu);
    buf[9] = (uint8_t)(l_len & 0xFFu);
    /* protocol length = 0 */
    memcpy(buf + 12u, label, l_len);
    (void)tailrtc_sctp_send_message(c->sctp, stream_id, SCTP_PPID_DCEP, buf, 12u + l_len, now_ms);
}

static void send_rtcp_pli(tailrtc_android_client_t *c)
{
    if (!c->srtp || !c->has_remote || c->answer.remote_video_ssrc == 0) return;
    uint8_t pkt[12 + 32];
    /* RFC 4585 PLI: V=2, PT=206 (PSFB), FMT=1, len=2 */
    pkt[0] = 0x81u;
    pkt[1] = 206u;
    pkt[2] = 0x00u;
    pkt[3] = 0x02u;
    tailrtc_wr_be32(pkt + 4, c->local_ssrc);
    tailrtc_wr_be32(pkt + 8, c->answer.remote_video_ssrc);
    int len = 12;
    if (tailrtc_srtp_protect_rtcp(c->srtp, pkt, &len, (int)sizeof(pkt)) == 0) {
        (void)client_udp_send(c, pkt, (size_t)len);
    }
}

static void send_stun_checks(tailrtc_android_client_t *c, uint64_t now_ms)
{
    uint8_t buf[256];
    uint8_t tx_id[12];
    tailrtc_random_bytes(tx_id, sizeof(tx_id));
    uint64_t tie = 0x1122334455667788ULL;
    int n = tailrtc_stun_build_binding_request(
        c->answer.remote_ufrag, c->local_ufrag, c->answer.remote_pwd,
        tie, tx_id, buf, sizeof(buf)
    );
    if (n <= 0) return;
    for (size_t i = 0; i < c->answer.candidate_count; i++) {
        struct sockaddr_storage ss;
        memset(&ss, 0, sizeof(ss));
        socklen_t slen = 0;
        const char *cip = c->answer.candidates[i].ip;
        uint16_t cport = c->answer.candidates[i].port;
        struct in_addr a4;
        struct in6_addr a6;
        if (inet_pton(AF_INET, cip, &a4) == 1) {
            if (c->is_dual_stack) {
                struct sockaddr_in6 *s6 = (struct sockaddr_in6 *)&ss;
                s6->sin6_family = AF_INET6;
                s6->sin6_port = htons(cport);
                s6->sin6_addr.s6_addr[10] = 0xFF;
                s6->sin6_addr.s6_addr[11] = 0xFF;
                memcpy(&s6->sin6_addr.s6_addr[12], &a4, 4);
                slen = sizeof(*s6);
            } else {
                struct sockaddr_in *s4 = (struct sockaddr_in *)&ss;
                s4->sin_family = AF_INET;
                s4->sin_port = htons(cport);
                s4->sin_addr = a4;
                slen = sizeof(*s4);
            }
        } else if (c->is_dual_stack && inet_pton(AF_INET6, cip, &a6) == 1) {
            struct sockaddr_in6 *s6 = (struct sockaddr_in6 *)&ss;
            s6->sin6_family = AF_INET6;
            s6->sin6_port = htons(cport);
            s6->sin6_addr = a6;
            slen = sizeof(*s6);
        }
        if (slen > 0) {
            (void)sendto(c->sock_fd, buf, (size_t)n, 0, (const struct sockaddr *)&ss, slen);
            if (c->turn && inet_pton(AF_INET, cip, &a4) == 1) {
                struct sockaddr_in p4;
                memset(&p4, 0, sizeof(p4));
                p4.sin_family = AF_INET;
                p4.sin_port = htons(cport);
                p4.sin_addr = a4;
                (void)tailrtc_turn_send(c->turn, (const struct sockaddr *)&p4, buf, (size_t)n);
            }
            memcpy(c->last_tx.id, tx_id, 12);
            c->last_tx.dest = ss;
            c->last_tx.sent_us = now_ms * 1000ULL;
            c->has_tx = 1;
        }
    }
    c->last_stun_ms = now_ms;
}

static int is_private_ipv4_bytes(const uint8_t ip[4])
{
    if (ip[0] == 10 || ip[0] == 127) return 1;
    if (ip[0] == 192 && ip[1] == 168) return 1;
    if (ip[0] == 172 && ip[1] >= 16 && ip[1] <= 31) return 1;
    if (ip[0] == 169 && ip[1] == 254) return 1;
    if (ip[0] == 100 && ip[1] >= 64 && ip[1] <= 127) return 1; /* Tailscale CGNAT */
    return 0;
}

static int sockaddr_is_local_path(const struct sockaddr_storage *ss)
{
    if (ss->ss_family == AF_INET) {
        const struct sockaddr_in *s4 = (const struct sockaddr_in *)ss;
        return is_private_ipv4_bytes((const uint8_t *)&s4->sin_addr);
    }
    if (ss->ss_family == AF_INET6) {
        const struct sockaddr_in6 *s6 = (const struct sockaddr_in6 *)ss;
        const uint8_t *b = s6->sin6_addr.s6_addr;
        int is_v4mapped = (b[0] == 0 && b[1] == 0 && b[2] == 0 && b[3] == 0 &&
                           b[4] == 0 && b[5] == 0 && b[6] == 0 && b[7] == 0 &&
                           b[8] == 0 && b[9] == 0 && b[10] == 0xFF && b[11] == 0xFF);
        if (is_v4mapped) return is_private_ipv4_bytes(b + 12);
        if (b[0] == 0xFE && (b[1] & 0xC0) == 0x80) return 1; /* link-local */
        if ((b[0] & 0xFE) == 0xFC) return 1; /* ULA */
    }
    return 0;
}

static void handle_srtp_keys(tailrtc_android_client_t *c, const tailrtc_srtp_keys_t *keys)
{
    if (!keys || keys->local_key_len == 0 || c->srtp) return;
    c->srtp = tailrtc_srtp_create(keys);
    c->dtls_connected = 1;
    __android_log_print(ANDROID_LOG_INFO, "TailRtcClient", "DTLS+SRTP connected");
    if (c->cfg.on_connected) {
        c->cfg.on_connected(c->cfg.ctx);
    }
    if (!c->sctp_started && c->sctp) {
        c->sctp_started = 1;
        tailrtc_sctp_start(c->sctp, now_ms_mono());
    }
    atomic_store(&c->need_pli, 1);
}

static void handle_client_rx_packet(tailrtc_android_client_t *c,
                                    uint8_t *rx,
                                    size_t n,
                                    struct sockaddr_storage *from,
                                    socklen_t from_len,
                                    int via_turn,
                                    uint8_t app_buf[2048])
{
    if (n == 0) return;
    c->last_rx_ms = now_ms_mono();

    tailrtc_pkt_kind_t kind = tailrtc_demux_packet(rx, n);
    if (kind == TAILRTC_PKT_STUN) {
        uint8_t resp[256];
        int is_req = 0, use_cand = 0, is_resp = 0, tx_idx = -1, err = 0;
        int rlen = tailrtc_stun_handle_packet(
            rx, n, (const struct sockaddr *)from,
            c->local_ufrag, c->local_pwd,
            c->answer.remote_ufrag, c->answer.remote_pwd,
            c->has_tx ? &c->last_tx : NULL, c->has_tx ? 1u : 0u,
            resp, sizeof(resp),
            &is_req, &use_cand, &is_resp, &tx_idx, &err
        );
        if (is_req && rlen > 0) {
            if (via_turn && c->turn) {
                (void)tailrtc_turn_send(c->turn, (const struct sockaddr *)from, resp, (size_t)rlen);
            } else {
                (void)sendto(c->sock_fd, resp, (size_t)rlen, 0,
                             (const struct sockaddr *)from, from_len);
            }
        }
        if (is_resp || is_req) {
            int incoming_local = !via_turn && sockaddr_is_local_path(from);
            int should_switch = !c->has_remote ||
                (!c->dtls_connected && is_req && use_cand) ||
                (!c->dtls_connected && !c->is_local_path && incoming_local);
            if (should_switch) {
                c->remote_addr = *from;
                c->remote_addr_len = from_len;
                c->has_remote = 1;
                c->remote_via_turn = via_turn;
                c->is_local_path = incoming_local;
            }
            if (!c->ice_connected) {
                __android_log_print(ANDROID_LOG_INFO, "TailRtcClient",
                                    "ICE connected (local=%d turn=%d is_req=%d is_resp=%d)",
                                    c->is_local_path, c->remote_via_turn, is_req, is_resp);
            }
            c->ice_connected = 1;
        }
    } else if (kind == TAILRTC_PKT_DTLS && c->dtls) {
        if (!c->dtls_connected) {
            c->remote_addr = *from;
            c->remote_addr_len = from_len;
            c->has_remote = 1;
            c->remote_via_turn = via_turn;
            c->is_local_path = !via_turn && sockaddr_is_local_path(from);
        }
        tailrtc_srtp_keys_t keys;
        memset(&keys, 0, sizeof(keys));
        int rc = tailrtc_dtls_feed_packet(c->dtls, rx, n, &keys);
        if (rc > 0) handle_srtp_keys(c, &keys);
        else if (rc < 0) {
            __android_log_print(ANDROID_LOG_WARN, "TailRtcClient", "DTLS feed error rc=%d", rc);
        }
        int alen;
        while ((alen = tailrtc_dtls_read_app_data(c->dtls, app_buf, 2048)) > 0) {
            if (c->sctp) {
                (void)tailrtc_sctp_feed_packet(c->sctp, app_buf, (size_t)alen, now_ms_mono());
            }
        }
    } else if (kind == TAILRTC_PKT_RTP && c->srtp && c->depack_ready) {
        int len_io = (int)n;
        if (tailrtc_srtp_unprotect_rtp(c->srtp, rx, &len_io) == 0 && len_io > 12) {
            uint16_t seq = (uint16_t)(((uint16_t)rx[2] << 8) | rx[3]);
            if (c->has_rtp_seq) {
                uint16_t diff = (uint16_t)(seq - c->last_rtp_seq);
                if (diff > 1u && diff < 32768u) {
                    atomic_store(&c->need_pli, 1);
                }
            }
            c->has_rtp_seq = 1;
            c->last_rtp_seq = seq;
            tailrtc_depack_rtp(&c->depack, rx, (size_t)len_io,
                               c->cfg.on_video_frame, c->cfg.ctx);
        }
    } else if (kind == TAILRTC_PKT_RTCP && c->srtp) {
        int len_io = (int)n;
        (void)tailrtc_srtp_unprotect_rtcp(c->srtp, rx, &len_io);
    }
}

static void *client_io_thread(void *arg)
{
    tailrtc_android_client_t *c = (tailrtc_android_client_t *)arg;
    setpriority(PRIO_PROCESS, 0, -10);

    uint8_t rx_bufs[RX_BATCH_SIZE][2048];
    struct sockaddr_storage rx_addrs[RX_BATCH_SIZE];
    struct iovec rx_iovs[RX_BATCH_SIZE];
    struct mmsghdr rx_msgs[RX_BATCH_SIZE];
    uint8_t app_buf[2048];

    uint64_t start_ms = now_ms_mono();
    while (atomic_load((_Atomic int *)&c->running)) {
        uint64_t now = now_ms_mono();

        /* Fail fast instead of spinning forever on blocked CGNAT / dead cellular links */
        if (!c->dtls_connected && now - start_ms >= 12000ULL) {
            __android_log_print(ANDROID_LOG_WARN, "TailRtcClient",
                                "Connect timeout ice=%d dtls_started=%d has_remote=%d cands=%zu",
                                c->ice_connected, c->dtls_started, c->has_remote,
                                c->answer.candidate_count);
            break;
        }

        if (!c->ice_connected && now - c->last_stun_ms >= 100ULL) {
            send_stun_checks(c, now);
        }
        if (c->ice_connected && !c->dtls_started && c->dtls) {
            c->dtls_started = 1;
            int is_server = c->answer.remote_is_server ? 0 : 1;
            tailrtc_dtls_start(c->dtls, is_server, c->answer.remote_fingerprint, client_udp_send, c);
        }
        if (c->dtls_started && !c->dtls_connected && c->dtls) {
            tailrtc_srtp_keys_t keys;
            memset(&keys, 0, sizeof(keys));
            int rc = tailrtc_dtls_tick(c->dtls, &keys);
            if (rc > 0) handle_srtp_keys(c, &keys);
            else if (rc < 0) {
                __android_log_print(ANDROID_LOG_WARN, "TailRtcClient", "DTLS tick error rc=%d", rc);
                break;
            }
        }
        if (c->sctp_started && c->sctp) {
            tailrtc_sctp_tick(c->sctp, now);
            if (tailrtc_sctp_is_established(c->sctp) && !c->input_open_sent) {
                c->input_open_sent = 1;
                /* Reliable ordered DataChannel "input" (stream 0) */
                send_dcep_open(c, 0, 0x00u, 0u, "input", now);
                /* Partial reliable unordered DataChannel "mouse" (stream 2, maxRetransmits=0) */
                c->mouse_open_sent = 1;
                send_dcep_open(c, 2, 0x81u, 0u, "mouse", now);
                if (!c->dc_opened) {
                    c->dc_opened = 1;
                    if (c->cfg.on_dc_open) c->cfg.on_dc_open(c->cfg.ctx, "input");
                }
            }
        }
        if (c->dtls_connected && now - c->last_pli_ms >= 150ULL && atomic_exchange(&c->need_pli, 0)) {
            send_rtcp_pli(c);
            c->last_pli_ms = now;
        } else if (c->dtls_connected && now - c->last_rr_ms >= 2000ULL) {
            c->last_rr_ms = now;
            if (!c->depack.has_ts) send_rtcp_pli(c);
        }

        if (c->turn && now - tailrtc_turn_last_refresh_ms(c->turn) >= 120000ULL) {
            (void)tailrtc_turn_refresh(c->turn);
        }

        int tfd = c->turn ? tailrtc_turn_fd(c->turn) : -1;
        struct pollfd pfds[2];
        int nfds = 1;
        pfds[0].fd = c->sock_fd;
        pfds[0].events = POLLIN;
        pfds[0].revents = 0;
        if (tfd >= 0) {
            pfds[1].fd = tfd;
            pfds[1].events = POLLIN;
            pfds[1].revents = 0;
            nfds = 2;
        }
        int wait_ms = c->dtls_connected ? 10 : 5;
        int pr = poll(pfds, (nfds_t)nfds, wait_ms);
        if (pr <= 0) continue;

        if (nfds == 2 && (pfds[1].revents & POLLIN)) {
            uint8_t trx[2048];
            for (int k = 0; k < 16; k++) {
                struct sockaddr_storage tfrom;
                socklen_t tlen = 0;
                int tn = tailrtc_turn_recv(c->turn, trx, sizeof(trx), &tfrom, &tlen);
                if (tn <= 0) break;
                handle_client_rx_packet(c, trx, (size_t)tn, &tfrom, tlen, 1, app_buf);
            }
        }
        if (!(pfds[0].revents & POLLIN)) continue;

        for (int round = 0; round < 4; round++) {
            for (int i = 0; i < RX_BATCH_SIZE; i++) {
                rx_iovs[i].iov_base = rx_bufs[i];
                rx_iovs[i].iov_len = sizeof(rx_bufs[i]);
                memset(&rx_msgs[i], 0, sizeof(rx_msgs[i]));
                rx_msgs[i].msg_hdr.msg_name = &rx_addrs[i];
                rx_msgs[i].msg_hdr.msg_namelen = sizeof(rx_addrs[i]);
                rx_msgs[i].msg_hdr.msg_iov = &rx_iovs[i];
                rx_msgs[i].msg_hdr.msg_iovlen = 1;
            }
            int got = recvmmsg(c->sock_fd, rx_msgs, RX_BATCH_SIZE, MSG_DONTWAIT, NULL);
            if (got <= 0) break;

            for (int i = 0; i < got; i++) {
                handle_client_rx_packet(c, rx_bufs[i], rx_msgs[i].msg_len,
                                        &rx_addrs[i], rx_msgs[i].msg_hdr.msg_namelen, 0, app_buf);
            }
            if (got < RX_BATCH_SIZE) break;
        }
    }

    if (c->cfg.on_disconnected) {
        c->cfg.on_disconnected(c->cfg.ctx);
    }
    return NULL;
}

tailrtc_android_client_t *tailrtc_client_create(const tailrtc_android_client_cfg_t *cfg)
{
    if (!cfg) return NULL;
    tailrtc_srtp_global_init();
    tailrtc_android_client_t *c = (tailrtc_android_client_t *)calloc(1, sizeof(*c));
    if (!c) return NULL;
    c->cfg = *cfg;
    c->sock_fd = socket(AF_INET6, SOCK_DGRAM, 0);
    if (c->sock_fd >= 0) {
        int v6only = 0;
        setsockopt(c->sock_fd, IPPROTO_IPV6, IPV6_V6ONLY, &v6only, sizeof(v6only));
        struct sockaddr_in6 b6;
        memset(&b6, 0, sizeof(b6));
        b6.sin6_family = AF_INET6;
        b6.sin6_addr = in6addr_any;
        b6.sin6_port = 0;
        if (bind(c->sock_fd, (struct sockaddr *)&b6, sizeof(b6)) == 0) {
            socklen_t alen = sizeof(b6);
            getsockname(c->sock_fd, (struct sockaddr *)&b6, &alen);
            c->local_port = ntohs(b6.sin6_port);
            c->is_dual_stack = 1;
        } else {
            close(c->sock_fd);
            c->sock_fd = -1;
        }
    }
    if (c->sock_fd < 0) {
        c->sock_fd = socket(AF_INET, SOCK_DGRAM, 0);
        if (c->sock_fd < 0) {
            free(c);
            return NULL;
        }
        struct sockaddr_in bind_addr;
        memset(&bind_addr, 0, sizeof(bind_addr));
        bind_addr.sin_family = AF_INET;
        bind_addr.sin_addr.s_addr = INADDR_ANY;
        bind_addr.sin_port = 0;
        if (bind(c->sock_fd, (struct sockaddr *)&bind_addr, sizeof(bind_addr)) != 0) {
            close(c->sock_fd);
            free(c);
            return NULL;
        }
        socklen_t alen = sizeof(bind_addr);
        getsockname(c->sock_fd, (struct sockaddr *)&bind_addr, &alen);
        c->local_port = ntohs(bind_addr.sin_port);
    }

    int flags = fcntl(c->sock_fd, F_GETFL, 0);
    fcntl(c->sock_fd, F_SETFL, flags | O_NONBLOCK);

    int rcvbuf = 2 * 1024 * 1024;
    int sndbuf = 1 * 1024 * 1024;
    int tos = 0xB8; /* DSCP EF (46) — WMM AC_VO/AC_VI priority on Wi-Fi */
    int prio = 6;   /* TC_PRIO_INTERACTIVE */
    setsockopt(c->sock_fd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));
    setsockopt(c->sock_fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    setsockopt(c->sock_fd, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));
    setsockopt(c->sock_fd, SOL_SOCKET, SO_PRIORITY, &prio, sizeof(prio));

    random_alnum(c->local_ufrag, 8);
    random_alnum(c->local_pwd, 24);
    tailrtc_random_bytes((uint8_t *)&c->local_ssrc, sizeof(c->local_ssrc));
    atomic_init(&c->need_pli, 0);

    c->dtls = tailrtc_dtls_create();
    if (!c->dtls) {
        close(c->sock_fd);
        free(c);
        return NULL;
    }

    tailrtc_sctp_config_t scfg;
    memset(&scfg, 0, sizeof(scfg));
    scfg.local_port = 5000;
    scfg.remote_port = 5000;
    scfg.is_client = 1;
    scfg.cb_ctx = c;
    scfg.send_cb = client_sctp_send_cb;
    scfg.on_dc_open = client_on_dc_open;
    scfg.on_dc_message = client_on_dc_msg;
    c->sctp = tailrtc_sctp_create(&scfg);
    return c;
}

void tailrtc_client_destroy(tailrtc_android_client_t *c)
{
    if (!c) return;
    atomic_store((_Atomic int *)&c->running, 0);
    if (c->thread_started) {
        pthread_join(c->thread, NULL);
        c->thread_started = 0;
    }
    if (c->dtls) {
        tailrtc_dtls_send_close_notify(c->dtls);
        tailrtc_dtls_destroy(c->dtls);
    }
    if (c->sctp) tailrtc_sctp_destroy(c->sctp);
    if (c->srtp) tailrtc_srtp_destroy(c->srtp);
    if (c->depack_ready) tailrtc_depack_free(&c->depack);
    if (c->turn) {
        tailrtc_turn_destroy(c->turn);
        c->turn = NULL;
    }
    if (c->sock_fd >= 0) close(c->sock_fd);
    free(c);
}

int tailrtc_client_create_offer_ex(tailrtc_android_client_t *c,
                                   const char *local_ip,
                                   const char *global_ipv6,
                                   char *offer_buf,
                                   size_t offer_cap)
{
    if (!c || !c->dtls) return -1;
    char srflx_ip[64];
    uint16_t srflx_port = 0;
    const char *pub_ip = NULL;
    if (tailrtc_stun_gather_srflx(c->sock_fd, srflx_ip, sizeof(srflx_ip), &srflx_port) == 0) {
        pub_ip = srflx_ip;
        __android_log_print(ANDROID_LOG_INFO, "TailRtcClient", "Viewer srflx=%s:%u (local port=%u v6=%d)",
                            srflx_ip, (unsigned)srflx_port, (unsigned)c->local_port, c->is_dual_stack);
    } else {
        __android_log_print(ANDROID_LOG_WARN, "TailRtcClient", "Viewer srflx failed (local port=%u v6=%d)",
                            (unsigned)c->local_port, c->is_dual_stack);
    }
    int rc = tailrtc_android_build_offer(
        c->local_ufrag,
        c->local_pwd,
        tailrtc_dtls_fingerprint(c->dtls),
        local_ip,
        global_ipv6,
        c->local_port,
        pub_ip,
        srflx_port,
        c->cfg.prefer_h265,
        offer_buf,
        offer_cap
    );
    if (rc == 0 && c->turn_host[0] && c->turn_port > 0 && c->turn_user[0] && c->turn_pass[0]) {
        if (c->turn) { tailrtc_turn_destroy(c->turn); c->turn = NULL; }
        c->turn = tailrtc_turn_allocate(c->turn_host, c->turn_port, c->turn_user, c->turn_pass);
        if (c->turn) {
            (void)tailrtc_sdp_append_relay_candidate(
                offer_buf, offer_cap,
                tailrtc_turn_relay_ip(c->turn), tailrtc_turn_relay_port(c->turn),
                pub_ip ? pub_ip : "0.0.0.0", c->local_port
            );
        }
    }
    return rc;
}

int tailrtc_client_create_offer(tailrtc_android_client_t *c,
                                const char *local_ip,
                                char *offer_buf,
                                size_t offer_cap)
{
    return tailrtc_client_create_offer_ex(c, local_ip, NULL, offer_buf, offer_cap);
}

int tailrtc_client_set_answer(tailrtc_android_client_t *c, const char *answer_sdp)
{
    if (!c || !answer_sdp) return -1;
    int rc = tailrtc_android_parse_answer(answer_sdp, &c->answer);
    if (rc != 0) {
        __android_log_print(ANDROID_LOG_WARN, "TailRtcClient", "parse_answer failed rc=%d", rc);
        return rc;
    }
    __android_log_print(ANDROID_LOG_INFO, "TailRtcClient",
                        "Answer parsed: cands=%zu codec=%d pt=%u server=%d",
                        c->answer.candidate_count, (int)c->answer.video_codec,
                        (unsigned)c->answer.video_pt, c->answer.remote_is_server);
    for (size_t i = 0; i < c->answer.candidate_count; i++) {
        __android_log_print(ANDROID_LOG_INFO, "TailRtcClient", "  cand[%zu] %s:%u",
                            i, c->answer.candidates[i].ip, (unsigned)c->answer.candidates[i].port);
        if (c->turn) {
            (void)tailrtc_turn_create_permission(c->turn, c->answer.candidates[i].ip);
        }
    }

    if (c->depack_ready) tailrtc_depack_free(&c->depack);
    if (tailrtc_depack_init(&c->depack, c->answer.video_codec) != 0) return -3;
    c->depack_ready = 1;

    atomic_store((_Atomic int *)&c->running, 1);
    if (pthread_create(&c->thread, NULL, client_io_thread, c) != 0) {
        atomic_store((_Atomic int *)&c->running, 0);
        return -4;
    }
    c->thread_started = 1;
    return 0;
}

int tailrtc_client_send_binary(tailrtc_android_client_t *c, const uint8_t *data, size_t len, int unordered)
{
    (void)unordered;
    if (!c || !c->sctp || !c->dc_opened) return -1;
    return tailrtc_sctp_enqueue_binary(c->sctp, data, len);
}

int tailrtc_client_send_text(tailrtc_android_client_t *c, const char *utf8, size_t len)
{
    if (!c || !c->sctp || !c->dc_opened) return -1;
    return tailrtc_sctp_enqueue_text(c->sctp, utf8, len);
}

int tailrtc_client_request_keyframe(tailrtc_android_client_t *c)
{
    if (!c) return -1;
    atomic_store(&c->need_pli, 1);
    return 0;
}

int tailrtc_client_is_local_path(const tailrtc_android_client_t *c)
{
    return c ? c->is_local_path : 0;
}

uint64_t tailrtc_client_last_rx_age_ms(const tailrtc_android_client_t *c)
{
    if (!c || c->last_rx_ms == 0) return 0;
    uint64_t now = now_ms_mono();
    return (now > c->last_rx_ms) ? (now - c->last_rx_ms) : 0;
}

int tailrtc_client_set_turn(tailrtc_android_client_t *c,
                            const char *host,
                            uint16_t port,
                            const char *username,
                            const char *password)
{
    if (!c) return -1;
    if (!host || !host[0] || port == 0 || !username || !username[0] || !password || !password[0]) {
        c->turn_host[0] = '\0';
        c->turn_port = 0;
        c->turn_user[0] = '\0';
        c->turn_pass[0] = '\0';
        return 0;
    }
    snprintf(c->turn_host, sizeof(c->turn_host), "%s", host);
    c->turn_port = port;
    snprintf(c->turn_user, sizeof(c->turn_user), "%s", username);
    snprintf(c->turn_pass, sizeof(c->turn_pass), "%s", password);
    return 0;
}
