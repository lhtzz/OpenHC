package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.connection.PhoneUsbAttachPolicy.Route
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import kotlin.test.Test
import kotlin.test.assertEquals

class PhoneUsbAttachPolicyTest {
    @Test
    fun connectedWirelessTakesPriorityRegardlessOfUsbGrantOrWiredState() {
        for (mode in listOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING, PhoneUsbMode.NCM)) {
            for (granted in listOf(false, true)) {
                for (wiredRunning in listOf(false, true)) {
                    assertEquals(Route.KEEP_WIRELESS, PhoneUsbAttachPolicy.route(mode, granted, true, wiredRunning))
                }
            }
        }
    }

    @Test
    fun grantedNormalPhoneKeepsTheCableEntryAndNcmCanOnlyWakeAnExistingConnection() {
        fun route(mode: PhoneUsbMode, wired: Boolean, granted: Boolean = true) =
            PhoneUsbAttachPolicy.route(mode, granted, wirelessConnected = false, wiredRunning = wired)
        assertEquals(Route.OPEN_MAIN, route(PhoneUsbMode.NORMAL, false))
        assertEquals(Route.OPEN_MAIN, route(PhoneUsbMode.USB_DEBUGGING, false))
        assertEquals(Route.WAKE_WIRED, route(PhoneUsbMode.NORMAL, true))
        assertEquals(Route.WAKE_WIRED, route(PhoneUsbMode.NCM, true))
        assertEquals(Route.IGNORE, route(PhoneUsbMode.NCM, false))
        assertEquals(Route.IGNORE, route(PhoneUsbMode.NORMAL, false, granted = false))
        assertEquals(Route.IGNORE, route(PhoneUsbMode.NOT_A_PHONE, true))
        assertEquals(Route.IGNORE, route(PhoneUsbMode.UNSUPPORTED, false))
    }
}
