package io.github.gcbond.openhc.wireless

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WirelessPhoneArrivalTest {
    @Test
    fun `Bluetooth contact before the UI update protects the session`() {
        val arrival = WirelessPhoneArrival()
        arrival.onConnected()

        assertFalse(arrival.tryYield())
        assertTrue(arrival.phoneConnected)
    }

    @Test
    fun `cable taking the wait wins over a phone arriving during teardown`() {
        val arrival = WirelessPhoneArrival()
        assertTrue(arrival.tryYield())
        arrival.onConnected()

        assertFalse(arrival.phoneConnected)
        assertFalse(arrival.tryYield())
    }
}
