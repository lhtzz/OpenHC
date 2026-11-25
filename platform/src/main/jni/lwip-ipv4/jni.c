// SPDX-License-Identifier: GPL-3.0-only
#include "ipv4_tunnel.h"
#include "session_sockets.h"

#include <jni.h>

static int valid_slice(JNIEnv *env, jbyteArray bytes, jint offset, jint length) {
    return bytes && offset >= 0 && length > 0 && offset <= (*env)->GetArrayLength(env, bytes) - length;
}

JNIEXPORT jlong JNICALL
Java_io_github_gcbond_openhc_platform_net_LwipIpv4Native_nOpen(
    JNIEnv *env, jobject self, jbyteArray address, jint prefix) {
    (void)self;
    uint8_t ip[4];
    if (!address || (*env)->GetArrayLength(env, address) != 4 || prefix < 1 || prefix > 30) return 0;
    (*env)->GetByteArrayRegion(env, address, 0, 4, (jbyte *)ip);
    if ((*env)->ExceptionCheck(env)) return 0;
    return (jlong)openhc_lwip_ipv4_open(ip, (unsigned)prefix);
}

JNIEXPORT jboolean JNICALL
Java_io_github_gcbond_openhc_platform_net_LwipIpv4Native_nWrite(
    JNIEnv *env, jobject self, jlong token, jbyteArray bytes, jint offset, jint length) {
    (void)self;
    uint8_t data[OPENHC_LWIP_MTU];
    if (length > OPENHC_LWIP_MTU || !valid_slice(env, bytes, offset, length)) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, bytes, offset, length, (jbyte *)data);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    return openhc_lwip_ipv4_input((uint64_t)token, data, (size_t)length) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_io_github_gcbond_openhc_platform_net_LwipIpv4Native_nRead(
    JNIEnv *env, jobject self, jlong token, jbyteArray bytes, jint offset, jint length) {
    (void)self;
    uint8_t data[OPENHC_LWIP_MTU];
    if (!valid_slice(env, bytes, offset, length)) return -1;
    size_t capacity = length < OPENHC_LWIP_MTU ? (size_t)length : OPENHC_LWIP_MTU;
    int n = openhc_lwip_ipv4_read((uint64_t)token, data, capacity);
    if (n > 0) (*env)->SetByteArrayRegion(env, bytes, offset, n, (jbyte *)data);
    return n;
}

JNIEXPORT void JNICALL
Java_io_github_gcbond_openhc_platform_net_LwipIpv4Native_nClose(
    JNIEnv *env, jobject self, jlong token) {
    (void)env;
    (void)self;
    openhc_lwip_ipv4_close((uint64_t)token);
}

#define SOCKET_JNI(name) Java_io_github_gcbond_openhc_platform_net_LwipIpv4Native_##name

JNIEXPORT jint JNICALL SOCKET_JNI(nOpenTcp)(JNIEnv *env, jobject self, jlong token) {
    (void)env; (void)self;
    return oh_tcp_open((uint64_t)token);
}

JNIEXPORT jint JNICALL SOCKET_JNI(nListen)(JNIEnv *env, jobject self, jlong token, jint host, jint port, jint backlog) {
    (void)env; (void)self;
    if (port < 0 || backlog <= 0) return OH_IO_ERROR;
    return oh_tcp_listen((uint64_t)token, (uint32_t)host, (unsigned)port, (unsigned)backlog);
}

JNIEXPORT jint JNICALL SOCKET_JNI(nOpenUdp)(JNIEnv *env, jobject self, jlong token,
                                            jint host, jint port, jint peer, jint peer_port) {
    (void)env; (void)self;
    if (port < 0 || peer_port < 0) return OH_IO_ERROR;
    return oh_udp_open((uint64_t)token, (uint32_t)host, (unsigned)port, (uint32_t)peer, (unsigned)peer_port);
}

JNIEXPORT jint JNICALL SOCKET_JNI(nConnect)(JNIEnv *env, jobject self, jlong token, jint handle, jint peer, jint port) {
    (void)env; (void)self;
    if (port <= 0) return OH_IO_ERROR;
    return oh_tcp_connect((uint64_t)token, handle, (uint32_t)peer, (unsigned)port);
}

JNIEXPORT jint JNICALL SOCKET_JNI(nStatus)(JNIEnv *env, jobject self, jlong token, jint handle) {
    (void)env; (void)self;
    return oh_tcp_status((uint64_t)token, handle);
}

JNIEXPORT jint JNICALL SOCKET_JNI(nAccept)(JNIEnv *env, jobject self, jlong token, jint handle) {
    (void)env; (void)self;
    return oh_tcp_accept((uint64_t)token, handle);
}

JNIEXPORT jint JNICALL SOCKET_JNI(nPort)(JNIEnv *env, jobject self, jlong token, jint handle) {
    (void)env; (void)self;
    return oh_socket_port((uint64_t)token, handle);
}

JNIEXPORT jint JNICALL SOCKET_JNI(nPeer)(JNIEnv *env, jobject self, jlong token, jint handle) {
    (void)env; (void)self;
    return (jint)oh_socket_peer((uint64_t)token, handle);
}

JNIEXPORT jint JNICALL SOCKET_JNI(nSocketRead)(JNIEnv *env, jobject self, jlong token, jint handle,
                                               jbyteArray bytes, jboolean datagram) {
    (void)self;
    if (!bytes) return OH_IO_ERROR;
    uint8_t data[OH_SOCKET_IO_CHUNK];
    size_t capacity = (size_t)(*env)->GetArrayLength(env, bytes);
    if (capacity > sizeof(data)) capacity = sizeof(data);
    int result = oh_socket_read((uint64_t)token, handle, data, capacity, datagram);
    if (result > 0) {
        int n = datagram ? result - 1 : result;
        if (n > 0) (*env)->SetByteArrayRegion(env, bytes, 0, n, (jbyte *)data);
    }
    return result;
}

JNIEXPORT jint JNICALL SOCKET_JNI(nSocketWrite)(JNIEnv *env, jobject self, jlong token, jint handle,
                                                jbyteArray bytes, jint offset, jint length, jboolean datagram) {
    (void)self;
    if (!bytes || length < 0 || offset < 0 || offset > (*env)->GetArrayLength(env, bytes) - length) return OH_IO_ERROR;
    uint8_t data[OH_SOCKET_IO_CHUNK];
    if (length > OH_SOCKET_IO_CHUNK) {
        if (datagram) return OH_IO_ERROR;
        length = OH_SOCKET_IO_CHUNK;
    }
    if (length) (*env)->GetByteArrayRegion(env, bytes, offset, length, (jbyte *)data);
    if ((*env)->ExceptionCheck(env)) return OH_IO_ERROR;
    return oh_socket_write((uint64_t)token, handle, data, (size_t)length, datagram);
}

JNIEXPORT void JNICALL SOCKET_JNI(nSocketClose)(JNIEnv *env, jobject self, jlong token, jint handle) {
    (void)env; (void)self;
    oh_socket_close((uint64_t)token, handle);
}
