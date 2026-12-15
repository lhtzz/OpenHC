package io.github.gcbond.openhc.startup

import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.core.session.SessionChannel
import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.core.session.WirelessStep
import io.github.gcbond.openhc.startup.UsbBootDiscoveryPolicy.Trigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsbBootDiscoveryPolicyTest {
    @Test
    fun requiresExplicitOptInAndUsbBluetoothMode() {
        fun enabled(
            sdk: Int = 17,
            usb: Boolean = true,
            wiredOnly: Boolean = false,
            optedIn: Boolean = true,
        ) = UsbBootDiscoveryPolicy.enabled(sdk, usb, wiredOnly, optedIn)
        assertTrue(enabled())
        assertTrue(enabled(sdk = 16))
        assertFalse(enabled(sdk = 34))
        assertFalse(enabled(usb = false))
        assertFalse(enabled(wiredOnly = true))
        assertFalse(enabled(optedIn = false))
    }

    @Test
    fun verifiedUsbGrantCanStartWithoutTheBootUiReceiverButOnlyDuringStartup() {
        val limit = BootStartPolicy.FRESH_BOOT_LIMIT_MS
        fun accepts(trigger: Trigger, bootOpen: Boolean = false, uptime: Long = 16_000L) =
            UsbBootDiscoveryPolicy.acceptsTrigger(trigger, bootOpen, uptime)
        assertFalse(accepts(Trigger.BOOT_BROADCAST))
        assertTrue(accepts(Trigger.BOOT_BROADCAST, bootOpen = true))
        assertTrue(accepts(Trigger.USB_DEFAULT_GRANT, uptime = limit - 1))
        assertFalse(accepts(Trigger.USB_DEFAULT_GRANT, uptime = limit))
        assertTrue(accepts(Trigger.APP_FOREGROUND, uptime = limit * 2))
    }

    @Test
    fun missingBootPrerequisiteAllowsDifferentSourceButDoesNotRepeatOnEveryResume() {
        val gate = UsbBootDiscoveryPolicy.Gate()
        assertTrue(gate.takeProbe(Trigger.BOOT_BROADCAST))
        assertFalse(gate.takeProbe(Trigger.BOOT_BROADCAST))
        assertTrue(gate.takeProbe(Trigger.APP_FOREGROUND))
        assertFalse(gate.takeProbe(Trigger.APP_FOREGROUND))
        gate.consume()
        assertFalse(gate.takeProbe(Trigger.USB_DEFAULT_GRANT))
    }

    @Test
    fun manualActionCanSuppressAllAutomaticSourcesForThisProcess() {
        val gate = UsbBootDiscoveryPolicy.Gate()
        gate.consume()
        Trigger.entries.forEach { assertFalse(gate.takeProbe(it)) }
    }

    @Test
    fun phoneSideAbortsRetryInOneSecondOtherFailuresKeepTheBaseDelay() {
        val handshake = WirelessEndReason.Failed(
            WirelessStep.BLUETOOTH, "handshake", WirelessEndReason.RetryHint.BLUETOOTH_HANDSHAKE_TIMEOUT,
        )
        val join = WirelessEndReason.Failed(WirelessStep.PHONE_JOIN, "timeout", WirelessEndReason.RetryHint.PHONE_JOIN_TIMEOUT)
        assertEquals(1_000L, UsbBootDiscoveryPolicy.RetryBudget(0).next(10_000, handshake, projected = false, stopped = false)?.delayMs)
        assertEquals(5_000L, UsbBootDiscoveryPolicy.RetryBudget(0).next(10_000, join, projected = false, stopped = false)?.delayMs)
        // 只有第一次重试用 1 秒，之后回到 10 秒。
        val budget = UsbBootDiscoveryPolicy.RetryBudget(0)
        assertEquals(1_000L, budget.next(10_000, handshake, projected = false, stopped = false)?.delayMs)
        assertEquals(10_000L, budget.next(20_000, handshake, projected = false, stopped = false)?.delayMs)
    }

    @Test
    fun transientPreProjectionFailuresHaveAtMostThreeRetriesWithinTheDiscoveryWindow() {
        val budget = UsbBootDiscoveryPolicy.RetryBudget(1000)
        val closed = WirelessEndReason.Failed(WirelessStep.BLUETOOTH, "closed", WirelessEndReason.RetryHint.CONTROL_CLOSED_BEFORE_WIFI)
        val join = WirelessEndReason.Failed(WirelessStep.PHONE_JOIN, "timeout", WirelessEndReason.RetryHint.PHONE_JOIN_TIMEOUT)
        // 手机连上又马上关掉：手机这时已经就绪，1 秒就重试；后面按 10/15 秒（最多三次）。
        assertEquals(UsbBootDiscoveryPolicy.Retry(1, 3, 1_000), budget.next(39_000, closed, projected = false, stopped = false))
        assertEquals(UsbBootDiscoveryPolicy.Retry(2, 3, 10_000), budget.next(82_000, join, projected = false, stopped = false))
        assertEquals(UsbBootDiscoveryPolicy.Retry(3, 3, 15_000), budget.next(95_000, closed, projected = false, stopped = false))
        assertNull(budget.next(103_000, closed, projected = false, stopped = false))
        assertEquals(1000L, budget.remainingDiscoveryMs(120_000))
        assertFalse(budget.isOpen(121_000))
        assertEquals(0L, budget.remainingDiscoveryMs(121_000))
        // 剩下不到 1 秒（连最快的重试都来不及）就不再排。
        assertNull(UsbBootDiscoveryPolicy.RetryBudget(1000).next(120_000, closed, projected = false, stopped = false))
        // 还剩 2 秒时可以排那次 1 秒的快重试。
        assertEquals(1_000L, UsbBootDiscoveryPolicy.RetryBudget(1000).next(118_000, closed, projected = false, stopped = false)?.delayMs)
    }

    @Test
    fun retryDoesNotTurnAnExplicitRejectionOrUserStopIntoAnotherAttempt() {
        val budget = UsbBootDiscoveryPolicy.RetryBudget(0)
        val rejected = WirelessEndReason.Failed(WirelessStep.NEGOTIATION, "手机没有可用的数据通道")
        val closed = WirelessEndReason.Failed(WirelessStep.BLUETOOTH, "closed", WirelessEndReason.RetryHint.CONTROL_CLOSED_BEFORE_WIFI)
        assertNull(budget.next(900, rejected, projected = false, stopped = false))
        assertNull(budget.next(900, closed, projected = true, stopped = false))
        assertNull(budget.next(900, closed, projected = false, stopped = true))
        assertNull(budget.next(900, WirelessEndReason.LocalStop, projected = false, stopped = false))
        assertEquals(1, budget.next(900, closed, projected = false, stopped = false)?.number)
    }

    @Test
    fun earlyWifiAddressAndUdpFailuresUseTheExistingBudgetNotAdditionalAttempts() {
        val b = UsbBootDiscoveryPolicy.RetryBudget(0)
        val udp = WirelessEndReason.Wired(EndReason.NetworkError(SessionChannel.KEEPALIVE, "sendto failed"))
        val tcp = WirelessEndReason.Wired(EndReason.NetworkError(SessionChannel.CONTROL, "socket closed"))
        val address = WirelessEndReason.Failed(WirelessStep.PEER_WIFI_ADDRESS, "missing", WirelessEndReason.RetryHint.PEER_WIFI_ADDRESS_TIMEOUT)
        assertNull(b.next(500, tcp, projected = false, stopped = false))
        assertNull(b.next(500, udp, projected = true, stopped = false))
        assertNull(b.next(500, udp, projected = false, stopped = true))
        assertEquals(1, b.next(500, udp, projected = false, stopped = false)?.number)
        assertEquals(2, b.next(7000, address, projected = false, stopped = false)?.number)
        assertEquals(3, b.next(14_000, address, projected = false, stopped = false)?.number)
        assertNull(b.next(29_000, address, projected = false, stopped = false))
    }

    @Test
    fun coldDiscoveryUsesAnUptimeFloorNotAnExtraDelayOnEveryStartOrRetry() {
        // 默认 10 秒；系统开机广播通常要 24～25 秒才送到，所以正常情况下不会额外等待。
        assertEquals(4_000L, UsbBootDiscoveryPolicy.coldBootDelayMs(6_000L, automaticDiscovery = true))
        assertEquals(0L, UsbBootDiscoveryPolicy.coldBootDelayMs(10_000L, automaticDiscovery = true))
        assertEquals(0L, UsbBootDiscoveryPolicy.coldBootDelayMs(25_000L, automaticDiscovery = true))
        assertEquals(0L, UsbBootDiscoveryPolicy.coldBootDelayMs(4_000L, automaticDiscovery = false))
        // 设置页选 32 秒（v40229 的旧固定值）时，仍按开机后的时间点等。
        assertEquals(12_000L, UsbBootDiscoveryPolicy.coldBootDelayMs(20_000L, automaticDiscovery = true, settleUptimeMs = 32_000L))
        assertEquals(0L, UsbBootDiscoveryPolicy.coldBootDelayMs(32_000L, automaticDiscovery = true, settleUptimeMs = 32_000L))
    }

    @Test
    fun silentBootCanReleaseItsBroadcastOnlyAfterForegroundServiceArmsDeferredDiscovery() {
        fun armed(service: Boolean, radio: Boolean = false, delay: Boolean = false, retry: Boolean = false) =
            UsbBootDiscoveryPolicy.isBackgroundArmed(service, radio, delay, retry)
        assertFalse(armed(false, delay = true))
        assertFalse(armed(true))
        assertTrue(armed(true, delay = true))
        assertTrue(armed(true, radio = true))
        assertTrue(armed(true, retry = true))
        assertFalse(armed(false, retry = true))
    }

    @Test
    fun firstBluetoothControlHandshakeTimeoutCanRetryWithoutGrantingAnotherBudget() {
        val b = UsbBootDiscoveryPolicy.RetryBudget(32_000L)
        val timedOut = WirelessEndReason.Failed(WirelessStep.BLUETOOTH, "no control handshake", WirelessEndReason.RetryHint.BLUETOOTH_HANDSHAKE_TIMEOUT)
        val refused = WirelessEndReason.Failed(WirelessStep.BLUETOOTH, "invalid handshake")
        assertNull(b.next(40_000L, refused, projected = false, stopped = false))
        assertNull(b.next(40_000L, timedOut, projected = false, stopped = true))
        assertEquals(1, b.next(40_000L, timedOut, projected = false, stopped = false)?.number)
        assertEquals(2, b.next(48_000L, timedOut, projected = false, stopped = false)?.number)
        assertEquals(3, b.next(60_000L, timedOut, projected = false, stopped = false)?.number)
        assertNull(b.next(75_000L, timedOut, projected = false, stopped = false))
    }

    @Test
    fun enumerationWaitStopsAtTheDeadline() {
        assertTrue(UsbBootDiscoveryPolicy.shouldRecheck(7_999, 8_000))
        assertFalse(UsbBootDiscoveryPolicy.shouldRecheck(8_000, 8_000))
        assertFalse(UsbBootDiscoveryPolicy.shouldRecheck(9_000, 8_000))
    }
}
