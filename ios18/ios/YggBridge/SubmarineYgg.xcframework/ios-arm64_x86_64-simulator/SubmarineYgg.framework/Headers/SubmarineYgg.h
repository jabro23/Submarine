#ifndef SUBMARINE_YGG_H
#define SUBMARINE_YGG_H
#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>

// Fixed-size seed, gate and peer key buffers are 32 bytes; call tag is 16 bytes.
uint16_t submarine_ygg_start(const uint8_t *seed, uint16_t incoming, const char *bootstrap,
                             const uint8_t *gate, const char *warm_routes, uint8_t *public_key_out);
// A null envelope announces a large incoming frame (length > 0) or an interrupted transfer (length == 0).
typedef void (*SubmarineYggReceive)(uint64_t request, const uint8_t *peer, const uint8_t *envelope, size_t length);
bool submarine_ygg_start_transport(const uint8_t *seed, const uint8_t *signing, size_t signing_length,
                                    const char *bootstrap, const uint8_t *gate, const char *warm_routes,
                                    const char *contacts, SubmarineYggReceive callback, uint8_t *public_key_out);
void submarine_ygg_set_contacts(const char *contacts);
void submarine_ygg_set_idle(const char *peer, uint8_t closed, uint8_t open);
bool submarine_ygg_peer_active(const uint8_t *peer);
bool submarine_ygg_peer_outbound_ready(const uint8_t *peer);
void submarine_ygg_set_typing(const uint8_t *peer, bool active);
bool submarine_ygg_peer_typing(const uint8_t *peer);
bool submarine_ygg_peer_quality(const uint8_t *peer, uint64_t *rtt, uint64_t *age);
bool submarine_ygg_peer_target(const uint8_t *peer, uint8_t *target);
bool submarine_ygg_connect_peer(const uint8_t *target, const uint8_t *peer);
void submarine_ygg_ack(uint64_t request, const char *ack);
bool submarine_ygg_send_message(const uint8_t *target, const uint8_t *peer, const uint8_t *envelope, size_t length, const char *event);
int64_t submarine_ygg_probe_peer(const uint8_t *seed, const char *peer);
bool submarine_ygg_connected(void);
uint16_t submarine_ygg_open_media(const uint8_t *call, const uint8_t *peer, const char *host, uint16_t port);
bool submarine_ygg_media_active(const uint8_t *call);
void submarine_ygg_close_media(const uint8_t *call);
void submarine_ygg_stop(void);
#endif
