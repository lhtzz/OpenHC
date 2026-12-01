package io.github.gcbond.openhc.platform.wifi

import io.github.gcbond.openhc.platform.wifi.SavedCarHotspotPolicy.Decision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SavedCarHotspotPolicyTest {
    private val settings = CarHotspotSettings("Car-AP", "testpass-123", WifiBand.GHZ_2)

    @Test
    fun autoStartIsOptInAndLimitedToApi16And17() {
        assertFalse(settings.autoStartSaved)
        assertFalse(CarHotspot.supportsSavedAutoStart(15))
        assertTrue(CarHotspot.supportsSavedAutoStart(16))
        assertTrue(CarHotspot.supportsSavedAutoStart(17))
        assertFalse(CarHotspot.supportsSavedAutoStart(18))
        assertFalse(CarHotspot.supportsSavedAutoStart(34))
    }

    @Test
    fun doesNotTouchConfigurationUnlessTheRadioIsReadyToStart() {
        fun decide(state: Int, stationDisabled: Boolean) = SavedCarHotspotPolicy.decide(state, stationDisabled) {
            error("should not inspect hotspot credentials")
        }
        assertEquals(Decision.EXISTING, decide(12, false))
        assertEquals(Decision.EXISTING, decide(13, true))
        assertEquals(Decision.OTHER_STATE, decide(10, true))
        assertEquals(Decision.OTHER_STATE, decide(14, true))
        assertEquals(Decision.OTHER_STATE, decide(-1, true))
        assertEquals(Decision.STATION_ACTIVE, decide(11, false))
    }

    @Test
    fun opensOnlyTheMatchingEncryptedSavedProfile() {
        assertEquals(Decision.OPEN_SAVED, SavedCarHotspotPolicy.decide(11, true) { true })
        assertEquals(Decision.CONFIG_MISMATCH, SavedCarHotspotPolicy.decide(11, true) { false })

        fun matches(name: String?, password: String?, psk: Boolean = true) =
            SavedCarHotspotPolicy.matches(settings, name, password, psk)
        assertTrue(matches("Car-AP", "testpass-123"))
        assertTrue(matches("\"Car-AP\"", "\"testpass-123\""))
        assertFalse(matches("Car-AP", "testpass-123", psk = false))
        assertFalse(matches("car-ap", "testpass-123"))
        assertFalse(matches("Car-AP", "different"))
        assertFalse(matches(null, "testpass-123"))
        assertFalse(matches("Car-AP", null))
        assertFalse("testpass-123" in settings.toString())
        assertFalse("Car-AP" in settings.toString())
    }
}
