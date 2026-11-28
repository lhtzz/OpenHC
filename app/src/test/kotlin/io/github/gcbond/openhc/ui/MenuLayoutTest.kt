package io.github.gcbond.openhc.ui

import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.wireless.WirelessPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MenuLayoutTest {
    @Test
    fun `car landscape has the settings rail and side by side scan`() {
        val layout = MenuLayout(800f, 440f)
        assertTrue(layout.settingsRail)
        assertTrue(layout.homeColumns)
        assertTrue(layout.compact)
        assertEquals(260f, layout.qrSize())
        assertTrue(layout.railWidth + layout.gap < layout.contentWidth)
    }

    @Test
    fun `a denser 800 pixel display or portrait uses one column`() {
        val landscape = MenuLayout(800f / 1.5f, 480f / 1.5f)
        assertFalse(landscape.settingsRail)
        assertFalse(landscape.homeColumns)
        assertTrue(landscape.qrSize() < QrPinLayout.MAX_QR)
        val portrait = MenuLayout(320f, 640f)
        assertFalse(portrait.settingsRail)
        assertFalse(portrait.homeColumns)
        assertTrue(portrait.qrSize() <= portrait.cardWidth)
    }

    @Test
    fun `a short screen shrinks the QR but does not exceed its column width`() {
        val low = MenuLayout(800f, 250f)
        assertTrue(low.homeColumns)
        assertTrue(low.qrSize() in QrPinLayout.FLOOR_QR..100f)
        val veryNarrow = MenuLayout(100f, 240f)
        assertTrue(veryNarrow.qrSize() in 1f..veryNarrow.cardWidth)
    }

    @Test
    fun `top bar centers the theme control only when its sides have room`() {
        assertEquals(ThemePlacement.CENTER, MenuLayout(776f, 400f).themePlacement)
        assertEquals(ThemePlacement.INLINE, MenuLayout(775f, 400f).themePlacement)
        assertEquals(ThemePlacement.INLINE, MenuLayout(320f, 480f).themePlacement)
        assertEquals(ThemePlacement.SECOND_ROW, MenuLayout(280f, 320f).themePlacement)
    }
}

class HomeCardPolicyTest {
    @Test
    fun `select the idle scan or active wireless card`() {
        assertEquals(HomeCard.IDLE, HomeCardPolicy.select(Phase.IDLE, WirelessPhase.IDLE, false, false))
        assertEquals(HomeCard.SCAN, HomeCardPolicy.select(Phase.IDLE, WirelessPhase.WAITING_FOR_SCAN, true, true))
        assertEquals(HomeCard.WIRELESS, HomeCardPolicy.select(Phase.IDLE, WirelessPhase.WAITING_FOR_SCAN, false, false))
        assertEquals(HomeCard.WIRELESS, HomeCardPolicy.select(Phase.IDLE, WirelessPhase.PROJECTING, true, false))
    }

    @Test
    fun `an actual cable session keeps its pairing and projection controls`() {
        for (phase in listOf(Phase.WAITING_USB_PERMISSION, Phase.PAIRING, Phase.PROJECTING, Phase.REPLUG_REQUIRED)) {
            assertEquals(HomeCard.WIRED, HomeCardPolicy.select(phase, WirelessPhase.WAITING_FOR_SCAN, true, true))
        }
    }

    @Test
    fun `USB Bluetooth preparation remains visible while the empty wired wait yields`() {
        for (phase in listOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE, Phase.STOPPING)) {
            assertEquals(HomeCard.WIRELESS, HomeCardPolicy.select(phase, WirelessPhase.PREPARING, false, true))
            assertEquals(HomeCard.WIRED, HomeCardPolicy.select(phase, WirelessPhase.PREPARING, false, false))
        }
    }

    @Test
    fun `only an empty wired wait offers manual USB Bluetooth scan`() {
        assertTrue(HomeCardPolicy.offerUsbScanWhileWaiting(Phase.WAITING_FOR_PHONE, false, true) { false })
        assertFalse(HomeCardPolicy.offerUsbScanWhileWaiting(Phase.WAITING_FOR_PHONE, false, true) { true })
        val noUsbQuery = { error("USB presence is not needed here") }
        assertFalse(HomeCardPolicy.offerUsbScanWhileWaiting(Phase.PAIRING, false, true, noUsbQuery))
        assertFalse(HomeCardPolicy.offerUsbScanWhileWaiting(Phase.WAITING_FOR_PHONE, true, true, noUsbQuery))
        assertFalse(HomeCardPolicy.offerUsbScanWhileWaiting(Phase.WAITING_FOR_PHONE, false, false, noUsbQuery))
    }
}
