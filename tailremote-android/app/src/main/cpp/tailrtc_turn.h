#ifndef TAILRTC_TURN_H
#define TAILRTC_TURN_H

#include <stddef.h>
#include <stdint.h>
#include <sys/socket.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct tailrtc_turn_s tailrtc_turn_t;

tailrtc_turn_t *tailrtc_turn_allocate(const char *host,
                                      uint16_t port,
                                      const char *username,
                                      const char *password);

int tailrtc_turn_create_permission(tailrtc_turn_t *t, const char *peer_ip);
int tailrtc_turn_refresh(tailrtc_turn_t *t);

int tailrtc_turn_send(tailrtc_turn_t *t,
                      const struct sockaddr *peer_addr,
                      const uint8_t *data,
                      size_t len);

/* Returns >0 payload bytes, 0 if no data / control packet consumed, -1 on error. */
int tailrtc_turn_recv(tailrtc_turn_t *t,
                      uint8_t *out_data,
                      size_t out_cap,
                      struct sockaddr_storage *out_peer,
                      socklen_t *out_peer_len);

int tailrtc_turn_fd(const tailrtc_turn_t *t);
const char *tailrtc_turn_relay_ip(const tailrtc_turn_t *t);
uint16_t tailrtc_turn_relay_port(const tailrtc_turn_t *t);
uint64_t tailrtc_turn_last_refresh_ms(const tailrtc_turn_t *t);
void tailrtc_turn_destroy(tailrtc_turn_t *t);

/* Append a=candidate typ relay line to every m= section's candidate block in an SDP. */
int tailrtc_sdp_append_relay_candidate(char *sdp,
                                       size_t sdp_cap,
                                       const char *relay_ip,
                                       uint16_t relay_port,
                                       const char *raddr,
                                       uint16_t rport);

#ifdef __cplusplus
}
#endif

#endif /* TAILRTC_TURN_H */
