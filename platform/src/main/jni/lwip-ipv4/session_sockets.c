// SPDX-License-Identifier: GPL-3.0-only
#include "session_sockets.h"
#include "ipv4_tunnel.h"

#include <limits.h>
#include <string.h>

#include "lwip/netif.h"
#include "lwip/pbuf.h"
#include "lwip/priv/tcp_priv.h"
#include "lwip/tcp.h"
#include "lwip/udp.h"

#define OH_SOCKET_LIMIT 32
#define OH_ACCEPT_LIMIT 8
#define OH_DATAGRAM_LIMIT 12
#define OH_UDP_MAX (OPENHC_LWIP_MTU - 28)

enum kind { TCP_STREAM, TCP_LISTENER, UDP_SOCKET };
enum tcp_status { TCP_NEW, TCP_DIALING, TCP_ALIVE, TCP_HALF_CLOSED, TCP_FAILED };
struct slot {
    int id;
    enum kind kind;
    enum tcp_status status;
    struct tcp_pcb *tcp;
    struct udp_pcb *udp;
    struct pbuf *received;
    uint32_t peer;
    unsigned backlog;
    unsigned count;
    unsigned first;
    int accepts[OH_ACCEPT_LIMIT];
    struct pbuf *datagrams[OH_DATAGRAM_LIMIT];
};

static struct slot sockets[OH_SOCKET_LIMIT];
static int last_id;

static struct slot *lookup(int id) {
    if (id <= 0) return NULL;
    for (unsigned i = 0; i < OH_SOCKET_LIMIT; ++i) if (sockets[i].id == id) return &sockets[i];
    return NULL;
}

static struct slot *reserve(enum kind kind) {
    for (unsigned i = 0; i < OH_SOCKET_LIMIT; ++i) {
        struct slot *s = &sockets[i];
        if (s->id) continue;
        do { last_id = last_id == INT_MAX ? 1 : last_id + 1; } while (lookup(last_id));
        memset(s, 0, sizeof(*s));
        s->id = last_id;
        s->kind = kind;
        return s;
    }
    return NULL;
}

static ip_addr_t address(uint32_t number) {
    ip_addr_t ip;
    ip_addr_set_ip4_u32_val(ip, lwip_htonl(number));
    return ip;
}

static int bind_allowed(const struct netif *iface, uint32_t local) {
    return !local || local == lwip_ntohl(ip4_addr_get_u32(netif_ip4_addr(iface)));
}

static void tcp_error(void *arg, err_t error) {
    (void)error;
    struct slot *s = arg;
    s->tcp = NULL;  // lwIP has already freed the PCB.
    s->status = TCP_FAILED;
}

static err_t tcp_receive(void *arg, struct tcp_pcb *pcb, struct pbuf *p, err_t error) {
    (void)pcb;
    struct slot *s = arg;
    if (error != ERR_OK) return error;
    if (!p) {
        s->status = TCP_HALF_CLOSED;
        return ERR_OK;
    }
    unsigned held = s->received ? s->received->tot_len : 0;
    if (held + p->tot_len > TCP_WND) return ERR_MEM; // lwIP retains refused data and tries again.
    if (s->received) pbuf_cat(s->received, p); else s->received = p;
    return ERR_OK;
}

static err_t tcp_connected(void *arg, struct tcp_pcb *pcb, err_t error) {
    (void)pcb;
    struct slot *s = arg;
    if (error == ERR_OK) s->status = TCP_ALIVE;
    return error;
}

static void watch_stream(struct slot *s, struct tcp_pcb *pcb) {
    s->tcp = pcb;
    /* 协议层一帧一次 write、一问一答：关掉 Nagle，免得多帧连发时后一帧被压到下一个 ACK（最多 40 ms）。
     * 拨出去的连接和接受到的连接都走这里。 */
    tcp_nagle_disable(pcb);
    tcp_arg(pcb, s);
    tcp_err(pcb, tcp_error);
    tcp_recv(pcb, tcp_receive);
}

static err_t on_accept(void *arg, struct tcp_pcb *pcb, err_t error) {
    struct slot *listener = arg;
    if (!pcb || error != ERR_OK) return error;
    struct slot *s = listener->count < listener->backlog ? reserve(TCP_STREAM) : NULL;
    if (!s) {
        tcp_abort(pcb);
        return ERR_ABRT;
    }
    s->status = TCP_ALIVE;
    s->peer = lwip_ntohl(ip_addr_get_ip4_u32(&pcb->remote_ip));
    watch_stream(s, pcb);
    tcp_backlog_delayed(pcb);
    listener->accepts[(listener->first + listener->count++) % OH_ACCEPT_LIMIT] = s->id;
    return ERR_OK;
}

static void on_datagram(void *arg, struct udp_pcb *pcb, struct pbuf *p, const ip_addr_t *host, u16_t port) {
    (void)pcb; (void)host; (void)port;
    struct slot *s = arg;
    if (p->tot_len > OH_UDP_MAX || s->count == OH_DATAGRAM_LIMIT) {
        pbuf_free(p);
    } else {
        s->datagrams[(s->first + s->count++) % OH_DATAGRAM_LIMIT] = p;
    }
}

int oh_tcp_open(uint64_t token) {
    struct netif *iface = oh_lwip_interface(token);
    if (!iface) return OH_IO_ERROR;
    struct slot *s = reserve(TCP_STREAM);
    if (!s) return OH_IO_ERROR;
    struct tcp_pcb *pcb = tcp_new_ip_type(IPADDR_TYPE_V4);
    if (!pcb) { s->id = 0; return OH_IO_ERROR; }
    tcp_bind_netif(pcb, iface);
    watch_stream(s, pcb);
    return s->id;
}

int oh_tcp_listen(uint64_t token, uint32_t local, unsigned port, unsigned backlog) {
    struct netif *iface = oh_lwip_interface(token);
    if (!iface || !bind_allowed(iface, local) || port > UINT16_MAX || backlog < 1) return OH_IO_ERROR;
    struct slot *s = reserve(TCP_LISTENER);
    if (!s) return OH_IO_ERROR;
    s->backlog = backlog > OH_ACCEPT_LIMIT ? OH_ACCEPT_LIMIT : backlog;
    struct tcp_pcb *pcb = tcp_new_ip_type(IPADDR_TYPE_V4);
    if (!pcb) { s->id = 0; return OH_IO_ERROR; }
    tcp_bind_netif(pcb, iface);
    ip_addr_t ip = address(local);
    if (tcp_bind(pcb, &ip, (u16_t)port) == ERR_OK) {
        struct tcp_pcb *listener = tcp_listen_with_backlog_and_err(pcb, (u8_t)s->backlog, NULL);
        if (listener) {
            s->tcp = listener;
            tcp_arg(listener, s);
            tcp_accept(listener, on_accept);
            return s->id;
        }
    }
    tcp_abort(pcb);
    s->id = 0;
    return OH_IO_ERROR;
}

int oh_tcp_connect(uint64_t token, int handle, uint32_t target, unsigned port) {
    if (!oh_lwip_peer_allowed(token, target) || port < 1 || port > UINT16_MAX) return OH_IO_ERROR;
    struct slot *s = lookup(handle);
    if (!s || s->kind != TCP_STREAM || !s->tcp || s->status != TCP_NEW) return OH_IO_ERROR;
    ip_addr_t ip = address(target);
    s->status = TCP_DIALING;
    s->peer = target;
    if (tcp_connect(s->tcp, &ip, (u16_t)port, tcp_connected) == ERR_OK) return 1;
    s->status = TCP_FAILED;
    return OH_IO_ERROR;
}

int oh_tcp_status(uint64_t token, int handle) {
    struct slot *s = oh_lwip_interface(token) ? lookup(handle) : NULL;
    if (!s || s->kind != TCP_STREAM || s->status == TCP_FAILED) return OH_IO_ERROR;
    return s->status == TCP_ALIVE || s->status == TCP_HALF_CLOSED ? 1 : OH_WAIT;
}

int oh_tcp_accept(uint64_t token, int handle) {
    struct slot *s = oh_lwip_interface(token) ? lookup(handle) : NULL;
    if (!s || s->kind != TCP_LISTENER) return OH_IO_ERROR;
    if (!s->count) return OH_WAIT;
    int accepted = s->accepts[s->first];
    s->first = (s->first + 1) % OH_ACCEPT_LIMIT;
    s->count--;
    struct slot *stream = lookup(accepted);
    if (!stream) return OH_IO_ERROR;
    if (stream->tcp) tcp_backlog_accepted(stream->tcp);
    return accepted;
}

int oh_udp_open(uint64_t token, uint32_t local, unsigned port, uint32_t peer, unsigned peer_port) {
    struct netif *iface = oh_lwip_interface(token);
    if (!iface || !bind_allowed(iface, local) || port > UINT16_MAX || peer_port > UINT16_MAX ||
        (peer ? (!peer_port || !oh_lwip_peer_allowed(token, peer)) : peer_port != 0)) return OH_IO_ERROR;
    struct slot *s = reserve(UDP_SOCKET);
    if (!s) return OH_IO_ERROR;
    struct udp_pcb *pcb = udp_new_ip_type(IPADDR_TYPE_V4);
    if (!pcb) { s->id = 0; return OH_IO_ERROR; }
    udp_bind_netif(pcb, iface);
    ip_addr_t ip = address(local);
    ip_addr_t target = address(peer);
    if (udp_bind(pcb, &ip, (u16_t)port) != ERR_OK || (peer && udp_connect(pcb, &target, (u16_t)peer_port) != ERR_OK)) {
        udp_remove(pcb);
        s->id = 0;
        return OH_IO_ERROR;
    }
    s->udp = pcb;
    s->peer = peer;
    udp_recv(pcb, on_datagram, s);
    return s->id;
}

int oh_socket_port(uint64_t token, int handle) {
    struct slot *s = oh_lwip_interface(token) ? lookup(handle) : NULL;
    if (!s) return OH_IO_ERROR;
    if (s->udp) return s->udp->local_port;
    return s->tcp ? s->tcp->local_port : OH_IO_ERROR;
}

uint32_t oh_socket_peer(uint64_t token, int handle) {
    struct slot *s = oh_lwip_interface(token) ? lookup(handle) : NULL;
    return s ? s->peer : 0;
}

int oh_socket_read(uint64_t token, int handle, uint8_t *out, size_t capacity, int datagram) {
    struct slot *s = oh_lwip_interface(token) ? lookup(handle) : NULL;
    if (!s || (s->kind == UDP_SOCKET) != !!datagram || !out || !capacity || capacity > OH_SOCKET_IO_CHUNK) return OH_IO_ERROR;
    if (s->kind == TCP_STREAM) {
        if (!s->received) return s->status == TCP_HALF_CLOSED ? OH_EOF : s->status == TCP_FAILED ? OH_IO_ERROR : OH_WAIT;
        u16_t n = pbuf_copy_partial(s->received, out, (u16_t)capacity, 0);
        s->received = pbuf_free_header(s->received, n);
        if (s->tcp) tcp_recved(s->tcp, n);
        return n;
    }
    if (s->kind != UDP_SOCKET) return OH_IO_ERROR;
    if (!s->count) return OH_WAIT;
    struct pbuf *p = s->datagrams[s->first];
    s->first = (s->first + 1) % OH_DATAGRAM_LIMIT;
    s->count--;
    u16_t n = pbuf_copy_partial(p, out, (u16_t)capacity, 0);
    pbuf_free(p);
    return n + 1;
}

int oh_socket_write(uint64_t token, int handle, const uint8_t *in, size_t length, int datagram) {
    struct slot *s = oh_lwip_interface(token) ? lookup(handle) : NULL;
    if (!s || (s->kind == UDP_SOCKET) != !!datagram || !in || length > OH_SOCKET_IO_CHUNK) return OH_IO_ERROR;
    if (s->kind == TCP_STREAM) {
        if (!s->tcp || (s->status != TCP_ALIVE && s->status != TCP_HALF_CLOSED)) return OH_IO_ERROR;
        u16_t available = tcp_sndbuf(s->tcp);
        u16_t size = length < available ? (u16_t)length : available;
        if (!size) return OH_WAIT;
        err_t error = tcp_write(s->tcp, in, size, TCP_WRITE_FLAG_COPY);
        if (error == ERR_MEM) return OH_WAIT;
        if (error != ERR_OK) return OH_IO_ERROR;
        // Already queued even if the USB output queue is currently full; lwIP will retry.
        tcp_output(s->tcp);
        return size;
    }
    if (s->kind != UDP_SOCKET || !s->peer || length > OH_UDP_MAX) return OH_IO_ERROR;
    struct pbuf *p = pbuf_alloc(PBUF_TRANSPORT, (u16_t)length, PBUF_RAM);
    if (!p) return OH_IO_ERROR;
    err_t error = pbuf_take(p, in, (u16_t)length);
    if (error == ERR_OK) error = udp_send(s->udp, p);
    pbuf_free(p);
    return error == ERR_OK ? (int)length : OH_IO_ERROR;
}

static void release_slot(struct slot *s, int abortive) {
    if (!s || !s->id) return;
    if (s->kind == TCP_LISTENER) {
        while (s->count) {
            int child = s->accepts[s->first];
            s->first = (s->first + 1) % OH_ACCEPT_LIMIT;
            s->count--;
            release_slot(lookup(child), 1);
        }
        tcp_accept(s->tcp, NULL);
        tcp_arg(s->tcp, NULL);
        tcp_close(s->tcp); // LISTEN pcb cannot fail to close; never pass it to tcp_abort.
    } else if (s->kind == TCP_STREAM) {
        if (s->received) pbuf_free(s->received);
        if (s->tcp) {
            tcp_arg(s->tcp, NULL);
            tcp_recv(s->tcp, NULL);
            tcp_err(s->tcp, NULL);
            if (abortive || tcp_close(s->tcp) != ERR_OK) tcp_abort(s->tcp);
        }
    } else {
        udp_remove(s->udp);
        for (unsigned i = 0; i < s->count; ++i) pbuf_free(s->datagrams[(s->first + i) % OH_DATAGRAM_LIMIT]);
    }
    memset(s, 0, sizeof(*s));
}

void oh_socket_close(uint64_t token, int handle) {
    if (oh_lwip_interface(token)) release_slot(lookup(handle), 0);
}

void oh_socket_shutdown_all(void) {
    for (unsigned i = 0; i < OH_SOCKET_LIMIT; ++i) release_slot(&sockets[i], 1);
    // This stack is private to one wired session. Graceful closes can leave FIN/TIME_WAIT pcbs;
    // remove those too before reusing the same IPv4 address on the next plug-in.
    while (tcp_active_pcbs) tcp_abandon(tcp_active_pcbs, 0);
    while (tcp_tw_pcbs) tcp_abandon(tcp_tw_pcbs, 0);
}
