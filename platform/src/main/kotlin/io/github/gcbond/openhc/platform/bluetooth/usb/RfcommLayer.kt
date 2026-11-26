/*
 * SPDX-License-Identifier: GPL-3.0-only
 * From DiPlay-API17 wireless-v0.1.104 (90f31f093519765689c7b2d3dc8a62f7e9df37d7),
 * based on the DiPlay-Legacy-Nissan USB Bluetooth stack. Adapted for OpenHC.
 */
package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.RFCOMM_DLCI_CONTROL
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.RFCOMM_DISC
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.RFCOMM_DM
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.RFCOMM_MCC_MSC
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.RFCOMM_MCC_PN
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.RFCOMM_SABM
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.RFCOMM_UA
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.RFCOMM_UIH
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Incoming RFCOMM multiplexer over one L2CAP bearer. Each DLC has its own flow control. */
internal class RfcommLayer(
    private val transmit: (ByteArray) -> Boolean,
    private val peerMtu: () -> Int,
    private val canOpen: (Int) -> Boolean,
    private val log: (String) -> Unit = {},
) {
    /** An open RFCOMM data link connection to a server channel. */
    data class Dlc(val serverChannel: Int, val dlci: Int)

    companion object {
        private const val WRITE_TIMEOUT_MS = 3_000L
        private const val MAX_UIH_PAYLOAD = 100 // keep frames small for old dongles
        private const val INITIAL_CREDITS = 7
    }

    /** dlci -> data handler. */
    private val dataHandlers = ConcurrentHashMap<Int, (ByteArray) -> Unit>()

    /** dlci -> credit-based flow control state. */
    private val dlcFlows = ConcurrentHashMap<Int, RfcommDlcFlow>()

    /** serverChannel -> active Dlc. */
    private val activeDlcs = ConcurrentHashMap<Int, Dlc>()

    /** Callback invoked when an inbound DLC is opened by peer. */
    var onDlcOpened: ((Dlc) -> Unit)? = null
    var onDlcClosed: ((Int) -> Unit)? = null

    @Volatile private var sessionOpen = false
    @Volatile private var closed = false

    // ------------------------------------------------------------------
    // Flow control helper.
    // ------------------------------------------------------------------

    private fun flowFor(dlci: Int): RfcommDlcFlow =
        dlcFlows.getOrPut(dlci) { RfcommDlcFlow(INITIAL_CREDITS) }

    // ------------------------------------------------------------------
    // Frame encoding.
    // ------------------------------------------------------------------

    /** Address field: EA=1, C/R bit, DLCI (6 bits). */
    private fun addressField(dlci: Int, command: Boolean): Byte =
        (0x01 or (if (command) 0x00 else 0x02) or (dlci shl 2)).toByte()

    /** Length field: 1 byte (EA=1, <=127) or 2 bytes (EA=0, <=32767). */
    private fun lengthField(len: Int): ByteArray {
        return if (len <= 127) {
            byteArrayOf(((len shl 1) or 0x01).toByte())
        } else {
            byteArrayOf(((len and 0x7F) shl 1).toByte(), (len ushr 7).toByte())
        }
    }

    /**
     * FCS CRC-8 from TS 07.10 section 5.2.3:
     * - For UIH frames, calculated only over Address and Control fields (2 bytes).
     * - For other frames (SABM, UA, DM, DISC), calculated over Address, Control, and Length fields.
     */
    private fun fcs(bytes: ByteArray, len: Int = bytes.size): Byte {
        var crc = 0xFF
        val end = minOf(len, bytes.size)
        for (i in 0 until end) {
            crc = crc xor (bytes[i].toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 0x01 != 0) (crc ushr 1) xor 0xE0 else crc ushr 1
            }
        }
        return (0xFF - crc).toByte()
    }

    /**
     * Build a complete RFCOMM frame:
     * address | control | length | [credits if UIH with P/F=1] | [data] | fcs
     */
    private fun buildFrame(
        dlci: Int,
        control: Int,
        data: ByteArray = byteArrayOf(),
        credits: Int? = null,
        command: Boolean = true,
        pf: Boolean = false,
    ): ByteArray {
        val addr = addressField(dlci, command = command)
        val hasPf = pf || (credits != null)
        val ctrl = (((if (hasPf) 0x10 else 0x00) or (control and 0xEF)) and 0xFF).toByte()
        val len = lengthField(data.size)
        val header = byteArrayOf(addr, ctrl) + len
        val fcsByte = fcs(header, if ((control and 0xEF) == RFCOMM_UIH) 2 else header.size)
        val creditBytes = if (credits != null) byteArrayOf((credits and 0xFF).toByte()) else byteArrayOf()
        return header + creditBytes + data + fcsByte
    }

    private fun sendFrame(
        dlci: Int,
        control: Int,
        data: ByteArray = byteArrayOf(),
        credits: Int? = null,
        command: Boolean = true,
        pf: Boolean = false,
    ): Boolean = !closed && transmit(buildFrame(dlci, control, data, credits, command, pf))

    private fun mccFrame(type: Int, value: ByteArray, command: Boolean = true): ByteArray {
        val typeByte = (((type and 0x3F) shl 2) or (if (command) 0x02 else 0x00) or 0x01).toByte()
        val lenByte = (((value.size shl 1) or 0x01) and 0xFF).toByte()
        return byteArrayOf(typeByte, lenByte) + value
    }

    /** Send [data] on [dlc], fragmenting into small UIH frames with credit-based flow control. */
    fun send(dlc: Dlc, data: ByteArray): Boolean {
        val flow = dlcFlows[dlc.dlci] ?: return false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WRITE_TIMEOUT_MS)
        var offset = 0
        while (offset < data.size) {
            if (closed || activeDlcs[dlc.serverChannel] !== dlc) return false
            val limit = minOf(MAX_UIH_PAYLOAD, flow.peerFrameSize, peerMtu() - 5)
            if (limit <= 0 || !flow.takeTxCredit(deadline)) return false
            if (closed || activeDlcs[dlc.serverChannel] !== dlc) return false
            val end = minOf(offset + limit, data.size)
            if (!sendFrame(dlc.dlci, RFCOMM_UIH, data.copyOfRange(offset, end))) return false
            offset = end
        }
        return true
    }

    /** Register a handler for inbound data on [dlc]. */
    fun onData(dlc: Dlc, handler: (ByteArray) -> Unit) {
        dataHandlers[dlc.dlci] = handler
    }

    /** Withdraw only this DLC. A different service on the same ACL can still send and receive. */
    fun closeDlc(dlc: Dlc) {
        if (activeDlcs[dlc.serverChannel] !== dlc) return
        removeDlc(dlc.serverChannel, dlc.dlci)
        sendFrame(dlc.dlci, RFCOMM_DISC, pf = true)
    }

    private fun removeDlc(serverChannel: Int, dlci: Int) {
        if (activeDlcs[serverChannel]?.dlci != dlci) return
        activeDlcs.remove(serverChannel)
        dataHandlers.remove(dlci)
        dlcFlows.remove(dlci)?.release()
        onDlcClosed?.invoke(serverChannel)
    }

    fun close() {
        if (closed) return
        closed = true
        activeDlcs.values.toList().forEach { removeDlc(it.serverChannel, it.dlci) }
        dlcFlows.values.forEach { it.release() }
        dlcFlows.clear()
        dataHandlers.clear()
    }

    // ------------------------------------------------------------------
    // Inbound frame handling.
    // ------------------------------------------------------------------

    fun onRfcommFrame(payload: ByteArray) {
        if (closed || payload.size < 4) return // addr+ctrl+len+fcs minimum
        val addr = payload[0].toInt() and 0xFF
        if ((addr and 0x01) == 0) return // EA bit must be 1 for single-byte DLCI
        val dlci = (addr ushr 2) and 0x3F

        val ctrl = payload[1].toInt() and 0xFF
        val frameType = ctrl and 0xEF // mask off P/F bit 0x10
        val pf = (ctrl and 0x10) != 0

        var at = 2
        val len0 = payload[at].toInt() and 0xFF
        at += 1
        var length = len0 ushr 1
        if ((len0 and 0x01) == 0) { // 2-byte length
            if (at >= payload.size) return
            length = length or ((payload[at].toInt() and 0xFF) shl 7)
            at += 1
        }

        val headerLen = at
        val remaining = payload.size - headerLen - 1 // bytes between header and FCS
        val creditField = remaining == length + 1 && frameType == RFCOMM_UIH && pf && dlci != 0 &&
            dlcFlows[dlci]?.creditBased == true
        if (remaining != length && !creditField) {
            log("RFCOMM 帧长度无效（DLCI $dlci）")
            return
        }

        // Verify FCS (TS 07.10 section 5.2.3)
        val expectedFcs = fcs(payload, if (frameType == RFCOMM_UIH) 2 else headerLen)
        val actualFcs = payload[payload.size - 1]
        if (expectedFcs != actualFcs) {
            log("RFCOMM 帧校验失败（DLCI $dlci）")
            return
        }

        var credits: Int? = null
        if (creditField) {
            credits = payload[at].toInt() and 0xFF
            at += 1
        }

        val data = payload.copyOfRange(at, at + length)
        when (frameType) {
            RFCOMM_UA -> Unit
            RFCOMM_DM -> if (dlci != RFCOMM_DLCI_CONTROL) removeDlc(dlci ushr 1, dlci)
            RFCOMM_DISC -> {
                sendFrame(dlci, RFCOMM_UA, command = false, pf = true)
                if (dlci == RFCOMM_DLCI_CONTROL) close() else removeDlc(dlci ushr 1, dlci)
            }
            RFCOMM_SABM -> {
                val channel = dlci ushr 1
                val existing = activeDlcs[channel]
                if (dlci != RFCOMM_DLCI_CONTROL &&
                    (!sessionOpen || !isInboundDlc(dlci) || (existing == null && !canOpen(channel)))
                ) {
                    sendFrame(dlci, RFCOMM_DM, command = false, pf = true)
                    return
                }
                if (!sendFrame(dlci, RFCOMM_UA, command = false, pf = true)) return
                if (dlci == RFCOMM_DLCI_CONTROL) {
                    sessionOpen = true
                } else if (existing == null) {
                    val dlc = Dlc(channel, dlci)
                    flowFor(dlci)
                    activeDlcs[channel] = dlc
                    // Some peers wait for the modem-status exchange before sending data.
                    val modem = byteArrayOf(((dlci shl 2) or 3).toByte(), 0x8d.toByte())
                    sendFrame(RFCOMM_DLCI_CONTROL, RFCOMM_UIH, mccFrame(RFCOMM_MCC_MSC, modem))
                    onDlcOpened?.invoke(dlc)
                }
            }
            RFCOMM_UIH -> {
                if (dlci == RFCOMM_DLCI_CONTROL) {
                    if (sessionOpen) onMcc(data)
                } else {
                    val handler = dataHandlers[dlci] ?: return
                    val flow = flowFor(dlci)
                    if (credits != null) flow.addTxCredits(credits)
                    if (data.isNotEmpty()) {
                        handler(data)
                        val topUp = flow.consumeRxCredit()
                        if (topUp > 0 && sendFrame(dlci, RFCOMM_UIH, credits = topUp)) {
                            flow.creditGrantSent(topUp)
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    private fun isInboundDlc(dlci: Int): Boolean = (dlci and 1 == 0) && (dlci ushr 1 in 1..30)

    private fun onMcc(data: ByteArray) {
        if (data.size < 2) return
        val typeByte = data[0].toInt() and 0xFF
        if (typeByte and 1 == 0 || data[1].toInt() and 1 == 0) return
        val type = (typeByte ushr 2) and 0x3F
        val command = (typeByte and 0x02) != 0
        val len = (data[1].toInt() and 0xFF) ushr 1
        if (2 + len > data.size) return
        val value = data.copyOfRange(2, 2 + len)
        when (type) {
            RFCOMM_MCC_PN -> {
                if (value.size != 8) return
                val dlci = value[0].toInt() and 0x3f
                if (!command || !isInboundDlc(dlci) ||
                    (activeDlcs[dlci ushr 1] == null && !canOpen(dlci ushr 1))
                ) return
                val peerFrame = (value[4].toInt() and 0xff) or ((value[5].toInt() and 0xff) shl 8)
                if (peerFrame <= 0) return
                val mode = value[1].toInt() and 0xf0
                val creditBased = mode == 0xf0
                val flow = flowFor(dlci)
                flow.negotiate(creditBased, value[7].toInt() and 0xff, peerFrame)
                val frameSize = minOf(peerFrame, 504, peerMtu() - 5)
                val reply = value.copyOf()
                reply[1] = if (creditBased) 0xe0.toByte() else 0
                reply[4] = frameSize.toByte()
                reply[5] = (frameSize ushr 8).toByte()
                reply[7] = if (creditBased) INITIAL_CREDITS.toByte() else 0
                val response = mccFrame(RFCOMM_MCC_PN, reply, command = false)
                if (sendFrame(RFCOMM_DLCI_CONTROL, RFCOMM_UIH, response) && creditBased) {
                    flow.creditGrantSent(INITIAL_CREDITS)
                }
            }
            RFCOMM_MCC_MSC -> {
                if (command && value.size in 2..3) {
                    val dlci = (value[0].toInt() and 0xff) ushr 2
                    if (activeDlcs[dlci ushr 1]?.dlci != dlci) return
                    dlcFlows[dlci]?.onModemFlow(value[1].toInt() and 2 != 0)
                    val rsp = mccFrame(RFCOMM_MCC_MSC, value, command = false)
                    sendFrame(RFCOMM_DLCI_CONTROL, RFCOMM_UIH, rsp)
                }
            }
            else -> Unit
        }
    }
}

/** One DLC's negotiated credit and payload limits. Safe to close while a writer waits. */
internal class RfcommDlcFlow(private val initialRxCredits: Int) {
    private val lock = java.lang.Object()
    @Volatile var creditBased = false
        private set
    @Volatile var peerFrameSize = 504
        private set
    private var rxCredits = 0
    private var txCredits = 0
    private var peerPaused = false
    private var closed = false

    fun negotiate(credits: Boolean, granted: Int, peerFrame: Int) = synchronized(lock) {
        creditBased = credits
        peerFrameSize = peerFrame
        txCredits = if (credits) granted else 0
        rxCredits = 0
        lock.notifyAll()
    }

    fun addTxCredits(credits: Int) = synchronized(lock) {
        if (creditBased && !closed) {
            txCredits = (txCredits + credits).coerceAtMost(65535)
            lock.notifyAll()
        }
    }

    fun creditGrantSent(credits: Int) = synchronized(lock) {
        if (creditBased && !closed) rxCredits += credits
    }

    fun consumeRxCredit(): Int = synchronized(lock) {
        if (!creditBased || closed) return 0
        if (rxCredits > 0) rxCredits--
        if (rxCredits <= 3) initialRxCredits - rxCredits else 0
    }

    fun onModemFlow(paused: Boolean) = synchronized(lock) {
        peerPaused = paused
        lock.notifyAll()
    }

    fun takeTxCredit(deadline: Long): Boolean = synchronized(lock) {
        while (!closed && (if (creditBased) txCredits == 0 else peerPaused)) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return false
            try {
                lock.wait(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        if (closed || System.nanoTime() >= deadline) return false
        if (creditBased) txCredits--
        true
    }

    fun release() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }
}
