#include "tailrtc_android.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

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
                                size_t out_cap)
{
    if (!local_ufrag || !local_pwd || !local_fingerprint || !out_buf || out_cap < 512) {
        return -1;
    }
    const char *raw_ips = (local_ip && local_ip[0]) ? local_ip : "0.0.0.0";
    char ip_copy[512];
    snprintf(ip_copy, sizeof(ip_copy), "%s", raw_ips);
    const char *primary_ip = "0.0.0.0";
    char cand_lines[1024];
    size_t cpos = 0;
    cand_lines[0] = '\0';
    int cand_id = 1;
    int emitted_srflx = 0;

    char *saveptr = NULL;
    char *tok = strtok_r(ip_copy, ",", &saveptr);
    while (tok && cand_id <= 8) {
        while (*tok == ' ') tok++;
        if (*tok) {
            if (cand_id == 1) primary_ip = tok;
            uint32_t prio = 2122260223u - (uint32_t)((cand_id - 1) * 100);
            int m = snprintf(cand_lines + cpos, sizeof(cand_lines) - cpos,
                             "a=candidate:%d 1 udp %u %s %u typ host generation 0\r\n",
                             cand_id, prio, tok, (unsigned)local_port);
            if (m > 0 && (size_t)m < sizeof(cand_lines) - cpos) cpos += (size_t)m;
            if (!emitted_srflx && srflx_ip && srflx_ip[0] && srflx_port > 0 && strcmp(srflx_ip, tok) != 0) {
                emitted_srflx = 1;
            }
            cand_id++;
        }
        tok = strtok_r(NULL, ",", &saveptr);
    }
    if (cpos == 0) {
        snprintf(cand_lines, sizeof(cand_lines),
                 "a=candidate:1 1 udp 2122260223 0.0.0.0 %u typ host generation 0\r\n",
                 (unsigned)local_port);
    }
    if (srflx_ip && srflx_ip[0] && srflx_port > 0 && strcmp(srflx_ip, primary_ip) != 0) {
        int m = snprintf(cand_lines + cpos, sizeof(cand_lines) - cpos,
                         "a=candidate:%d 1 udp 1686052607 %s %u typ srflx raddr %s rport %u generation 0\r\n",
                         cand_id++, srflx_ip, (unsigned)srflx_port, primary_ip, (unsigned)local_port);
        if (m > 0 && (size_t)m < sizeof(cand_lines) - cpos) cpos += (size_t)m;
    }
    if (global_ipv6 && global_ipv6[0]) {
        int m = snprintf(cand_lines + cpos, sizeof(cand_lines) - cpos,
                         "a=candidate:%d 1 udp 2122194687 %s %u typ host generation 0\r\n",
                         cand_id++, global_ipv6, (unsigned)local_port);
        if (m > 0 && (size_t)m < sizeof(cand_lines) - cpos) cpos += (size_t)m;
    }

    const char *fmt_list = prefer_h265 ? "96 98" : "98 96";
    int n = snprintf(
        out_buf, out_cap,
        "v=0\r\n"
        "o=- 4611731400430051336 2 IN IP4 127.0.0.1\r\n"
        "s=-\r\n"
        "t=0 0\r\n"
        "a=group:BUNDLE 0 1\r\n"
        "a=msid-semantic: WMS\r\n"
        "m=video %u UDP/TLS/RTP/SAVPF %s\r\n"
        "c=IN IP4 %s\r\n"
        "a=rtcp:9 IN IP4 0.0.0.0\r\n"
        "a=ice-ufrag:%s\r\n"
        "a=ice-pwd:%s\r\n"
        "a=ice-options:trickle\r\n"
        "a=fingerprint:sha-256 %s\r\n"
        "a=setup:actpass\r\n"
        "a=mid:0\r\n"
        "a=recvonly\r\n"
        "a=rtcp-mux\r\n"
        "a=rtcp-rsize\r\n"
        "a=rtpmap:96 H265/90000\r\n"
        "a=rtcp-fb:96 nack\r\n"
        "a=rtcp-fb:96 nack pli\r\n"
        "a=rtcp-fb:96 ccm fir\r\n"
        "a=fmtp:96 profile-id=1\r\n"
        "a=rtpmap:98 H264/90000\r\n"
        "a=rtcp-fb:98 nack\r\n"
        "a=rtcp-fb:98 nack pli\r\n"
        "a=rtcp-fb:98 ccm fir\r\n"
        "a=fmtp:98 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f\r\n"
        "%s"
        "m=application %u UDP/DTLS/SCTP webrtc-datachannel\r\n"
        "c=IN IP4 %s\r\n"
        "a=ice-ufrag:%s\r\n"
        "a=ice-pwd:%s\r\n"
        "a=fingerprint:sha-256 %s\r\n"
        "a=setup:actpass\r\n"
        "a=mid:1\r\n"
        "a=sctp-port:5000\r\n"
        "a=max-message-size:262144\r\n"
        "%s",
        (unsigned)local_port, fmt_list, primary_ip,
        local_ufrag, local_pwd, local_fingerprint,
        cand_lines,
        (unsigned)local_port, primary_ip,
        local_ufrag, local_pwd, local_fingerprint,
        cand_lines
    );
    return (n > 0 && (size_t)n < out_cap) ? 0 : -2;
}

static void trim_crlf(char *line)
{
    size_t len = strlen(line);
    while (len > 0 && (line[len - 1] == '\r' || line[len - 1] == '\n' || line[len - 1] == ' ')) {
        line[--len] = '\0';
    }
}

int tailrtc_android_parse_answer(const char *sdp, tailrtc_android_answer_t *out)
{
    if (!sdp || !out) return -1;
    memset(out, 0, sizeof(*out));
    out->remote_is_server = 1; /* default: answerer passive */

    int in_video = 0;
    const char *p = sdp;
    char line[512];
    while (*p) {
        size_t i = 0;
        while (*p && *p != '\n' && i + 1 < sizeof(line)) {
            line[i++] = *p++;
        }
        line[i] = '\0';
        if (*p == '\n') p++;
        trim_crlf(line);

        if (strncmp(line, "m=", 2) == 0) {
            in_video = (strncmp(line, "m=video ", 8) == 0);
            if (in_video) {
                /* Extract first payload type token */
                const char *sp = line;
                int fields = 0;
                while (*sp && fields < 3) {
                    if (*sp == ' ') fields++;
                    sp++;
                }
                if (fields == 3 && *sp) {
                    int pt = atoi(sp);
                    if (pt >= 0 && pt <= 127) out->video_pt = (uint8_t)pt;
                }
            }
            continue;
        }
        if (strncmp(line, "a=ice-ufrag:", 12) == 0 && !out->remote_ufrag[0]) {
            snprintf(out->remote_ufrag, sizeof(out->remote_ufrag), "%s", line + 12);
        } else if (strncmp(line, "a=ice-pwd:", 10) == 0 && !out->remote_pwd[0]) {
            snprintf(out->remote_pwd, sizeof(out->remote_pwd), "%s", line + 10);
        } else if (strncmp(line, "a=fingerprint:sha-256 ", 22) == 0 && !out->remote_fingerprint[0]) {
            snprintf(out->remote_fingerprint, sizeof(out->remote_fingerprint), "%s", line + 22);
        } else if (strncmp(line, "a=setup:active", 14) == 0) {
            out->remote_is_server = 0;
        } else if (strncmp(line, "a=setup:passive", 15) == 0) {
            out->remote_is_server = 1;
        } else if (in_video && strncmp(line, "a=rtpmap:", 9) == 0) {
            int pt = 0;
            char codec[32] = {0};
            if (sscanf(line + 9, "%d %31[^/]", &pt, codec) == 2 && pt == out->video_pt) {
                if (strcasecmp(codec, "H265") == 0 || strcasecmp(codec, "HEVC") == 0) {
                    out->video_codec = TAILRTC_CODEC_H265;
                } else {
                    out->video_codec = TAILRTC_CODEC_H264;
                }
            }
        } else if (in_video && strncmp(line, "a=ssrc:", 7) == 0 && out->remote_video_ssrc == 0) {
            unsigned long ssrc = 0;
            if (sscanf(line + 7, "%lu", &ssrc) == 1) {
                out->remote_video_ssrc = (uint32_t)ssrc;
            }
        } else if (strncmp(line, "a=candidate:", 12) == 0 && out->candidate_count < TAILRTC_MAX_CANDIDATES) {
            char foundation[64], proto[16], ip[64], typ[16];
            int comp = 0;
            unsigned long prio = 0;
            int port = 0;
            if (sscanf(line + 12, "%63s %d %15s %lu %63s %d typ %15s",
                       foundation, &comp, proto, &prio, ip, &port, typ) >= 6) {
                if (comp == 1 && strcasecmp(proto, "udp") == 0 && port > 0 && port <= 65535) {
                    snprintf(out->candidates[out->candidate_count].ip,
                             sizeof(out->candidates[0].ip), "%s", ip);
                    out->candidates[out->candidate_count].port = (uint16_t)port;
                    out->candidate_count++;
                }
            }
        }
    }

    if (!out->remote_ufrag[0] || !out->remote_pwd[0] || !out->remote_fingerprint[0]) {
        return -2;
    }
    return 0;
}
