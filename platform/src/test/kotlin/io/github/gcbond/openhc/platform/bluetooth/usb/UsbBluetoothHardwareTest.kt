package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.platform.usb.HuaweiPhone
import io.github.gcbond.openhc.platform.usb.UsbDeviceDescription
import io.github.gcbond.openhc.platform.usb.UsbEndpointDescription
import io.github.gcbond.openhc.platform.usb.UsbInterfaceDescription
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsbBluetoothHardwareTest {
    private val event = UsbEndpointDescription(0, 0x81, UsbEndpointDescription.TYPE_INTERRUPT, 16)
    private val aclIn = UsbEndpointDescription(1, 0x82, UsbEndpointDescription.TYPE_BULK, 64)
    private val aclOut = UsbEndpointDescription(2, 0x02, UsbEndpointDescription.TYPE_BULK, 64)
    private val hci = UsbInterfaceDescription(0, 0, 0, 0xe0, 1, 1, listOf(event, aclIn, aclOut))
    private val unknown = UsbDeviceDescription(0x1234, 0x5678, 0, listOf(hci))

    @Test
    fun standardBluetoothInterfaceIsDetectedIndependentlyOfVendorId() {
        val profile = assertNotNull(UsbBluetoothHardware.classify(unknown))
        assertFalse(profile.knownCm591)
        val pipes = profile.pipes.single()
        assertEquals(hci, pipes.control)
        assertEquals(event, pipes.eventIn)
        assertEquals(aclIn, pipes.aclIn)
        assertEquals(aclOut, pipes.aclOut)
    }

    @Test
    fun standardDeviceDescriptorCanDescribeAnUnclassifiedPrimaryInterface() {
        val unclassified = hci.copy(interfaceClass = 0, interfaceSubclass = 0, interfaceProtocol = 0)
        val device = unknown.copy(deviceClass = 0xe0, deviceSubclass = 1, deviceProtocol = 1, interfaces = listOf(unclassified))
        assertNotNull(UsbBluetoothHardware.classify(device))
        assertNull(UsbBluetoothHardware.classify(device.copy(deviceProtocol = 0)))
        assertNull(UsbBluetoothHardware.classify(device.copy(interfaces = listOf(unclassified.copy(interfaceClass = 0xff)))))
    }

    @Test
    fun noPhoneOrUnmarkedDeviceIsAcceptedByEndpointShapeAlone() {
        for (vendor in listOf(HuaweiPhone.VENDOR_HUAWEI, HuaweiPhone.VENDOR_HONOR)) {
            assertNull(UsbBluetoothHardware.classify(unknown.copy(vendorId = vendor, productId = 0x107e)))
        }
        assertNull(UsbBluetoothHardware.classify(unknown.copy(interfaces = listOf(hci.copy(interfaceClass = 0xff)))))
        assertNull(UsbBluetoothHardware.classify(unknown.copy(interfaces = listOf(hci.copy(interfaceProtocol = 2)))))
        assertNull(UsbBluetoothHardware.classify(unknown.copy(interfaces = listOf(hci.copy(interfaceSubclass = 2)))))
    }

    @Test
    fun genericClaimRequiresOnePrimaryDefaultInterfaceAndUnambiguousPipes() {
        for (bad in listOf(
            hci.copy(id = 2), hci.copy(alternateSetting = 1),
            hci.copy(endpoints = listOf(event, aclIn)),
            hci.copy(endpoints = listOf(event, aclIn.copy(address = event.address), aclOut)),
            hci.copy(endpoints = listOf(event, aclIn, aclOut.copy(address = 0))),
            hci.copy(endpoints = listOf(event, aclIn, aclOut.copy(address = 0x83))),
            hci.copy(endpoints = listOf(event, aclIn.copy(maxPacketSize = 0), aclOut)),
        )) assertNull(UsbBluetoothHardware.classify(unknown.copy(interfaces = listOf(bad))))
        assertNull(UsbBluetoothHardware.classify(unknown.copy(interfaces = listOf(hci, hci.copy(index = 1)))))
    }

    @Test
    fun cm591KeepsItsVendorFallbackAndWinsOverGenericCandidates() {
        val vendorInterface = hci.copy(interfaceClass = 0xff)
        val known = unknown.copy(vendorId = 0x10d7, productId = 0xb012, interfaces = listOf(vendorInterface, hci.copy(index = 1)))
        val cm591 = assertNotNull(UsbBluetoothHardware.classify(known))
        assertTrue(cm591.knownCm591)
        assertEquals(listOf(1, 0), cm591.pipes.map { it.control.index })
        assertNull(UsbBluetoothHardware.classify(known.copy(productId = 0xb013, interfaces = listOf(vendorInterface))))
        val generic = assertNotNull(UsbBluetoothHardware.classify(unknown))
        assertEquals(listOf(cm591), UsbBluetoothHardware.preferred(listOf(generic, cm591)) { it })
        assertEquals(2, UsbBluetoothHardware.preferred(listOf(generic, generic)) { it }.size)
        assertEquals(2, UsbBluetoothHardware.preferred(listOf(cm591, generic, cm591)) { it }.size)
    }

    @Test
    fun hciCapabilityReplySeparatesClassicPairingFromBleOnly() {
        val reply = ByteArray(9).apply { this[5] = 0x40; this[7] = 0x08 }
        assertEquals(HciProtocol.ClassicPairing.CLASSIC_WITH_SSP, HciProtocol.classicPairing(reply))
        reply[5] = 0 // Classic-only with SSP also qualifies; LE is not required.
        assertEquals(HciProtocol.ClassicPairing.CLASSIC_WITH_SSP, HciProtocol.classicPairing(reply))
        reply[5] = 0x60
        assertEquals(HciProtocol.ClassicPairing.LE_ONLY, HciProtocol.classicPairing(reply))
        reply[5] = 0
        reply[7] = 0
        assertEquals(HciProtocol.ClassicPairing.NO_SSP, HciProtocol.classicPairing(reply))
        assertNull(HciProtocol.classicPairing(reply.copyOf(8)))
        assertNull(HciProtocol.classicPairing(reply.copyOf(10)))
        reply[0] = 1
        assertNull(HciProtocol.classicPairing(reply))
    }
}
