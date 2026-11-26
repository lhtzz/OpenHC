package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.platform.bluetooth.RfcommEndpoint
import io.github.gcbond.openhc.platform.bluetooth.RfcommEvents
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** A one-shot listener and its independently closable RFCOMM data link. */
internal class UsbRfcommEndpoint(
    private val serviceName: String,
    private val uuid: UUID,
    private val events: RfcommEvents,
    private val post: (() -> Unit) -> Unit,
    private val postDelayed: (Long, () -> Unit) -> Unit,
    private val open: (UsbRfcommEndpoint) -> Unit,
    private val retire: (UsbRfcommEndpoint) -> Unit,
) : RfcommEndpoint {
    private val started = AtomicBoolean(false)
    private val listenerClosing = AtomicBoolean(false)
    private val writeLock = Any()
    private val writes = ArrayBlockingQueue<ByteArray>(MAX_WRITES + 1) // one extra slot for CLOSE
    private var queuedBytes = 0
    @Volatile private var connectionClosing = false
    @Volatile private var delivered = false

    // The host worker owns the binding, SDP record and callbacks.
    private class Binding(val address: String, val mux: RfcommLayer, val dlc: RfcommLayer.Dlc)
    private var binding: Binding? = null
    private var writer: Thread? = null
    private var service: SdpRecord? = null
    private val received = ArrayDeque<ByteArray>()
    private var receivedBytes = 0

    var channel = 0
        private set

    val listenerClosed: Boolean get() = listenerClosing.get()
    val released: Boolean get() = listenerClosed && connectionClosing && binding == null

    override fun start() {
        check(started.compareAndSet(false, true))
        post { open(this) }
    }

    fun register(channel: Int, handle: Long) {
        this.channel = channel
        service = SdpCodec.rfcommRecord(handle, uuid, channel, serviceName)
    }

    fun serviceRecord(): SdpRecord? = service.takeUnless { listenerClosed }
    fun canAccept(): Boolean = !listenerClosed && !connectionClosing && !delivered && binding == null
    fun listening() = events.onListening(channel)
    fun listenFailed(message: String) {
        if (!listenerClosed) events.onListenFailed(message)
    }

    fun accept(address: String, mux: RfcommLayer, dlc: RfcommLayer.Dlc, encrypted: Boolean) {
        if (!canAccept()) return mux.closeDlc(dlc)
        binding = Binding(address, mux, dlc)
        mux.onData(dlc, ::onData)
        if (encrypted) deliver(address)
    }

    fun deliver(address: String) {
        val peer = binding ?: return
        if (peer.address != address || delivered || connectionClosing) return
        delivered = true
        writer = Thread({ writeLoop(peer) }, "OpenHC-UsbRfcomm-$channel").apply {
            isDaemon = true
            start()
        }
        events.onAccepted(address)
        while (!connectionClosing && received.isNotEmpty()) events.onData(received.removeFirst())
        clearReceived()
    }

    private fun onData(bytes: ByteArray) {
        if (connectionClosing) return
        if (delivered) {
            events.onData(bytes)
        } else if (bytes.size > MAX_EARLY_BYTES - receivedBytes || received.size >= MAX_WRITES) {
            listenFailed("USB 蓝牙链路加密完成前收到过多数据")
            closeConnection()
        } else {
            received.addLast(bytes)
            receivedBytes += bytes.size
        }
    }

    override fun write(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(writeLock) {
            if (connectionClosing || !delivered) return
            if (bytes.size > MAX_QUEUED_BYTES - queuedBytes || writes.size >= MAX_WRITES) {
                connectionClosing = true
                post {
                    events.onConnectionError("USB 蓝牙发送队列已满")
                    closeBinding()
                }
                return
            }
            writes.add(bytes.copyOf())
            queuedBytes += bytes.size
        }
    }

    private fun writeLoop(peer: Binding) {
        try {
            while (true) {
                val bytes = writes.take()
                if (bytes === CLOSE) {
                    post { if (binding === peer) closeBinding() }
                    return
                }
                synchronized(writeLock) { queuedBytes = (queuedBytes - bytes.size).coerceAtLeast(0) }
                if (!peer.mux.send(peer.dlc, bytes)) throw IllegalStateException("发送失败或超时")
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            post {
                if (binding === peer) {
                    if (!connectionClosing) events.onConnectionError("USB 蓝牙发送失败：${error.message}")
                    closeBinding()
                }
            }
        }
    }

    override fun closeListener() {
        if (listenerClosing.compareAndSet(false, true)) post { retire(this) }
    }

    override fun closeConnection() {
        synchronized(writeLock) {
            if (connectionClosing) return
            connectionClosing = true
            writes.add(CLOSE)
        }
        post {
            if (!delivered || binding == null) closeBinding()
            else postDelayed(FLUSH_LIMIT_MS, ::closeBinding)
        }
    }

    fun peerClosed(mux: RfcommLayer) {
        if (binding?.mux !== mux) return
        binding = null
        clearReceived()
        if (delivered) {
            val report = !connectionClosing
            stopWriter()
            if (report) events.onClosed()
        }
        retire(this)
    }

    private fun closeBinding() {
        val peer = binding
        binding = null
        clearReceived()
        stopWriter()
        peer?.mux?.closeDlc(peer.dlc)
        retire(this)
    }

    fun dispose() {
        listenerClosing.set(true)
        binding = null
        clearReceived()
        stopWriter()
    }

    private fun clearReceived() {
        received.clear()
        receivedBytes = 0
    }

    private fun stopWriter() {
        synchronized(writeLock) {
            connectionClosing = true
            writes.clear()
            queuedBytes = 0
        }
        writer?.interrupt()
        writer = null
    }

    private companion object {
        const val MAX_EARLY_BYTES = 16 * 1024
        const val MAX_QUEUED_BYTES = 128 * 1024
        const val MAX_WRITES = 64
        const val FLUSH_LIMIT_MS = 500L
        val CLOSE = ByteArray(0)
    }
}
