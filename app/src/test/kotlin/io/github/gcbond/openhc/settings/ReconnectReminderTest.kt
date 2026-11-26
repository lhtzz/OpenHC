package io.github.gcbond.openhc.settings

import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReconnectReminderTest {
    private val before = mapOf(PendingSetting.FPS to 25, PendingSetting.WIRED_LWIP to true, PendingSetting.USB_BLUETOOTH to false)
    private val after = mapOf(PendingSetting.FPS to 30, PendingSetting.WIRED_LWIP to false, PendingSetting.USB_BLUETOOTH to true)

    @Test
    fun listsOnlyChangesForTheTransportStillInUse() {
        val wired = ReconnectReminder.Attempts(wired = 3)
        val wireless = ReconnectReminder.Attempts(wireless = 3)
        assertEquals(listOf(PendingSetting.FPS, PendingSetting.WIRED_LWIP), ReconnectReminder.changed(before, after, wired, wired))
        assertEquals(listOf(PendingSetting.FPS, PendingSetting.USB_BLUETOOTH), ReconnectReminder.changed(before, after, wireless, wireless))
        assertTrue(ReconnectReminder.changed(before, before, wireless, wireless).isEmpty())
    }

    @Test
    fun doesNotPromptAfterAnAttemptEndsOrChanges() {
        val wired = ReconnectReminder.Attempts(wired = 3)
        for (other in listOf(ReconnectReminder.Attempts(), ReconnectReminder.Attempts(wired = 4), ReconnectReminder.Attempts(wireless = 3))) {
            assertTrue(ReconnectReminder.changed(before, after, wired, other).isEmpty())
        }
    }

    @Test
    fun ignoresReplugAndUsbPreparationWhichWillReadSettingsLater() {
        val replug = ConnectionUiState(phase = Phase.REPLUG_REQUIRED, active = true, attempt = 2)
        val preparing = WirelessUiState(phase = WirelessPhase.PREPARING, active = true, attempt = 5)
        assertFalse(ReconnectReminder.attempts(replug, preparing).active)
        assertEquals(
            ReconnectReminder.Attempts(wireless = 5),
            ReconnectReminder.attempts(replug, preparing.copy(phase = WirelessPhase.WAITING_FOR_SCAN, usingCarHotspot = false)),
        )
        assertEquals(
            ReconnectReminder.Attempts(wired = 2),
            ReconnectReminder.attempts(replug.copy(phase = Phase.WAITING_FOR_PHONE), WirelessUiState()),
        )
    }
}
