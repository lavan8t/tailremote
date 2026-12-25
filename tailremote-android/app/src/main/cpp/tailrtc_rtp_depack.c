#include "tailrtc_android.h"

#include <stdlib.h>
#include <string.h>

static const uint8_t k_start_code[4] = {0x00, 0x00, 0x00, 0x01};

int tailrtc_depack_init(tailrtc_depack_t *d, tailrtc_video_codec_t codec)
{
    if (!d) return -1;
    memset(d, 0, sizeof(*d));
    d->codec = codec;
    d->cap = 512u * 1024u;
    d->buf = (uint8_t *)malloc(d->cap);
    return d->buf ? 0 : -1;
}

void tailrtc_depack_free(tailrtc_depack_t *d)
{
    if (!d) return;
    free(d->buf);
    d->buf = NULL;
    d->len = 0;
    d->cap = 0;
}

static int ensure_space(tailrtc_depack_t *d, size_t extra)
{
    if (d->len + extra <= d->cap) return 0;
    size_t next = d->cap * 2u;
    if (next < d->len + extra) next = d->len + extra + 65536u;
    if (next > 8u * 1024u * 1024u) return -1;
    uint8_t *p = (uint8_t *)realloc(d->buf, next);
    if (!p) return -1;
    d->buf = p;
    d->cap = next;
    return 0;
}

static void append_bytes(tailrtc_depack_t *d, const uint8_t *src, size_t n)
{
    if (n == 0 || ensure_space(d, n) != 0) return;
    memcpy(d->buf + d->len, src, n);
    d->len += n;
}

static void append_nal(tailrtc_depack_t *d, const uint8_t *nal, size_t n)
{
    if (n == 0 || ensure_space(d, 4u + n) != 0) return;
    memcpy(d->buf + d->len, k_start_code, 4u);
    d->len += 4u;
    memcpy(d->buf + d->len, nal, n);
    d->len += n;
}

static void mark_keyframe_h264(tailrtc_depack_t *d, uint8_t nal_hdr)
{
    uint8_t t = nal_hdr & 0x1Fu;
    if (t == 5u || t == 7u) d->is_keyframe = 1;
}

static void mark_keyframe_h265(tailrtc_depack_t *d, uint8_t nal_hdr0)
{
    uint8_t t = (nal_hdr0 >> 1) & 0x3Fu;
    if ((t >= 16u && t <= 21u) || t == 32u || t == 33u) d->is_keyframe = 1;
}

static void flush_au(tailrtc_depack_t *d,
                     uint32_t ts,
                     tailrtc_android_frame_cb_t cb,
                     void *ctx)
{
    if (d->len > 0 && cb) {
        cb(ctx, d->codec, d->buf, d->len, ts, d->is_keyframe);
    }
    d->len = 0;
    d->is_keyframe = 0;
    d->in_fu = 0;
}

static int parse_rtp_header(const uint8_t *pkt, size_t pkt_len,
                            uint32_t *out_ts, int *out_marker, size_t *out_hdr_len)
{
    if (pkt_len < 12u) return -1;
    uint8_t v = (pkt[0] >> 6) & 0x03u;
    if (v != 2u) return -1;
    uint8_t cc = pkt[0] & 0x0Fu;
    int x = (pkt[0] >> 4) & 0x01u;
    int marker = (pkt[1] >> 7) & 0x01u;
    size_t hdr = 12u + (size_t)cc * 4u;
    if (hdr > pkt_len) return -1;
    if (x) {
        if (hdr + 4u > pkt_len) return -1;
        uint16_t ext_words = (uint16_t)(((uint16_t)pkt[hdr + 2] << 8) | pkt[hdr + 3]);
        hdr += 4u + (size_t)ext_words * 4u;
        if (hdr > pkt_len) return -1;
    }
    *out_ts = ((uint32_t)pkt[4] << 24) | ((uint32_t)pkt[5] << 16) |
              ((uint32_t)pkt[6] << 8) | (uint32_t)pkt[7];
    *out_marker = marker;
    *out_hdr_len = hdr;
    return 0;
}

void tailrtc_depack_rtp(tailrtc_depack_t *d,
                        const uint8_t *pkt,
                        size_t pkt_len,
                        tailrtc_android_frame_cb_t cb,
                        void *ctx)
{
    uint32_t ts = 0;
    int marker = 0;
    size_t hdr_len = 0;
    if (!d || parse_rtp_header(pkt, pkt_len, &ts, &marker, &hdr_len) != 0) return;

    int pad = (pkt[0] >> 5) & 0x01u;
    size_t end = pkt_len;
    if (pad && end > hdr_len) {
        uint8_t pad_len = pkt[end - 1];
        if (pad_len > end - hdr_len) return;
        end -= pad_len;
    }
    if (end <= hdr_len) return;

    const uint8_t *pay = pkt + hdr_len;
    size_t pay_len = end - hdr_len;

    if (d->has_ts && ts != d->cur_ts) {
        flush_au(d, d->cur_ts, cb, ctx);
    }
    d->has_ts = 1;
    d->cur_ts = ts;

    if (d->codec == TAILRTC_CODEC_H264) {
        uint8_t nri_type = pay[0];
        uint8_t ntype = nri_type & 0x1Fu;
        if (ntype >= 1u && ntype <= 23u) {
            mark_keyframe_h264(d, nri_type);
            append_nal(d, pay, pay_len);
        } else if (ntype == 24u) { /* STAP-A */
            size_t off = 1u;
            while (off + 2u <= pay_len) {
                uint16_t nlen = (uint16_t)(((uint16_t)pay[off] << 8) | pay[off + 1u]);
                off += 2u;
                if (nlen == 0 || off + nlen > pay_len) break;
                mark_keyframe_h264(d, pay[off]);
                append_nal(d, pay + off, nlen);
                off += nlen;
            }
        } else if (ntype == 28u && pay_len >= 2u) { /* FU-A */
            uint8_t fu_hdr = pay[1];
            int s = (fu_hdr >> 7) & 1;
            int e = (fu_hdr >> 6) & 1;
            uint8_t nal_hdr = (uint8_t)((nri_type & 0xE0u) | (fu_hdr & 0x1Fu));
            if (s) {
                d->in_fu = 1;
                mark_keyframe_h264(d, nal_hdr);
                append_bytes(d, k_start_code, 4u);
                append_bytes(d, &nal_hdr, 1u);
                append_bytes(d, pay + 2u, pay_len - 2u);
            } else if (d->in_fu) {
                append_bytes(d, pay + 2u, pay_len - 2u);
            }
            if (e) d->in_fu = 0;
        }
    } else { /* H.265 / HEVC (RFC 7798) */
        if (pay_len < 2u) return;
        uint8_t ntype = (pay[0] >> 1) & 0x3Fu;
        if (ntype < 48u) {
            mark_keyframe_h265(d, pay[0]);
            append_nal(d, pay, pay_len);
        } else if (ntype == 48u) { /* AP */
            size_t off = 2u;
            while (off + 2u <= pay_len) {
                uint16_t nlen = (uint16_t)(((uint16_t)pay[off] << 8) | pay[off + 1u]);
                off += 2u;
                if (nlen == 0 || off + nlen > pay_len) break;
                mark_keyframe_h265(d, pay[off]);
                append_nal(d, pay + off, nlen);
                off += nlen;
            }
        } else if (ntype == 49u && pay_len >= 3u) { /* FU */
            uint8_t fu_hdr = pay[2];
            int s = (fu_hdr >> 7) & 1;
            int e = (fu_hdr >> 6) & 1;
            uint8_t fu_type = fu_hdr & 0x3Fu;
            uint8_t hdr0 = (uint8_t)((pay[0] & 0x81u) | (fu_type << 1));
            uint8_t hdr1 = pay[1];
            if (s) {
                d->in_fu = 1;
                mark_keyframe_h265(d, hdr0);
                append_bytes(d, k_start_code, 4u);
                append_bytes(d, &hdr0, 1u);
                append_bytes(d, &hdr1, 1u);
                append_bytes(d, pay + 3u, pay_len - 3u);
            } else if (d->in_fu) {
                append_bytes(d, pay + 3u, pay_len - 3u);
            }
            if (e) d->in_fu = 0;
        }
    }

    if (marker) {
        flush_au(d, ts, cb, ctx);
    }
}
