package io.github.gcbond.openhc.platform.bluetooth.usb

/** USB HCI legacy LE 广播，仅发现用；不接受 LE 连接，不实现 GATT。由 USB 会话线程调用。 */
internal class UsbBleDiscovery(private val exchange: (Int, ByteArray) -> UsbBtHci.HciResult<ByteArray>) {
    private var mayBeAdvertising = false

    /** 失败只返回 HCI 阶段和状态，不记录广播原文。 */
    fun start(data: ByteArray): String? {
        if (data.size !in 1..31) return "广播长度无效"
        if (mayBeAdvertising) return "上一次广播尚未停止"
        when (val states = exchange(READ_SUPPORTED_STATES, byteArrayOf())) {
            is UsbBtHci.HciResult.Failed -> return "读取 LE 广播能力失败：${states.reason}"
            is UsbBtHci.HciResult.Ok -> if (!supportsNonConnectableAdvertising(states.value)) {
                return "蓝牙棒未报告支持不可连接的 LE 广播"
            }
        }
        command(SET_ADVERTISING_PARAMETERS, parameters())?.let { return "设置 LE 广播参数失败：$it" }
        command(SET_ADVERTISING_DATA, advertisingData(data))?.let { return "写入 LE 广播失败：$it" }
        // 即使等控制器反馈超时，命令本身也可能已经生效；失败后也应该尝试关闭。
        mayBeAdvertising = true
        command(SET_ADVERTISE_ENABLE, byteArrayOf(1))?.let {
            val cleanup = stop()
            return "启动 LE 广播失败：$it${cleanup?.let { failure -> "；停止确认失败：$failure" }.orEmpty()}"
        }
        return null
    }

    fun stop(): String? {
        if (!mayBeAdvertising) return null
        return command(SET_ADVERTISE_ENABLE, byteArrayOf(0)).also { if (it == null) mayBeAdvertising = false }
    }

    private fun command(opcode: Int, data: ByteArray): String? = when (val result = exchange(opcode, data)) {
        is UsbBtHci.HciResult.Ok -> if (result.value.contentEquals(byteArrayOf(0))) null else "异常的 HCI 应答"
        is UsbBtHci.HciResult.Failed -> result.reason
    }

    companion object {
        // Bluetooth Core Vol. 4, Part E §7.8.5, §7.8.7, §7.8.9, §7.8.27。
        val SET_ADVERTISING_PARAMETERS = HciProtocol.opcode(0x08, 0x0006)
        val SET_ADVERTISING_DATA = HciProtocol.opcode(0x08, 0x0008)
        val SET_ADVERTISE_ENABLE = HciProtocol.opcode(0x08, 0x000a)
        val READ_SUPPORTED_STATES = HciProtocol.opcode(0x08, 0x001c)

        fun supportsNonConnectableAdvertising(reply: ByteArray): Boolean =
            reply.size == 9 && reply[0] == 0.toByte() && reply[1].toInt() and 1 != 0

        /** 200 ms，ADV_NONCONN_IND，本机公共地址，37/38/39 三个主广播信道。 */
        fun parameters(): ByteArray = byteArrayOf(
            0x40, 0x01, 0x40, 0x01, 0x03, 0x00, 0x00,
            0, 0, 0, 0, 0, 0,
            0x07, 0x00,
        )

        fun advertisingData(data: ByteArray): ByteArray {
            require(data.size in 1..31)
            return ByteArray(32).apply {
                this[0] = data.size.toByte()
                data.copyInto(this, destinationOffset = 1)
            }
        }
    }
}
