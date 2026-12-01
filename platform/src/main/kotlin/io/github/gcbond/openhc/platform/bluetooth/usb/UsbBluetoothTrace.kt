package io.github.gcbond.openhc.platform.bluetooth.usb

/** 每次 USB 会话只记录少量关键阶段，不记录对端地址、配对数据或报文。由会话线程调用。 */
internal class UsbBluetoothTrace(private val log: (String) -> Unit) {
    enum class Stage { WAITING, REQUEST, ACCEPT, REJECT, TIMEOUT, ACL, ACL_DATA, AUTH, PAIRING, ENCRYPTION, SDP, RFCOMM }

    private val counts = IntArray(Stage.entries.size)
    private var waitDeadline: Long? = null

    fun listening(now: Long) {
        waitDeadline = now + WAIT_NOTICE_MS
    }

    fun noLongerListening() {
        waitDeadline = null
    }

    fun connectionRequest(linkType: Int) {
        if (linkType == 1) waitDeadline = null
        note(Stage.REQUEST, "HCI 收到 BR/EDR 接入请求（链路类型 0x${linkType.toString(16)}${if (linkType == 1) " / ACL" else ""}）")
    }

    fun tick(now: Long) {
        val deadline = waitDeadline ?: return
        if (now < deadline) return
        waitDeadline = null
        note(Stage.WAITING, "USB 蓝牙监听已满 20 秒，截至此时未观察到 HCI ACL 接入请求")
    }

    fun note(stage: Stage, message: String) {
        if (counts[stage.ordinal] >= MAX_PER_STAGE) return
        counts[stage.ordinal]++
        log(message)
    }

    private companion object {
        const val WAIT_NOTICE_MS = 20_000L
        const val MAX_PER_STAGE = 3
    }
}
