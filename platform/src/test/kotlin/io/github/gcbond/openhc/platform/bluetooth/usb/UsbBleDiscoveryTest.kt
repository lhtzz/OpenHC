package io.github.gcbond.openhc.platform.bluetooth.usb

import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsbBleDiscoveryTest {
    @Test
    fun sendsBoundedPublicAddressNonConnectableAdvertisementAndStopsIt() {
        val sent = mutableListOf<Pair<Int, ByteArray>>()
        val advert = UsbBleDiscovery { opcode, params ->
            sent += opcode to params.copyOf()
            UsbBtHci.HciResult.Ok(if (opcode == 0x201c) nonConnectableSupport() else byteArrayOf(0))
        }
        // Synthetic AD data; no production device identity or pairing payload.
        val data = byteArrayOf(2, 1, 2, 3, 0x16, 0x0d, 0x18)
        assertNull(advert.start(data))
        assertNull(advert.stop())
        assertNull(advert.stop())
        assertEquals(listOf(0x201c, 0x2006, 0x2008, 0x200a, 0x200a), sent.map { it.first })
        val parameters = sent[1].second
        assertEquals(15, parameters.size)
        // 30 ms = 48 × 0.625 ms = 0x0030（小端 30 00）。原来是 200 ms（0x0140）。
        assertContentEquals(byteArrayOf(0x30, 0, 0x30, 0, 3, 0, 0), parameters.copyOfRange(0, 7))
        assertContentEquals(byteArrayOf(7, 0), parameters.copyOfRange(13, 15))
        // 广播间隔在 20 ms～10.24 s 的合法区间里，且最小间隔等于最大间隔（固定间隔）。
        assertEquals(30, UsbBluetoothSession.LE_ADVERTISING_INTERVAL_MS)
        assertContentEquals((byteArrayOf(data.size.toByte()) + data).copyOf(32), sent[2].second)
        assertContentEquals(byteArrayOf(1), sent[3].second)
        assertContentEquals(byteArrayOf(0), sent[4].second)
    }

    @Test
    fun restartStopsTheRunningAdvertisementAndStartsItAgain() {
        val enables = mutableListOf<Int>()
        val advert = UsbBleDiscovery { opcode, data ->
            when (opcode) {
                0x201c -> UsbBtHci.HciResult.Ok(nonConnectableSupport())
                0x200a -> {
                    enables += data.single().toInt()
                    UsbBtHci.HciResult.Ok(byteArrayOf(0))
                }
                else -> UsbBtHci.HciResult.Ok(byteArrayOf(0))
            }
        }
        assertNull(advert.start(byteArrayOf(2, 1, 2)))
        // 车机主动拨号断开后要重新广播：先停再开，不能因为"上一次还在发"就放弃。
        assertNull(advert.restart(byteArrayOf(2, 1, 2)))
        assertEquals(listOf(1, 0, 1), enables)
    }

    @Test
    fun unsupportedControllerOrOversizedDataNeverStartsAdvertising() {
        val sent = mutableListOf<Int>()
        val advert = UsbBleDiscovery { opcode, _ ->
            sent += opcode
            UsbBtHci.HciResult.Ok(ByteArray(9))
        }
        assertNotNull(advert.start(ByteArray(32)))
        assertTrue(sent.isEmpty())
        assertNotNull(advert.start(byteArrayOf(2, 1, 2)))
        assertNull(advert.stop())
        assertEquals(listOf(0x201c), sent)
    }

    @Test
    fun timeoutOnEnableAttemptsDisableAndCloseCanRetryIt() {
        val enables = mutableListOf<Int>()
        val advert = UsbBleDiscovery { opcode, data ->
            when (opcode) {
                0x201c -> UsbBtHci.HciResult.Ok(nonConnectableSupport())
                0x200a -> {
                    enables += data.single().toInt()
                    if (enables.size < 3) UsbBtHci.HciResult.Failed("synthetic timeout")
                    else UsbBtHci.HciResult.Ok(byteArrayOf(0))
                }
                else -> UsbBtHci.HciResult.Ok(byteArrayOf(0))
            }
        }
        assertTrue(assertNotNull(advert.start(byteArrayOf(2, 1, 2))).contains("停止确认失败"))
        assertNull(advert.stop())
        assertEquals(listOf(1, 0, 0), enables)
    }

    private fun nonConnectableSupport() = ByteArray(9).apply { this[1] = 1 }
}
