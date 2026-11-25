// SPDX-License-Identifier: GPL-3.0-only
// Packet-only smoke test: no real socket, VPN, USB device or external host.
#include <assert.h>
#include <stdio.h>
#include <string.h>

#include "ipv4_tunnel.h"
#include "session_sockets.h"
#include "lwip/tcp.h"
#include "lwip/udp.h"

static const uint8_t car[] = {192, 168, 42, 1};
static const uint8_t phone[] = {192, 168, 42, 2};
static const uint8_t offlink[] = {192, 168, 43, 2};

static void set16(uint8_t *out, unsigned n) { out[0] = (uint8_t)(n >> 8); out[1] = (uint8_t)n; }
static unsigned get16(const uint8_t *in) { return ((unsigned)in[0] << 8) | in[1]; }

static unsigned checksum(const uint8_t *data, size_t length) {
    unsigned value = 0;
    while (length >= 2) {
        value += get16(data);
        data += 2;
        length -= 2;
    }
    if (length) value += (unsigned)*data << 8;
    while (value > 0xffff) value = (value & 0xffff) + (value >> 16);
    return ~value & 0xffff;
}

static void ip_header(uint8_t *out, unsigned length, uint8_t protocol, const uint8_t *from) {
    memset(out, 0, length);
    out[0] = 0x45;
    set16(out + 2, length);
    out[8] = 64;
    out[9] = protocol;
    memcpy(out + 12, from, 4);
    memcpy(out + 16, car, 4);
    set16(out + 10, checksum(out, 20));
}

static void echo_request(uint8_t *p, const uint8_t *from) {
    ip_header(p, 32, 1, from);
    p[20] = 8;
    memcpy(p + 28, "test", 4);
    set16(p + 22, checksum(p + 20, 12));
}

static void require_reply(const uint8_t *p, uint8_t protocol) {
    assert(p[0] == 0x45 && p[9] == protocol);
    assert(memcmp(p + 12, car, 4) == 0 && memcmp(p + 16, phone, 4) == 0);
    assert(checksum(p, 20) == 0);
}

static void udp_echo(void *arg, struct udp_pcb *pcb, struct pbuf *p, const ip_addr_t *from, u16_t port) {
    (void)arg;
    assert(udp_sendto(pcb, p, from, port) == ERR_OK);
    pbuf_free(p);
}

static void tcp_segment(uint8_t *p, uint8_t flags, unsigned seq) {
    uint8_t pseudo[32] = {0};
    ip_header(p, 40, 6, phone);
    set16(p + 20, 17001);
    set16(p + 22, 17002);
    set16(p + 26, seq);
    p[32] = 0x50;
    p[33] = flags;
    set16(p + 34, 4096);
    memcpy(pseudo, p + 12, 8);
    pseudo[9] = 6;
    set16(pseudo + 10, 20);
    memcpy(pseudo + 12, p + 20, 20);
    set16(p + 36, checksum(pseudo, sizeof(pseudo)));
}

static void set32(uint8_t *p, uint32_t n) { set16(p, n >> 16); set16(p + 2, n & 0xffff); }
static uint32_t get32(const uint8_t *p) { return ((uint32_t)get16(p) << 16) | get16(p + 2); }

static int make_tcp(uint8_t *p, unsigned to, uint32_t seq, uint32_t ack, uint8_t flags, const char *text) {
    uint8_t pseudo[128] = {0};
    size_t payload = text ? strlen(text) : 0;
    assert(payload <= sizeof(pseudo) - 32);
    ip_header(p, (unsigned)payload + 40, 6, phone);
    set16(p + 20, 17001);
    set16(p + 22, to);
    set32(p + 24, seq);
    set32(p + 28, ack);
    p[32] = 0x50;
    p[33] = flags;
    set16(p + 34, 4096);
    if (payload) memcpy(p + 40, text, payload);
    memcpy(pseudo, p + 12, 8);
    pseudo[9] = 6;
    set16(pseudo + 10, (unsigned)payload + 20);
    memcpy(pseudo + 12, p + 20, payload + 20);
    set16(p + 36, checksum(pseudo, payload + 32));
    return (int)payload + 40;
}

static int make_udp(uint8_t *p, unsigned to, const char *text) {
    size_t payload = strlen(text);
    ip_header(p, (unsigned)payload + 28, 17, phone);
    set16(p + 20, 17003);
    set16(p + 22, to);
    set16(p + 24, (unsigned)payload + 8);
    memcpy(p + 28, text, payload);
    return (int)payload + 28;
}

static void clear_outgoing(uint64_t token) {
    uint8_t frame[OPENHC_LWIP_MTU];
    while (openhc_lwip_ipv4_read(token, frame, sizeof(frame)) > 0) { }
}

static void test_session_sockets(uint64_t token) {
    uint8_t frame[OPENHC_LWIP_MTU], out[OPENHC_LWIP_MTU], data[32];
    const uint32_t local = UINT32_C(0xc0a82a01);
    const uint32_t peer = UINT32_C(0xc0a82a02);
    clear_outgoing(token);
    assert(oh_tcp_listen(token, peer, 0, 1) == OH_IO_ERROR);
    int listener = oh_tcp_listen(token, local, 0, 2);
    assert(listener > 0 && oh_tcp_accept(token, listener) == OH_WAIT);
    unsigned port = (unsigned)oh_socket_port(token, listener);
    assert(port > 0 && port <= 65535);
    uint32_t theirs = 0x10842;
    int length = make_tcp(frame, port, theirs, 0, 0x02, NULL);
    assert(openhc_lwip_ipv4_input(token, frame, (size_t)length));
    assert(oh_tcp_accept(token, listener) == OH_WAIT);  // No application accept before the final ACK.
    assert(openhc_lwip_ipv4_read(token, out, sizeof(out)) >= 40);
    require_reply(out, 6);
    assert((out[33] & 0x12) == 0x12 && get32(out + 28) == theirs + 1);
    uint32_t ours = get32(out + 24) + 1;
    length = make_tcp(frame, port, ++theirs, ours, 0x18, "hello");
    assert(openhc_lwip_ipv4_input(token, frame, (size_t)length));
    theirs += 5;
    length = make_tcp(frame, port, theirs, ours, 0x18, " car");
    assert(openhc_lwip_ipv4_input(token, frame, (size_t)length));
    theirs += 4;
    int accepted = oh_tcp_accept(token, listener);
    assert(accepted > 0 && oh_socket_peer(token, accepted) == peer);
    assert(oh_socket_read(token, accepted, data, 3, 0) == 3 && memcmp(data, "hel", 3) == 0);
    assert(oh_socket_read(token, accepted, data, sizeof(data), 0) == 6 && memcmp(data, "lo car", 6) == 0);
    assert(oh_socket_read(token, accepted, data, sizeof(data), 0) == OH_WAIT);
    assert(oh_socket_read(token, accepted, data, sizeof(data), 1) == OH_IO_ERROR);
    clear_outgoing(token);
    assert(oh_socket_write(token, accepted, (const uint8_t *)"welcome", 7, 0) == 7);
    int n = openhc_lwip_ipv4_read(token, out, sizeof(out));
    assert(n >= 47);
    require_reply(out, 6);
    unsigned header = 20 + (unsigned)(out[32] >> 4) * 4;
    assert(n == (int)header + 7 && memcmp(out + header, "welcome", 7) == 0);
    assert(get32(out + 24) == ours && get32(out + 28) == theirs);
    ours += 7;
    length = make_tcp(frame, port, theirs, ours, 0x11, NULL);
    assert(openhc_lwip_ipv4_input(token, frame, (size_t)length));
    assert(oh_socket_read(token, accepted, data, sizeof(data), 0) == OH_EOF);
    oh_socket_close(token, accepted);
    oh_socket_close(token, listener);
    assert(oh_socket_read(token, accepted, data, sizeof(data), 0) == OH_IO_ERROR);
    clear_outgoing(token);

    int client = oh_tcp_open(token);
    assert(client > 0);
    assert(oh_tcp_connect(token, client, UINT32_C(0xc0a82b02), 17001) == OH_IO_ERROR);
    assert(oh_tcp_connect(token, client, peer, 17001) > 0 && oh_tcp_status(token, client) == OH_WAIT);
    n = openhc_lwip_ipv4_read(token, out, sizeof(out));
    assert(n >= 40 && (out[33] & 0x12) == 0x02);
    require_reply(out, 6);
    port = get16(out + 20);
    ours = get32(out + 24) + 1;
    length = make_tcp(frame, port, 100, ours, 0x12, NULL);
    assert(openhc_lwip_ipv4_input(token, frame, (size_t)length));
    assert(oh_tcp_status(token, client) > 0);
    oh_socket_close(token, client);
    clear_outgoing(token);

    int udp = oh_udp_open(token, local, 0, peer, 17003);
    assert(udp > 0 && oh_socket_read(token, udp, data, sizeof(data), 1) == OH_WAIT);
    port = (unsigned)oh_socket_port(token, udp);
    length = make_udp(frame, port, "sound");
    assert(openhc_lwip_ipv4_input(token, frame, (size_t)length));
    length = make_udp(frame, port, "");
    assert(openhc_lwip_ipv4_input(token, frame, (size_t)length));
    assert(oh_socket_read(token, udp, data, sizeof(data), 1) == 6 && memcmp(data, "sound", 5) == 0);
    assert(oh_socket_read(token, udp, data, sizeof(data), 1) == 1);  // A present, empty datagram.
    assert(oh_socket_read(token, udp, data, sizeof(data), 1) == OH_WAIT);
    assert(oh_socket_write(token, udp, (const uint8_t *)"pong", 4, 1) == 4);
    assert(openhc_lwip_ipv4_read(token, out, sizeof(out)) == 32);
    require_reply(out, 17);
    assert(get16(out + 20) == port && get16(out + 22) == 17003 && memcmp(out + 28, "pong", 4) == 0);
    oh_socket_close(token, udp);
}

int main(void) {
    uint8_t frame[OPENHC_LWIP_MTU], out[OPENHC_LWIP_MTU];
    assert(openhc_lwip_ipv4_open(car, 32) == 0);
    uint64_t token = openhc_lwip_ipv4_open(car, 24);
    assert(token != 0 && openhc_lwip_ipv4_open(car, 24) == 0);
    assert(openhc_lwip_ipv4_read(token, out, sizeof(out)) == 0);

    echo_request(frame, offlink);
    assert(!openhc_lwip_ipv4_input(token, frame, 32));
    echo_request(frame, phone);
    assert(!openhc_lwip_ipv4_input(token, frame, 31));
    for (unsigned i = 0; i < OPENHC_LWIP_OUTBOUND_SLOTS + 1; ++i) {
        assert(openhc_lwip_ipv4_input(token, frame, 32));
    }
    for (unsigned i = 0; i < OPENHC_LWIP_OUTBOUND_SLOTS; ++i) {
        assert(openhc_lwip_ipv4_read(token, out, sizeof(out)) == 32);
        require_reply(out, 1);
        assert(out[20] == 0 && checksum(out + 20, 12) == 0 && memcmp(out + 28, "test", 4) == 0);
    }
    assert(openhc_lwip_ipv4_read(token, out, sizeof(out)) == 0);
    assert(openhc_lwip_ipv4_input(token, frame, 32));
    assert(openhc_lwip_ipv4_read(token, out, 20) == 0);  // Do not truncate an oversized packet.

    struct udp_pcb *udp = udp_new();
    assert(udp != NULL && udp_bind(udp, IP_ADDR_ANY, 17004) == ERR_OK);
    udp_recv(udp, udp_echo, NULL);
    ip_header(frame, 32, 17, phone);
    set16(frame + 20, 17003);
    set16(frame + 22, 17004);
    set16(frame + 24, 12);
    memcpy(frame + 28, "test", 4);
    assert(openhc_lwip_ipv4_input(token, frame, 32));
    assert(openhc_lwip_ipv4_read(token, out, sizeof(out)) == 32);
    require_reply(out, 17);
    assert(get16(out + 20) == 17004 && get16(out + 22) == 17003 && memcmp(out + 28, "test", 4) == 0);
    udp_remove(udp);

    struct tcp_pcb *tcp = tcp_new();
    assert(tcp != NULL && tcp_bind(tcp, IP_ADDR_ANY, 17002) == ERR_OK);
    tcp = tcp_listen(tcp);
    assert(tcp != NULL);
    tcp_segment(frame, 0x02, 105);
    assert(openhc_lwip_ipv4_input(token, frame, 40));
    assert(openhc_lwip_ipv4_read(token, out, sizeof(out)) >= 40);
    require_reply(out, 6);
    assert(get16(out + 20) == 17002 && get16(out + 22) == 17001);
    assert((out[33] & 0x12) == 0x12 && get16(out + 30) == 106);
    tcp_segment(frame, 0x04, 106);
    assert(openhc_lwip_ipv4_input(token, frame, 40));
    assert(tcp_close(tcp) == ERR_OK);

    test_session_sockets(token);
    int previous = oh_tcp_listen(token, UINT32_C(0xc0a82a01), 17005, 1);
    assert(previous > 0);
    openhc_lwip_ipv4_close(token);
    assert(openhc_lwip_ipv4_read(token, out, sizeof(out)) < 0);
    uint64_t next = openhc_lwip_ipv4_open(car, 24);
    assert(next != 0 && next != token && openhc_lwip_ipv4_read(next, out, sizeof(out)) == 0);
    openhc_lwip_ipv4_close(token);  // A stale session must not close the new one.
    assert(oh_tcp_accept(next, previous) == OH_IO_ERROR);
    assert(oh_tcp_listen(next, UINT32_C(0xc0a82a01), 17005, 1) > 0);
    echo_request(frame, phone);
    assert(!openhc_lwip_ipv4_input(token, frame, 32));
    assert(openhc_lwip_ipv4_input(next, frame, 32));
    assert(openhc_lwip_ipv4_read(next, out, sizeof(out)) == 32);
    openhc_lwip_ipv4_close(next);
    puts("lwIP IPv4: network isolation, ICMP, bounded queue; TCP accept/dial/read/write/EOF, UDP and reopen OK");
    return 0;
}
