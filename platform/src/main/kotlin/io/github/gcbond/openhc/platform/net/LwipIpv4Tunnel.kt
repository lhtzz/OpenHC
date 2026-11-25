package io.github.gcbond.openhc.platform.net

import io.github.gcbond.openhc.core.session.SessionSockets
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** 已授权 USB 会话里的 IPv4 栈，同时给 NCM 搬运线程提供 IP 包、给协议执行器提供套接字。 */
class LwipIpv4Tunnel private constructor(
    val address: Inet4Address,
    val prefixLength: Int,
    private var token: Long,
) : PacketTunnel, Closeable {
    private var stopped = false
    private val localIp = checkNotNull(address.hostAddress)

    val sockets: SessionSockets = object : SessionSockets {
        override fun tcp(): SessionSockets.Tcp = synchronized(gate) {
            Tcp(Handle(opened(LwipIpv4Native.nOpenTcp(activeToken()), "打开 TCP")))
        }

        override fun listen(host: String, port: Int, backlog: Int): SessionSockets.Listener = synchronized(gate) {
            Listener(Handle(opened(LwipIpv4Native.nListen(activeToken(), ipv4(host), port, backlog), "监听 $host:$port")))
        }

        override fun udp(localHost: String, localPort: Int, remoteHost: String?, remotePort: Int): SessionSockets.Udp =
            synchronized(gate) {
                val local = ipv4(localHost)
                val peer = remoteHost?.let(::ipv4) ?: 0
                val id = LwipIpv4Native.nOpenUdp(activeToken(), local, localPort, peer, remotePort)
                Udp(Handle(opened(id, "打开 UDP $localHost:$localPort")))
            }
    }

    private inner class Handle(var id: Int) : Closeable {
        override fun close() {
            synchronized(gate) {
                if (token != 0L && id != 0) LwipIpv4Native.nSocketClose(token, id)
                id = 0
                gate.notifyAll()
            }
        }

        fun port(): Int = synchronized(gate) {
            opened(LwipIpv4Native.nPort(activeToken(), activeId()), "读取绑定端口")
        }

        fun activeId(): Int = if (id != 0) id else throw IOException("lwIP 套接字已关闭")
    }

    private inner class Tcp(private val handle: Handle, remote: String? = null) : SessionSockets.Tcp {
        override val localHost: String get() = localIp
        override var remoteHost: String? = remote
            private set

        override fun connect(host: String, port: Int, timeoutMillis: Int) {
            val peer = ipv4(host)
            synchronized(gate) {
                opened(LwipIpv4Native.nConnect(activeToken(), handle.activeId(), peer, port), "连接 $host:$port")
                // SYN 已进入 IP 输出队列；不用等到下一次轮询才叫醒 NCM 发线程。
                gate.notifyAll()
            }
            val result = await(handle, "连接 $host:$port", deadline(timeoutMillis.toLong()), LwipIpv4Native::nStatus)
            opened(result, "连接 $host:$port")
            remoteHost = ipv4Text(peer)
        }

        override fun read(buffer: ByteArray): Int {
            if (buffer.isEmpty()) return 0
            val count = await(handle, "读 TCP") { stack, id -> LwipIpv4Native.nSocketRead(stack, id, buffer, false) }
            if (count < EOF) throw IOException("lwIP 读 TCP 失败（$count）")
            return count
        }

        override fun write(bytes: ByteArray) {
            val until = deadline(WRITE_TIMEOUT_MS)
            var offset = 0
            while (offset < bytes.size) {
                val count = await(handle, "写 TCP", until) { stack, id ->
                    LwipIpv4Native.nSocketWrite(stack, id, bytes, offset, bytes.size - offset, false)
                }
                offset += opened(count, "写 TCP")
            }
        }

        override fun close() = handle.close()
    }

    private inner class Listener(private val handle: Handle) : SessionSockets.Listener {
        override val localPort: Int get() = handle.port()

        override fun accept(): SessionSockets.Tcp {
            val accepted = Handle(opened(await(handle, "接受 TCP", poll = LwipIpv4Native::nAccept), "接受 TCP"))
            return try {
                synchronized(gate) {
                    val peer = LwipIpv4Native.nPeer(activeToken(), accepted.activeId())
                    Tcp(accepted, if (peer != 0) ipv4Text(peer) else null)
                }
            } catch (e: IOException) {
                accepted.close()
                throw e
            }
        }

        override fun close() = handle.close()
    }

    private inner class Udp(private val handle: Handle) : SessionSockets.Udp {
        override val localPort: Int get() = handle.port()

        override fun receive(buffer: ByteArray): Int = opened(await(handle, "读 UDP") { stack, id ->
            LwipIpv4Native.nSocketRead(stack, id, buffer, true)
        }, "读 UDP") - 1

        override fun send(bytes: ByteArray) {
            synchronized(gate) {
                val sent = LwipIpv4Native.nSocketWrite(activeToken(), handle.activeId(), bytes, 0, bytes.size, true)
                if (sent != bytes.size) throw IOException("lwIP 发 UDP 失败（$sent）")
                gate.notifyAll()
            }
        }

        override fun close() = handle.close()
    }

    // 单线程 raw API：仅在短 JNI 操作期间持有 gate，等待 I/O 时释放，让 USB 和其它套接字继续运行。
    private fun await(handle: Handle, phase: String, until: Long? = null, poll: (Long, Int) -> Int): Int {
        synchronized(gate) {
            while (true) {
                val result = poll(activeToken(), handle.activeId())
                if (result != 0) {
                    gate.notifyAll()
                    return result
                }
                val remaining = until?.let { it - System.nanoTime() }
                if (remaining != null && remaining <= 0) throw SocketTimeoutException("lwIP $phase 超时")
                val waitMs = remaining?.let { TimeUnit.NANOSECONDS.toMillis(it).coerceIn(1, POLL_MS) } ?: POLL_MS
                try {
                    gate.wait(waitMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("lwIP $phase 已中断", e)
                }
            }
        }
    }

    private fun activeToken(): Long = if (!stopped && token != 0L) token else throw IOException("lwIP 有线会话已关闭")

    override fun write(buffer: ByteArray, offset: Int, length: Int): Boolean = synchronized(gate) {
        if (stopped || token == 0L || !validSlice(buffer, offset, length)) return@synchronized false
        LwipIpv4Native.nWrite(token, buffer, offset, length).also { if (it) gate.notifyAll() }
    }

    override fun read(buffer: ByteArray, offset: Int, maxLength: Int): Int = synchronized(gate) {
        if (stopped || token == 0L || !validSlice(buffer, offset, maxLength)) return@synchronized -1
        val ready = LwipIpv4Native.nRead(token, buffer, offset, maxLength)
        if (ready != 0) return@synchronized ready
        // 有新包或关闭会主动叫醒；空闲也定期驱动 lwIP 的定时器，不用忙等或系统网络线程。
        try {
            gate.wait(POLL_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return@synchronized -1
        }
        if (stopped || token == 0L) -1 else LwipIpv4Native.nRead(token, buffer, offset, maxLength)
    }

    override fun wakeup() {
        synchronized(gate) {
            stopped = true
            gate.notifyAll()
        }
    }

    override fun close() {
        synchronized(gate) {
            stopped = true
            if (token != 0L) LwipIpv4Native.nClose(token)
            token = 0L
            gate.notifyAll()
        }
    }

    companion object {
        private const val POLL_MS = 25L
        private const val WRITE_TIMEOUT_MS = 5_000L
        private const val EOF = -1
        private val gate = java.lang.Object()

        @Throws(IOException::class)
        fun open(address: Inet4Address, prefixLength: Int): LwipIpv4Tunnel = synchronized(gate) {
            require(prefixLength in 1..30) { "lwIP requires a unicast IPv4 subnet (1..30)" }
            val unavailable = LwipIpv4Native.loadFailure
            if (unavailable != null) throw IOException("无法加载 lwIP IPv4 数据面", unavailable)
            val token = LwipIpv4Native.nOpen(address.address, prefixLength)
            if (token == 0L) throw IOException("lwIP 无法开启 IPv4 接口（地址无效或已有会话）")
            LwipIpv4Tunnel(address, prefixLength, token)
        }

        private fun opened(result: Int, phase: String): Int =
            if (result > 0) result else throw IOException("lwIP $phase 失败（$result）")

        private fun deadline(milliseconds: Long): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds)

        // 只接受协议给出的 IPv4 字面量；不通过 Android DNS 或系统网络解析地址。
        private fun ipv4(host: String): Int {
            val parts = host.split('.')
            if (parts.size != 4) throw IOException("lwIP 需要 IPv4 地址")
            var number = 0
            for (part in parts) {
                val octet = part.toIntOrNull()
                if (octet == null || octet !in 0..255 || part.length > 3 || part.any { it !in '0'..'9' }) {
                    throw IOException("lwIP 需要 IPv4 地址")
                }
                number = (number shl 8) or octet
            }
            return number
        }

        private fun ipv4Text(address: Int): String =
            "${address ushr 24}.${(address ushr 16) and 255}.${(address ushr 8) and 255}.${address and 255}"

        private fun validSlice(buffer: ByteArray, offset: Int, length: Int): Boolean =
            offset >= 0 && length > 0 && offset <= buffer.size - length
    }
}

private object LwipIpv4Native {
    val loadFailure: Throwable? by lazy {
        try {
            System.loadLibrary("openhc_lwip_ipv4")
            null
        } catch (e: LinkageError) {
            e
        } catch (e: SecurityException) {
            e
        }
    }

    external fun nOpen(address: ByteArray, prefixLength: Int): Long
    external fun nWrite(token: Long, buffer: ByteArray, offset: Int, length: Int): Boolean
    external fun nRead(token: Long, buffer: ByteArray, offset: Int, length: Int): Int
    external fun nClose(token: Long)
    external fun nOpenTcp(token: Long): Int
    external fun nListen(token: Long, host: Int, port: Int, backlog: Int): Int
    external fun nOpenUdp(token: Long, host: Int, port: Int, peer: Int, peerPort: Int): Int
    external fun nConnect(token: Long, handle: Int, peer: Int, port: Int): Int
    external fun nStatus(token: Long, handle: Int): Int
    external fun nAccept(token: Long, handle: Int): Int
    external fun nPort(token: Long, handle: Int): Int
    external fun nPeer(token: Long, handle: Int): Int
    external fun nSocketRead(token: Long, handle: Int, buffer: ByteArray, datagram: Boolean): Int
    external fun nSocketWrite(token: Long, handle: Int, bytes: ByteArray, offset: Int, length: Int, datagram: Boolean): Int
    external fun nSocketClose(token: Long, handle: Int)
}
