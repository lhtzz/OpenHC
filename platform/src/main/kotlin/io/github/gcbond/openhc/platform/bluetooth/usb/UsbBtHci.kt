/*
 * SPDX-License-Identifier: GPL-3.0-only
 * From DiPlay-API17 wireless-v0.1.104 (90f31f093519765689c7b2d3dc8a62f7e9df37d7),
 * based on the DiPlay-Legacy-Nissan USB Bluetooth stack. Adapted for OpenHC.
 */
package io.github.gcbond.openhc.platform.bluetooth.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Build
import android.util.Log
import io.github.gcbond.openhc.platform.usb.LegacyUsbDescriptors
import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Bluetooth USB HCI on a connection already authorized by Android.
 *
 * Commands use endpoint zero, events use interrupt IN, and ACL uses bulk.
 * Jelly Bean implements bulkTransfer via USBDEVFS_BULK, whose synchronous
 * kernel path also supports interrupt endpoints. Keeping positive transfer
 * timeouts avoids an uncancellable requestWait() on API 17.
 */
internal class UsbBtHci private constructor(
    private val connection: UsbDeviceConnection,
    private val btInterface: UsbInterface,
    eventEndpoint: UsbEndpoint,
    aclInEndpoint: UsbEndpoint,
    private val aclOutEndpoint: UsbEndpoint,
    private val verifyClassicPairing: Boolean,
) : Closeable {

    sealed class HciResult<out T> {
        data class Ok<T>(val value: T) : HciResult<T>()
        data class Failed(val reason: String, val status: Int = -1) : HciResult<Nothing>()
    }

    companion object {
        private const val TAG = "UsbBtHci"
        private const val DEFAULT_COMMAND_TIMEOUT_MS = 2_000
        private const val USB_IO_TIMEOUT_MS = 500
        private val INVALID_ADDRESSES = setOf("00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "02:00:00:00:00:00")

        /** The caller retains ownership of [connection] if opening fails. */
        fun open(
            device: UsbDevice,
            connection: UsbDeviceConnection,
            profile: UsbBluetoothHardware.Profile,
            forceClaim: Boolean = profile.knownCm591,
        ): UsbBtHci {
            if (connection.fileDescriptor < 0) throw IOException("USB 蓝牙设备文件未打开")
            if (!profile.knownCm591 && Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                val raw = connection.rawDescriptors
                val control = profile.pipes.single().control
                if (raw == null || LegacyUsbDescriptors.alternateSetting(raw, control) != 0) {
                    throw IOException("无法确认标准 HCI 接口处于默认备用设置，未接管")
                }
            }
            for (pipes in profile.pipes) {
                val intf = device.getInterface(pipes.control.index)
                val event = intf.getEndpoint(pipes.eventIn.index)
                val aclIn = intf.getEndpoint(pipes.aclIn.index)
                val aclOut = intf.getEndpoint(pipes.aclOut.index)
                // 已支持的 CM591 沿用原策略；新识别的棒不从系统驱动手里强抢接口。
                if (!connection.claimInterface(intf, forceClaim)) continue
                return try {
                    Log.i(TAG, "USB Bluetooth interface=${intf.id} event=${event.address}/${event.maxPacketSize}" +
                        " aclIn=${aclIn.address}/${aclIn.maxPacketSize} aclOut=${aclOut.address}/${aclOut.maxPacketSize}")
                    UsbBtHci(connection, intf, event, aclIn, aclOut, verifyClassicPairing = !profile.knownCm591)
                } catch (error: Exception) {
                    runCatching { connection.releaseInterface(intf) }
                    throw IOException("无法启动 USB 蓝牙 HCI 读写", error)
                }
            }
            throw IOException(if (profile.knownCm591) "无法占用 CM591 的 HCI 接口" else "无法使用标准 HCI 接口（可能已被系统占用，未强制接管）")
        }
    }

    private val closed = AtomicBoolean(false)
    private val usbLock = ReentrantReadWriteLock()
    private val aclTxLock = Any()
    private val aclRxLock = Any()
    private val aclWindow = HciAclWindow()
    @Volatile private var packetSize = 0

    private val aclReader = EndpointReader(aclInEndpoint, HciUsbFrameAssembler(isAcl = true))
    private val eventReader = EndpointReader(eventEndpoint, HciUsbFrameAssembler(isAcl = false))

    private val dispatcher = HciEventDispatcher(
        readEvent = ::readHciEvent,
        writeCommand = { payload, timeoutMs ->
            usbTransfer {
                connection.controlTransfer(
                    HciProtocol.USB_BT_REQ_TYPE_CLASS_DEVICE_OUT, HciProtocol.USB_BT_CONTROL_REQUEST,
                    0, btInterface.id, payload, payload.size, bounded(timeoutMs),
                )
            }
        },
    )

    private inline fun usbTransfer(action: () -> Int): Int = usbLock.read {
        if (closed.get()) -1 else action()
    }

    private fun bounded(timeoutMs: Int): Int = timeoutMs.coerceIn(1, USB_IO_TIMEOUT_MS)

    private inner class EndpointReader(
        private val endpoint: UsbEndpoint,
        private val assembler: HciUsbFrameAssembler,
    ) {
        // Reading one USB packet lets the API 17 client keep an exactly-full packet,
        // even if the controller doesn't send a following short packet or ZLP.
        private val packet = ByteArray(endpoint.maxPacketSize)
        private val complete = ArrayDeque<ByteArray>()

        fun next(timeoutMs: Int): ByteArray? {
            complete.pollFirst()?.let { return it }
            val before = System.nanoTime()
            val received = usbTransfer {
                connection.bulkTransfer(endpoint, packet, packet.size, bounded(timeoutMs))
            }
            if (received < 0) {
                // Avoid spinning if the OEM USB stack reports a detach immediately.
                if (!closed.get() && System.nanoTime() - before < 1_000_000L) Thread.sleep(2)
                return null
            }
            complete.addAll(assembler.push(packet, received, endOfTransfer = received < packet.size))
            return complete.pollFirst()
        }

        fun removeQueued(): ByteArray? = complete.pollFirst()
    }

    private fun readHciEvent(timeoutMs: Int): HciProtocol.HciEvent? {
        val frame = eventReader.next(timeoutMs) ?: return null
        val event = HciProtocol.parseEvent(frame) ?: return null
        when (event.code) {
            HciProtocol.EVT_NUM_COMPLETED_PACKETS -> {
                accountCompleted(event.params)
                return null
            }
            HciProtocol.EVT_CONNECTION_COMPLETE -> {
                val connected = HciProtocol.parseConnectionComplete(event)
                if (connected?.status == 0 && event.params[9] == 1.toByte()) {
                    aclWindow.connected(connected.handle)
                }
            }
            HciProtocol.EVT_DISCONNECTION_COMPLETE -> {
                val disconnected = HciProtocol.parseDisconnectionComplete(event)
                if (disconnected?.status == 0) aclWindow.disconnected(disconnected.handle)
            }
        }
        return event
    }

    private fun accountCompleted(params: ByteArray) {
        val count = params.firstOrNull()?.toInt()?.and(0xff) ?: return
        if (params.size != 1 + count * 4) return
        repeat(count) { index ->
            val offset = 1 + index * 4
            val handle = (params[offset].toInt() and 255) or ((params[offset + 1].toInt() and 15) shl 8)
            val completed = (params[offset + 2].toInt() and 255) or ((params[offset + 3].toInt() and 255) shl 8)
            aclWindow.completed(handle, completed)
        }
    }

    /** Wait for the relevant Command Complete or Command Status event. */
    fun sendCommand(
        opcode: Int,
        params: ByteArray = byteArrayOf(),
        timeoutMs: Int = DEFAULT_COMMAND_TIMEOUT_MS,
    ): HciResult<ByteArray> = dispatcher.sendCommand(opcode, params, timeoutMs).fold(
        onSuccess = { HciResult.Ok(it) },
        onFailure = {
            HciResult.Failed(it.message ?: it.javaClass.simpleName, (it as? HciCommandFailure)?.status ?: -1)
        },
    )

    /** Read an already accessible controller without reset, firmware, or changing any Bluetooth settings. */
    fun readAddress(timeoutMs: Int): String? = when (val result = sendCommand(HciProtocol.OP_READ_BD_ADDR, timeoutMs = timeoutMs)) {
        is HciResult.Ok -> HciProtocol.parseBdAddr(result.value)?.takeUnless { it in INVALID_ADDRESSES }
        is HciResult.Failed -> null
    }

    /** Reset the ROM controller and read its real address before enabling incoming connections. */
    fun initialize(name: String, cancelled: () -> Boolean, log: (String) -> Unit): String {
        fun command(label: String, opcode: Int, data: ByteArray = byteArrayOf()): ByteArray {
            if (cancelled()) throw IOException("USB 蓝牙初始化已停止")
            return when (val result = sendCommand(opcode, data, 900)) {
                is HciResult.Ok -> result.value
                is HciResult.Failed -> throw IOException("$label：${result.reason}")
            }
        }

        if (cancelled()) throw IOException("USB 蓝牙初始化已停止")
        var reset = sendCommand(HciProtocol.OP_RESET)
        repeat(2) { if (reset is HciResult.Failed && !cancelled()) reset = sendCommand(HciProtocol.OP_RESET) }
        (reset as? HciResult.Failed)?.let {
            val note = if (verifyClassicPairing) "；通用模式仅支持能直接启动的控制器，不加载厂商固件" else ""
            throw IOException("HCI Reset：${it.reason}$note")
        }
        if (verifyClassicPairing) {
            when (HciProtocol.classicPairing(command("读取蓝牙能力", HciProtocol.OP_READ_LOCAL_FEATURES))) {
                HciProtocol.ClassicPairing.CLASSIC_WITH_SSP -> log("标准 HCI 已确认支持经典蓝牙（BR/EDR）和安全简易配对（SSP）")
                HciProtocol.ClassicPairing.LE_ONLY -> throw IOException("此控制器不支持经典蓝牙（BR/EDR），不能用于 HiCar 扫码连接")
                HciProtocol.ClassicPairing.NO_SSP -> throw IOException("此控制器不支持安全简易配对（SSP），当前 USB 蓝牙模式不能使用")
                null -> throw IOException("USB 蓝牙棒返回的 HCI 能力响应不完整")
            }
        }
        command("关闭蓝牙扫描", HciProtocol.OP_WRITE_SCAN_ENABLE, byteArrayOf(HciProtocol.SCAN_DISABLED.toByte()))
        val version = command("读取控制器版本", HciProtocol.OP_READ_LOCAL_VERSION)
        val hciVersion = version.getOrNull(1)?.toInt()?.and(255)
            ?: throw IOException("USB 蓝牙控制器版本响应不完整")
        val address = HciProtocol.parseBdAddr(command("读取蓝牙地址", HciProtocol.OP_READ_BD_ADDR))
            ?.takeUnless { it in INVALID_ADDRESSES } ?: throw IOException("USB 蓝牙棒没有返回有效地址")
        val buffer = HciProtocol.parseBufferSize(command("读取 ACL 缓冲区", HciProtocol.OP_READ_BUFFER_SIZE))
            ?.takeIf { it.aclDataPacketLength in 27..8192 && it.totalNumAclPackets > 0 }
            ?: throw IOException("USB 蓝牙棒没有可用的 ACL 缓冲区")
        packetSize = buffer.aclDataPacketLength
        aclWindow.initialize(buffer.totalNumAclPackets)
        command("设置 HCI 事件掩码", HciProtocol.OP_SET_EVENT_MASK, HciProtocol.encodeSetEventMask())
        if (hciVersion >= 0x0c) {
            sendCommand(HciProtocol.OP_SET_EVENT_MASK_PAGE_2, HciProtocol.encodeSetEventMask(1L shl 25), 900)
        }
        command("设置蓝牙名称", HciProtocol.OP_WRITE_LOCAL_NAME, HciProtocol.encodeLocalName(name))
        command("启用蓝牙配对", HciProtocol.OP_WRITE_SIMPLE_PAIRING_MODE, byteArrayOf(1))
        if (cancelled()) throw IOException("USB 蓝牙初始化已停止")
        sendCommand(HciProtocol.OP_WRITE_CLASS_OF_DEVICE, HciProtocol.encodeWriteClassOfDevice(0x000420), 900)
        val eir = sendCommand(HciProtocol.OP_WRITE_EXTENDED_INQUIRY_RESPONSE,
            HciProtocol.encodeWriteExtendedInquiryResponse(hicarEir(name)), 900)
        if (verifyClassicPairing) when (eir) {
            is HciResult.Ok -> log("控制器已确认写入经典蓝牙发现信息（车机名、FE35）")
            is HciResult.Failed -> log("经典蓝牙发现信息写入未确认：${eir.reason}")
        }
        log("HCI ${hciVersion.toString(16)} 就绪，ACL ${buffer.aclDataPacketLength} 字节 × ${buffer.totalNumAclPackets}")
        return address
    }

    private fun hicarEir(name: String): ByteArray {
        val bytes = name.toByteArray(Charsets.UTF_8)
        var end = minOf(bytes.size, 234)
        if (end < bytes.size) while (end > 0 && bytes[end].toInt() and 0xc0 == 0x80) end--
        val tag = if (end == bytes.size) 0x09 else 0x08
        return byteArrayOf((end + 1).toByte(), tag.toByte()) + bytes.copyOf(end) +
            byteArrayOf(3, 2, 0x35, 0xfe.toByte()) // FE35, incomplete list of 16-bit service UUIDs.
    }

    /** The caller supplies one complete L2CAP PDU; fragments share its ACL handle. */
    fun sendAcl(handle: Int, l2capPacket: ByteArray, timeoutMs: Int = 2000): Boolean = synchronized(aclTxLock) {
        val size = packetSize
        if (size <= 0 || l2capPacket.isEmpty() || handle !in 0..0x0eff || closed.get()) return false
        val link = aclWindow.find(handle) ?: return false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong().coerceAtLeast(1))
        var offset = 0
        while (offset < l2capPacket.size) {
            if (!aclWindow.acquire(link, deadline)) return false
            val length = minOf(size, l2capPacket.size - offset)
            val packet = HciProtocol.encodeAcl(handle, l2capPacket, offset, length, continuation = offset != 0)
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) {
                aclWindow.returnUnsent(link)
                return false
            }
            val sent = usbTransfer {
                if (!aclWindow.isCurrent(link)) -1 else {
                    connection.bulkTransfer(aclOutEndpoint, packet, packet.size,
                        bounded(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
                }
            }
            if (sent != packet.size) {
                aclWindow.returnUnsent(link)
                Log.w(TAG, "ACL bulk OUT accepted $sent of ${packet.size} bytes")
                return false
            }
            offset += length
        }
        true
    }

    fun pollAclPackets(timeoutMs: Int = 100): List<HciProtocol.AclPacket> = synchronized(aclRxLock) {
        val result = ArrayList<HciProtocol.AclPacket>()
        var frame = aclReader.next(timeoutMs)
        while (frame != null) {
            HciProtocol.parseAcl(frame)?.let(result::add)
            frame = aclReader.removeQueued()
        }
        result
    }

    fun pollEvent(timeoutMs: Int = 500): HciProtocol.HciEvent? = dispatcher.pollEvent(timeoutMs)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        aclWindow.close()
        dispatcher.close()
        usbLock.write {
            runCatching { connection.releaseInterface(btInterface) }
            connection.close()
        }
    }
}
