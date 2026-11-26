/*
 * SPDX-License-Identifier: GPL-3.0-only
 * From DiPlay-API17 wireless-v0.1.104 (90f31f093519765689c7b2d3dc8a62f7e9df37d7),
 * based on the DiPlay-Legacy-Nissan USB Bluetooth stack. Adapted for OpenHC.
 */
package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.L2CAP_CID_SIGNALING
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.L2CAP_CMD_CONFIG_REQ
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.L2CAP_CMD_CONFIG_RSP
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.L2CAP_CMD_CONNECTION_REQ
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.L2CAP_CMD_CONNECTION_RSP
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.L2CAP_CMD_DISCONNECTION_REQ
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.L2CAP_CMD_DISCONNECTION_RSP
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.L2CAP_CONN_SUCCESS
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.encodeL2cap
import io.github.gcbond.openhc.platform.bluetooth.usb.HciProtocol.parseL2cap
import java.util.concurrent.ConcurrentHashMap

/** Inbound BR/EDR basic-mode L2CAP. The USB worker owns signaling; RFCOMM writers may call [send]. */
internal class L2capLayer(
    private val aclHandle: Int,
    private val transmitAcl: (Int, ByteArray) -> Boolean,
    private val log: (String) -> Unit = {},
) {
    /** An established L2CAP channel. */
    data class Channel(
        /** Our local CID (source). */
        val localCid: Int,
        /** Peer's CID (destination). */
        val remoteCid: Int,
        val psm: Int,
    ) {
        @Volatile var peerMtu: Int = DEFAULT_MTU
            internal set
    }

    companion object {
        private const val DEFAULT_MTU = 672
        private const val MIN_MTU = 48
        private const val COMMAND_REJECT = 0x01
        private const val INFORMATION_REQUEST = 0x0A
        private const val INFORMATION_RESPONSE = 0x0B
        private const val SIGNAL_ID_START = 1
        private const val MIN_DYNAMIC_CID = 0x0040
        private const val MAX_CHANNELS = 8
        private const val MAX_INBOUND_PAYLOAD = DEFAULT_MTU
    }

    private var nextSignalId = SIGNAL_ID_START
    private var nextCid = MIN_DYNAMIC_CID

    /** local CID -> Channel, for established channels. */
    private val channels = ConcurrentHashMap<Int, Channel>()

    private class Configuration(var continuationRequests: Int = 0)
    private val configurations = HashMap<Int, Configuration>()
    private val configRequests = HashMap<Int, Int>()
    private val closeHandlers = HashMap<Int, () -> Unit>()

    /** Incoming data callbacks per local CID. */
    private val dataHandlers = HashMap<Int, (ByteArray) -> Unit>()

    /** PSM -> Inbound connection factory: (Channel) -> ((ByteArray) -> Unit) */
    private val services = HashMap<Int, (Channel) -> ((ByteArray) -> Unit)>()

    fun registerService(psm: Int, serviceFactory: (Channel) -> ((ByteArray) -> Unit)) {
        services[psm] = serviceFactory
    }

    @Volatile private var closed = false

    private fun nextSignalId(): Int {
        val id = nextSignalId
        nextSignalId = if (id == 255) SIGNAL_ID_START else id + 1
        return id
    }

    private fun allocCid(): Int {
        while (true) {
            val cid = nextCid
            nextCid = if (cid == 0xffff) MIN_DYNAMIC_CID else cid + 1
            if (!channels.containsKey(cid)) return cid
        }
    }

    private fun u16le(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value ushr 8) and 0xFF).toByte())

    private fun readU16(data: ByteArray, at: Int): Int? {
        if (at + 1 >= data.size) return null
        return (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)
    }

    private fun requestConfig(channel: Channel): Boolean {
        if (closed) return false
        val signalId = nextSignalId()
        configRequests[signalId] = channel.localCid
        if (signal(L2CAP_CMD_CONFIG_REQ, signalId, u16le(channel.remoteCid) + u16le(0))) return true
        configRequests.remove(signalId)
        return false
    }

    private fun signal(code: Int, identifier: Int, params: ByteArray): Boolean =
        transmitAcl(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING,
            byteArrayOf(code.toByte(), identifier.toByte()) + u16le(params.size) + params))

    /** Send a single L2CAP PDU; UsbBtHci splits it at the negotiated ACL packet size. */
    fun send(channel: Channel, payload: ByteArray): Boolean {
        if (closed || payload.size > channel.peerMtu || channels[channel.localCid] !== channel) return false
        return transmitAcl(aclHandle, encodeL2cap(channel.remoteCid, payload))
    }

    private var incomingPdu: ByteArray? = null
    private var incomingLength = 0

    /** Reassemble HCI ACL continuation fragments before decoding the L2CAP header. */
    fun onAclData(acl: HciProtocol.AclPacket) {
        if (closed || acl.handle != aclHandle || acl.flags and 0x0c != 0) return
        val data = acl.data
        if ((acl.flags and 3) == 1) {
            val previous = incomingPdu ?: return
            if (data.size > previous.size - incomingLength) {
                incomingPdu = null
                return
            }
            data.copyInto(previous, incomingLength)
            incomingLength += data.size
            if (incomingLength == previous.size) {
                incomingPdu = null
                onAclData(previous)
            }
            return
        }
        incomingPdu = null
        val payloadLength = readU16(data, 0) ?: return
        if (payloadLength > MAX_INBOUND_PAYLOAD) return
        val expected = payloadLength + 4
        if (data.size == expected) {
            onAclData(data)
        } else if (data.size in 4 until expected) {
            incomingPdu = ByteArray(expected).also { data.copyInto(it) }
            incomingLength = data.size
        }
    }

    /** Run when the bearer is removed, including loss of the underlying ACL. */
    fun onClose(channel: Channel, handler: () -> Unit) {
        closeHandlers[channel.localCid] = handler
    }

    /**
     * Handle one reassembled L2CAP PDU from the ACL receive loop.
     * Call this for every [HciProtocol.AclPacket] whose handle matches.
     */
    private fun onAclData(aclData: ByteArray) {
        val packet = parseL2cap(aclData) ?: run {
            log("L2CAP 帧长度无效（${aclData.size} 字节）")
            return
        }
        if (packet.cid == L2CAP_CID_SIGNALING) {
            onSignaling(packet.payload)
            return
        }
        val handler = dataHandlers[packet.cid]
        if (handler != null) {
            handler(packet.payload)
        } else {
            log("L2CAP 收到未分配的 CID 0x${packet.cid.toString(16)}")
        }
    }

    private fun onSignaling(payload: ByteArray) {
        var at = 0
        while (at + 4 <= payload.size) {
            val code = payload[at].toInt() and 0xFF
            val id = payload[at + 1].toInt() and 0xFF
            val len = readU16(payload, at + 2) ?: return
            if (at + 4 + len > payload.size) {
                log("L2CAP 信令长度无效")
                return
            }
            val data = payload.copyOfRange(at + 4, at + 4 + len)
            when (code) {
                L2CAP_CMD_CONNECTION_REQ -> onConnectionRequest(id, data)
                L2CAP_CMD_CONFIG_REQ -> onConfigRequest(id, data)
                L2CAP_CMD_CONFIG_RSP -> onConfigResponse(id, data)
                L2CAP_CMD_DISCONNECTION_REQ -> onDisconnectionRequest(id, data)
                L2CAP_CMD_DISCONNECTION_RSP, INFORMATION_RESPONSE, 0x09 -> Unit
                0x08 -> signal(0x09, id, data)
                INFORMATION_REQUEST -> onInformationRequest(id, data)
                COMMAND_REJECT -> onCommandReject(id)
                else -> signal(COMMAND_REJECT, id, u16le(0))
            }
            at += 4 + len
        }
    }

    private fun onConnectionRequest(id: Int, data: ByteArray) {
        if (data.size < 4) return
        val psm = readU16(data, 0) ?: return
        val scid = readU16(data, 2) ?: return
        val factory = services[psm]
        if (scid < MIN_DYNAMIC_CID || channels.values.any { it.remoteCid == scid }) {
            signal(COMMAND_REJECT, id, u16le(2) + u16le(0) + u16le(scid))
            return
        }
        if (factory == null || channels.size >= MAX_CHANNELS) {
            val result = if (factory == null) 0x0002 else 0x0004
            val rsp = byteArrayOf(
                L2CAP_CMD_CONNECTION_RSP.toByte(),
                id.toByte(),
                0x08, 0x00,
            ) + u16le(0) + u16le(scid) + u16le(result) + u16le(0)
            transmitAcl(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, rsp))
            log("L2CAP 拒绝 PSM 0x${psm.toString(16)}（状态 $result）")
            return
        }

        val localCid = allocCid()
        val channel = Channel(localCid = localCid, remoteCid = scid, psm = psm)
        channels[localCid] = channel
        configurations[localCid] = Configuration()
        val handler = factory(channel)
        dataHandlers[localCid] = handler

        // Respond with Success: result = 0x0000, status = 0x0000
        val rsp = byteArrayOf(
            L2CAP_CMD_CONNECTION_RSP.toByte(),
            id.toByte(),
            0x08, 0x00,
        ) + u16le(localCid) + u16le(scid) + u16le(L2CAP_CONN_SUCCESS) + u16le(0)
        if (!transmitAcl(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, rsp)) || !requestConfig(channel)) {
            removeChannel(localCid)
        }

    }

    private fun onConfigRequest(id: Int, data: ByteArray) {
        val cid = readU16(data, 0) ?: return
        val flags = readU16(data, 2) ?: return
        val channel = channels[cid] ?: run {
            signal(COMMAND_REJECT, id, u16le(2) + u16le(cid) + u16le(0))
            return
        }
        var offset = 4
        while (offset < data.size) {
            if (offset + 2 > data.size) return
            val type = data[offset].toInt() and 0xff
            val size = data[offset + 1].toInt() and 0xff
            val end = offset + 2 + size
            if (end > data.size) return
            if (type and 0x7f == 1 && size == 2) {
                val requested = readU16(data, offset + 2) ?: return
                if (requested < MIN_MTU) {
                    val minimum = byteArrayOf(1, 2) + u16le(MIN_MTU)
                    signal(L2CAP_CMD_CONFIG_RSP, id, u16le(channel.remoteCid) + u16le(flags and 1) + u16le(1) + minimum)
                    return
                }
                channel.peerMtu = requested
            } else if (type and 0x7f == 2 && size == 2) {
                // Reliable RFCOMM keeps the default infinite flush timeout.
                if (readU16(data, offset + 2) != 0xffff) {
                    val infiniteTimeout = byteArrayOf(2, 2, 0xff.toByte(), 0xff.toByte())
                    signal(L2CAP_CMD_CONFIG_RSP, id, u16le(channel.remoteCid) + u16le(flags and 1) + u16le(1) + infiniteTimeout)
                    return
                }
            } else if (type and 0x80 == 0) {
                val option = data.copyOfRange(offset, end)
                signal(L2CAP_CMD_CONFIG_RSP, id, u16le(channel.remoteCid) + u16le(flags and 1) + u16le(3) + option)
                return
            }
            offset = end
        }
        signal(L2CAP_CMD_CONFIG_RSP, id, u16le(channel.remoteCid) + u16le(flags and 1) + u16le(0))
    }

    private fun onConfigResponse(id: Int, data: ByteArray) {
        val cid = configRequests[id] ?: return
        if (readU16(data, 0) != cid) return
        val flags = readU16(data, 2) ?: return
        val result = readU16(data, 4) ?: return
        val state = configurations[cid] ?: return
        if (result == 4) return // A final response with the same identifier follows.
        configRequests.remove(id)
        if (result == 0 && flags and 1 != 0) {
            val channel = channels[cid] ?: return
            if (++state.continuationRequests <= 4 && requestConfig(channel)) return
        } else if (result == 0) {
            return
        }
        channels[cid]?.let(::disconnect)
    }

    private fun onInformationRequest(id: Int, data: ByteArray) {
        val type = readU16(data, 0) ?: return
        val answer = when (type) {
            2 -> byteArrayOf(0x80.toByte(), 0, 0, 0) // Fixed Channels supported.
            3 -> byteArrayOf(2, 0, 0, 0, 0, 0, 0, 0) // BR/EDR signaling only.
            else -> null
        }
        signal(INFORMATION_RESPONSE, id, u16le(type) + u16le(if (answer == null) 1 else 0) + (answer ?: byteArrayOf()))
    }

    private fun onCommandReject(id: Int) {
        val cid = configRequests.remove(id) ?: return
        channels[cid]?.let(::disconnect)
    }

    private fun onDisconnectionRequest(id: Int, data: ByteArray) {
        if (data.size < 4) return
        val dcid = readU16(data, 0) ?: return
        val scid = readU16(data, 2) ?: return
        val channel = channels[dcid]
        if (channel == null || channel.remoteCid != scid) {
            signal(COMMAND_REJECT, id, u16le(2) + u16le(dcid) + u16le(scid))
            return
        }
        val rsp = byteArrayOf(
            L2CAP_CMD_DISCONNECTION_RSP.toByte(),
            id.toByte(),
            0x04, 0x00,
        ) + u16le(dcid) + u16le(scid)
        transmitAcl(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, rsp))
        removeChannel(dcid)
    }

    private fun disconnect(channel: Channel) {
        val signalId = nextSignalId()
        val req = byteArrayOf(
            L2CAP_CMD_DISCONNECTION_REQ.toByte(),
            signalId.toByte(),
            0x04, 0x00,
        ) + u16le(channel.remoteCid) + u16le(channel.localCid)
        transmitAcl(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, req))
        removeChannel(channel.localCid)
    }

    private fun removeChannel(cid: Int) {
        channels.remove(cid)
        configurations.remove(cid)
        dataHandlers.remove(cid)
        val requests = configRequests.entries.iterator()
        while (requests.hasNext()) {
            if (requests.next().value == cid) requests.remove()
        }
        closeHandlers.remove(cid)?.invoke()
    }

    fun close() {
        if (closed) return
        closed = true
        channels.keys.toList().forEach(::removeChannel)
        services.clear()
    }
}
