package io.github.gcbond.openhc.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UsbBluetoothDefaultAppTest {
    @Test
    fun grantIsLimitedToTheExactCm591UsbId() {
        // A729（0BDA:A729）等需要主机加载固件的型号已移除支持，不能再有系统默认授权入口。
        assertEquals(1, UsbBluetoothDefaultApp.Target.entries.size)
        val cm591 = UsbBluetoothDefaultApp.Target.CM591
        assertTrue(cm591.matches(0x10d7, 0xb012))
        assertFalse(cm591.matches(0x10d7, 0xb013))
        assertFalse(cm591.matches(0x0bda, 0xa729))
        assertFalse(cm591.matches(0x12d1, 0x107e))
    }
}
