// SPDX-License-Identifier: GPL-3.0-only
#ifndef OPENHC_LWIP_SESSION_SOCKETS_H
#define OPENHC_LWIP_SESSION_SOCKETS_H

#include <stddef.h>
#include <stdint.h>

#define OH_EOF (-1)
#define OH_IO_ERROR (-2)
#define OH_WAIT 0
#define OH_SOCKET_IO_CHUNK 4096

/* Caller serializes every raw lwIP call. IPv4 values use network-byte numerical order
 * (e.g. 192.168.1.2 == 0xc0a80102). Handles are never raw pointers. */
int oh_tcp_open(uint64_t token);
int oh_tcp_listen(uint64_t token, uint32_t local, unsigned port, unsigned backlog);
int oh_tcp_connect(uint64_t token, int handle, uint32_t target, unsigned port);
int oh_tcp_status(uint64_t token, int handle);
int oh_tcp_accept(uint64_t token, int listener);
int oh_udp_open(uint64_t token, uint32_t local, unsigned port, uint32_t peer, unsigned peer_port);
int oh_socket_port(uint64_t token, int handle);
uint32_t oh_socket_peer(uint64_t token, int handle);
/* TCP returns bytes read; UDP returns datagram size + 1, so empty datagrams differ from OH_WAIT. */
int oh_socket_read(uint64_t token, int handle, uint8_t *out, size_t capacity, int datagram);
int oh_socket_write(uint64_t token, int handle, const uint8_t *in, size_t length, int datagram);
void oh_socket_close(uint64_t token, int handle);
void oh_socket_shutdown_all(void);

#endif
