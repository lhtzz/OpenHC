package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.platform.bluetooth.RfcommEvents
import org.junit.Test
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsbBluetoothTransportTest {
    @Test
    fun scanReadbackDistinguishesOnlyValidSuccessReplies() {
        for (mode in 0..3) assertEquals(mode, HciProtocol.parseScanEnable(bytes(0, mode)))
        assertNull(HciProtocol.parseScanEnable(bytes(0)))
        assertNull(HciProtocol.parseScanEnable(bytes(0, 3, 0)))
        assertNull(HciProtocol.parseScanEnable(bytes(0, 0xff)))
        assertNull(HciProtocol.parseScanEnable(bytes(0x0c, 3)))
    }

    @Test
    fun waitingHintIsOneShotAndOnlyReportsLackOfAclRequests() {
        val messages = mutableListOf<String>()
        val trace = UsbBluetoothTrace { messages += it }
        trace.listening(100)
        trace.connectionRequest(0) // SCO cannot establish the HiCar control channel.
        trace.tick(20_099)
        assertEquals(1, messages.size)
        trace.tick(20_100)
        trace.tick(40_100)
        assertEquals(2, messages.size)
        assertTrue(messages.last().contains("未观察到 HCI ACL 接入请求"))

        trace.listening(50_000)
        trace.connectionRequest(1)
        trace.tick(70_000)
        assertEquals(3, messages.size)
        assertTrue(messages.last().contains("收到 BR/EDR 接入请求"))

        trace.listening(80_000)
        trace.noLongerListening()
        trace.tick(100_000)
        assertEquals(3, messages.size)
    }

    @Test
    fun repeatedHciRequestsCannotFloodLogOrHideFollowingStages() {
        val messages = mutableListOf<String>()
        val trace = UsbBluetoothTrace { messages += it }
        repeat(50) { trace.connectionRequest(1) }
        assertEquals(3, messages.size)
        trace.note(UsbBluetoothTrace.Stage.ACL, "ACL established")
        assertEquals("ACL established", messages.last())
    }

    @Test
    fun readsControllerAddressAndReassemblesUsbPacketsWithoutWaitingForAZlp() {
        val result = bytes(0, 0x91, 0x82, 0x73, 0x64, 0x55, 0x10)
        assertEquals("10:55:64:73:82:91", HciProtocol.parseBdAddr(result))
        assertNull(HciProtocol.parseBdAddr(result.copyOf(6)))
        val frame = HciProtocol.encodeAcl(0x22, ByteArray(124) { it.toByte() })
        val assembler = HciUsbFrameAssembler(isAcl = true)
        assertTrue(assembler.push(frame.copyOfRange(0, 64), 64, false).isEmpty())
        assertContentEquals(frame, assembler.push(frame.copyOfRange(64, 128), 64, false).single())
        assertTrue(assembler.push(frame.copyOfRange(0, 13), 13, true).isEmpty())
        val next = HciProtocol.encodeAcl(0x23, bytes(3, 2, 1))
        assertContentEquals(next, assembler.push(next, next.size, true).single())
    }

    @Test
    fun hciCommandCompletionDoesNotConsumeAclConnectionEvents() {
        val input = LinkedBlockingQueue<HciProtocol.HciEvent>()
        val connected = HciProtocol.HciEvent(HciProtocol.EVT_CONNECTION_COMPLETE, bytes(0, 9, 0, 1, 2, 3, 4, 5, 6, 1, 0))
        HciEventDispatcher(
            readEvent = { timeout -> input.poll(timeout.toLong(), TimeUnit.MILLISECONDS) },
            writeCommand = { packet, _ ->
                input.add(connected)
                val opcode = HciProtocol.OP_ACCEPT_CONNECTION_REQUEST
                input.add(HciProtocol.HciEvent(HciProtocol.EVT_COMMAND_STATUS, bytes(0, 1, opcode, opcode ushr 8)))
                packet.size
            },
        ).use { hci ->
            val accepted = hci.sendCommand(HciProtocol.OP_ACCEPT_CONNECTION_REQUEST, ByteArray(7), 1_000)
            assertContentEquals(bytes(0), accepted.getOrThrow())
            assertEquals(connected, hci.pollEvent(100))
        }
    }

    @Test
    fun sdpAdvertisesLiveServiceRecordsAndDistinctChannels() {
        val control = SdpCodec.baseUuid(0xfe35)
        val auth = UUID(0x01234567_89ab_cdefL, 0x01234567_89ab_cdeeL)
        val records = mutableListOf(SdpCodec.rfcommRecord(0x10000, control, 1, "Control"))
        val sdp = SdpServer { records.toList() }
        assertEquals(1, findRfcommChannel(sdp, control))
        assertNull(findRfcommChannel(sdp, auth))
        records += SdpCodec.rfcommRecord(0x10001, auth, 2, "Auth")
        assertEquals(1, findRfcommChannel(sdp, control))
        assertEquals(2, findRfcommChannel(sdp, auth))
        records.removeAt(0)
        assertNull(findRfcommChannel(sdp, control))
        assertEquals(2, findRfcommChannel(sdp, auth))
    }

    @Test
    fun controlAndAuthCanShareOneL2capBearerAndCloseIndependently() {
        val sent = mutableListOf<ByteArray>()
        val l2cap = L2capLayer(9, { handle, packet ->
            assertEquals(9, handle)
            sent += packet
            true
        })
        lateinit var mux: RfcommLayer
        lateinit var channel: L2capLayer.Channel
        val opened = mutableMapOf<Int, RfcommLayer.Dlc>()
        val received = mutableListOf<Pair<Int, Int>>()
        val closed = mutableListOf<Int>()
        val listeners = mutableSetOf(1)
        l2cap.registerService(HciProtocol.L2CAP_PSM_RFCOMM) { bearer ->
            channel = bearer
            mux = RfcommLayer({ l2cap.send(bearer, it) }, { bearer.peerMtu }, { it in listeners })
            mux.onDlcOpened = { dlc ->
                opened[dlc.serverChannel] = dlc
                mux.onData(dlc) { data -> received += dlc.serverChannel to (data.single().toInt() and 255) }
            }
            mux.onDlcClosed = { closed += it }
            l2cap.onClose(bearer, mux::close)
            mux::onRfcommFrame
        }

        l2cap.push(HciProtocol.L2CAP_CID_SIGNALING, bytes(2, 1, 4, 0, 3, 0, 0x41, 0))
        val reply = assertNotNull(HciProtocol.parseL2cap(sent.first())).payload
        assertEquals(3, reply[0].toInt())
        assertEquals(0, reply[8].toInt())
        l2cap.push(channel.localCid, rfcomm(0, HciProtocol.RFCOMM_SABM))
        l2cap.push(channel.localCid, rfcomm(4, HciProtocol.RFCOMM_SABM)) // auth not yet listening
        assertTrue(opened.isEmpty())
        assertEquals(HciProtocol.RFCOMM_DM, rfcommType(sent.last()))
        l2cap.push(channel.localCid, rfcomm(2, HciProtocol.RFCOMM_SABM))
        listeners += 2
        l2cap.push(channel.localCid, rfcomm(4, HciProtocol.RFCOMM_SABM))
        assertEquals(setOf(1, 2), opened.keys)
        assertEquals(HciProtocol.RFCOMM_UIH, rfcommType(sent.last())) // MCC modem status

        listeners.clear() // remove advertisements, keep both accepted DLCs
        l2cap.push(channel.localCid, rfcomm(2, HciProtocol.RFCOMM_UIH, bytes(17)))
        val fragmented = HciProtocol.encodeL2cap(channel.localCid, rfcomm(4, HciProtocol.RFCOMM_UIH, bytes(99)))
        l2cap.onAclData(HciProtocol.AclPacket(9, 2, fragmented.copyOfRange(0, 6)))
        l2cap.onAclData(HciProtocol.AclPacket(9, 1, fragmented.copyOfRange(6, fragmented.size)))
        assertEquals(listOf(1 to 17, 2 to 99), received)

        mux.closeDlc(opened.getValue(2))
        assertEquals(HciProtocol.RFCOMM_DISC, rfcommType(sent.last()))
        assertEquals(listOf(2), closed)
        assertFalse(mux.send(opened.getValue(2), bytes(5)))
        assertTrue(mux.send(opened.getValue(1), bytes(5)))
        l2cap.close()
        assertEquals(listOf(2, 1), closed)
        assertFalse(mux.send(opened.getValue(1), bytes(5)))
    }

    @Test
    fun endpointDoesNotDeliverPhoneBytesBeforeLinkEncryption() {
        val events = mutableListOf<String>()
        val address = "10:55:64:73:82:91"
        val endpoint = UsbRfcommEndpoint(
            "Control", UUID(0, 1), object : RfcommEvents {
                override fun onListening(channel: Int) { events += "listen:$channel" }
                override fun onListenFailed(message: String) = error(message)
                override fun onAccepted(remoteAddress: String) { events += "accept:$remoteAddress" }
                override fun onData(data: ByteArray) { events += "data:${data.single()}" }
                override fun onClosed() { events += "closed" }
                override fun onConnectionError(message: String) = error(message)
            },
            post = { it() }, postDelayed = { _, block -> block() },
            open = { it.register(1, 0x10000); it.listening() }, retire = {},
        )
        val mux = RfcommLayer({ true }, { 672 }, { endpoint.canAccept() })
        mux.onDlcOpened = { endpoint.accept(address, mux, it, encrypted = false) }
        mux.onDlcClosed = { endpoint.peerClosed(mux) }
        try {
            endpoint.start()
            mux.onRfcommFrame(rfcomm(0, HciProtocol.RFCOMM_SABM))
            mux.onRfcommFrame(rfcomm(2, HciProtocol.RFCOMM_SABM))
            mux.onRfcommFrame(rfcomm(2, HciProtocol.RFCOMM_UIH, bytes(19)))
            endpoint.deliver("20:55:64:73:82:91")
            assertEquals(listOf("listen:1"), events)
            endpoint.deliver(address)
            endpoint.closeListener()
            assertNull(endpoint.serviceRecord())
            assertFalse(endpoint.canAccept())
            mux.onRfcommFrame(rfcomm(2, HciProtocol.RFCOMM_UIH, bytes(20)))
            mux.onRfcommFrame(rfcomm(2, HciProtocol.RFCOMM_DISC))
            assertTrue(endpoint.released)
            assertEquals(listOf("listen:1", "accept:$address", "data:19", "data:20", "closed"), events)
        } finally {
            endpoint.dispose()
            mux.close()
        }
    }

    private fun findRfcommChannel(sdp: SdpServer, uuid: UUID): Int? {
        val pattern = DataElement.Sequence(DataElement.Uuid.of128(uuid)).encode()
        val attrs = DataElement.Sequence(DataElement.UInt(2, SdpCodec.ATTR_PROTOCOL_DESCRIPTOR_LIST.toLong())).encode()
        val params = pattern + bytes(0, 200) + attrs + bytes(0)
        val response = sdp.handle(bytes(6, 0, 1, 0, params.size) + params, 672)
        assertEquals(7, response[0].toInt())
        val records = SdpCodec.decode(response, 7).first as DataElement.Sequence
        val record = records.items.singleOrNull() as? DataElement.Sequence ?: return null
        val descriptors = record.items[1] as DataElement.Sequence
        val rfcomm = descriptors.items[1] as DataElement.Sequence
        return (rfcomm.items[1] as DataElement.UInt).value.toInt()
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun L2capLayer.push(cid: Int, packet: ByteArray) = onAclData(HciProtocol.AclPacket(9, 2, HciProtocol.encodeL2cap(cid, packet)))

    private fun rfcommType(packet: ByteArray) = assertNotNull(HciProtocol.parseL2cap(packet)).payload[1].toInt() and 0xef

    private fun rfcomm(dlci: Int, type: Int, data: ByteArray = byteArrayOf()): ByteArray {
        val uih = type == HciProtocol.RFCOMM_UIH
        val header = bytes((dlci shl 2) or 3, if (uih) type else type or 0x10, (data.size shl 1) or 1)
        var crc = 0xff
        for (b in header.take(if (uih) 2 else 3)) {
            crc = crc xor (b.toInt() and 255)
            repeat(8) { crc = (crc ushr 1) xor (if (crc and 1 == 1) 0xe0 else 0) }
        }
        return header + data + bytes(255 - crc)
    }
}
