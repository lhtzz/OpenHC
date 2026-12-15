package io.github.gcbond.openhc.core.session

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** 阻塞 I/O 适配点。close 必须可从任意线程调用，尽快唤醒正在 connect / accept / read / write 的线程。 */
interface SessionSockets {
    @Throws(IOException::class)
    fun tcp(): Tcp

    @Throws(IOException::class)
    fun listen(host: String, port: Int, backlog: Int): Listener

    @Throws(IOException::class)
    fun udp(localHost: String, localPort: Int, remoteHost: String? = null, remotePort: Int = 0): Udp

    interface Tcp : Closeable {
        val localHost: String?
        val remoteHost: String?
        fun connect(host: String, port: Int, timeoutMillis: Int)
        /** -1 表示对端 EOF。错误抛 IOException。 */
        fun read(buffer: ByteArray): Int
        /** 返回时全部字节已写入；部分写入和背压由后端处理。 */
        fun write(bytes: ByteArray)
    }

    interface Listener : Closeable {
        val localPort: Int
        fun accept(): Tcp
    }

    interface Udp : Closeable {
        val localPort: Int
        fun receive(buffer: ByteArray): Int
        fun send(bytes: ByteArray)
    }
}

/**
 * 默认后端：原有 Android VPN、有线以外的会话及桌面工具继续使用 java.net。
 *
 * 每条 TCP 都关掉 Nagle（`tcpNoDelay`）：协议层是"一帧一次 write"的小包一问一答，
 * 连着发两帧时（服务列表、时间同步、触摸）后一帧会被 Nagle 压到前一个 ACK 才发，最多多 40 ms。
 * 接受到的连接同样要设：这是 socket 选项，不是监听上的设置。
 */
object SystemSessionSockets : SessionSockets {
    override fun tcp(): SessionSockets.Tcp = Tcp(Socket().apply { tcpNoDelay = true })

    override fun listen(host: String, port: Int, backlog: Int): SessionSockets.Listener {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(host), port), backlog)
        } catch (e: IOException) {
            try { socket.close() } catch (_: IOException) { }
            throw e
        }
        return Listener(socket)
    }

    override fun udp(localHost: String, localPort: Int, remoteHost: String?, remotePort: Int): SessionSockets.Udp {
        val socket = DatagramSocket(InetSocketAddress(InetAddress.getByName(localHost), localPort))
        try {
            if (remoteHost != null) socket.connect(InetSocketAddress(InetAddress.getByName(remoteHost), remotePort))
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        return Udp(socket)
    }

    private class Tcp(private val socket: Socket) : SessionSockets.Tcp {
        override val localHost: String? get() = socket.localAddress?.hostAddress
        override val remoteHost: String? get() = socket.inetAddress?.hostAddress
        private val input by lazy { socket.getInputStream() }
        override fun connect(host: String, port: Int, timeoutMillis: Int) =
            socket.connect(InetSocketAddress(InetAddress.getByName(host), port), timeoutMillis)
        override fun read(buffer: ByteArray): Int = input.read(buffer)
        override fun write(bytes: ByteArray) = socket.getOutputStream().write(bytes)
        // 直接按具体类型调用；API 16～18 上 java.net.Socket 不实现 Closeable。
        override fun close() = socket.close()
    }

    private class Listener(private val server: ServerSocket) : SessionSockets.Listener {
        override val localPort: Int get() = server.localPort
        override fun accept(): SessionSockets.Tcp = Tcp(server.accept().apply { tcpNoDelay = true })
        override fun close() = server.close()
    }

    private class Udp(private val socket: DatagramSocket) : SessionSockets.Udp {
        override val localPort: Int get() = socket.localPort
        override fun receive(buffer: ByteArray): Int {
            val packet = DatagramPacket(buffer, buffer.size)
            socket.receive(packet)
            return packet.length
        }
        override fun send(bytes: ByteArray) = socket.send(DatagramPacket(bytes, bytes.size))
        override fun close() = socket.close()
    }
}
