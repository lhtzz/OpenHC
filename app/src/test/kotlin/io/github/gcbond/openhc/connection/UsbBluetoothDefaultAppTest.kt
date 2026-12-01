package io.github.gcbond.openhc.connection

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class UsbBluetoothDefaultAppTest {
    @Test
    fun grantsAreSeparateAndLimitedToTheExactUsbIds() {
        val a729 = UsbBluetoothDefaultApp.Target.A729
        val cm591 = UsbBluetoothDefaultApp.Target.CM591
        assertNotEquals(a729.activity, cm591.activity)
        assertTrue(a729.matches(0x0bda, 0xa729))
        assertTrue(cm591.matches(0x10d7, 0xb012))
        assertFalse(a729.matches(0x10d7, 0xb012))
        assertFalse(cm591.matches(0x0bda, 0xa729))
        assertFalse(cm591.matches(0x10d7, 0xb013))
        assertFalse(cm591.matches(0x12d1, 0x107e))
    }
}
