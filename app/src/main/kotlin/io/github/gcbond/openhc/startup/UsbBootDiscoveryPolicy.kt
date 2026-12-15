package io.github.gcbond.openhc.startup

import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.core.session.SessionChannel
import io.github.gcbond.openhc.core.session.WirelessEndReason

/** 三个入口汇合到同一个 CM591 发现会话，不影响系统蓝牙和仅有线模式。 */
internal object UsbBootDiscoveryPolicy {
    enum class Trigger(val label: String) {
        BOOT_BROADCAST("系统开机广播"),
        USB_DEFAULT_GRANT("CM591 默认 USB 授权"),
        APP_FOREGROUND("打开应用补启动"),
    }

    const val USB_READY_WAIT_MS = 8_000L
    const val USB_RECHECK_MS = 500L
    const val DISCOVERY_WAIT_MS = 120_000L
    /**
     * 默认开机后 10 秒起才发发现广播；设置页可改（5～32 秒档位）。
     * 早期版本固定 32 秒：实车收到 BOOT_COMPLETED 已是开机后 24～25 秒，再留约 7 秒缓冲避开冷启动高峰；
     * 该值只是试验，未经过多轮实车验证，现在默认 10 秒。
     */
    const val DEFAULT_BOOT_SETTLE_UPTIME_MS = 10_000L
    /**
     * 失败后隔多久重试：5 秒、10 秒、15 秒（最多三次）。原来 3/6 秒两次；真车日志里 3 秒后重试时
     * 手机刚连上 8 毫秒就把控制通道关了，多留一点时间让手机把上一次的链路放干净。
     */
    private val retryDelaysMs = longArrayOf(5_000L, 10_000L, 15_000L)

    /**
     * 手机连上来又马上断开、或者连上后没握手：这时手机一般已经就绪，1 秒后就能连上。
     * 真车日志里这种情况重试 5 秒后必成，缩到 1 秒可以让第一次就成功的观感好一些。
     */
    private const val FAST_RETRY_MS = 1_000L

    /** 一个自动发现周期内，最多重试三次。时间取从开机开始的单调时钟，不用校时会改变的墙钟。 */
    class RetryBudget(private val startedAtMs: Long) {
        private var used = 0

        fun next(nowMs: Long, reason: WirelessEndReason?, projected: Boolean, stopped: Boolean): Retry? {
            // 刚接通 TCP 后的 UDP 保活网络错误也可当作暂态；出画之后或其它错误不自动重开。
            val keepalive = (reason as? WirelessEndReason.Wired)?.reason as? EndReason.NetworkError
            val canRetry = (reason as? WirelessEndReason.Failed)?.retryHint != null || keepalive?.channel == SessionChannel.KEEPALIVE
            if (projected || stopped || !canRetry) return null
            val hint = (reason as? WirelessEndReason.Failed)?.retryHint
            val fast = used == 0 && (hint == WirelessEndReason.RetryHint.CONTROL_CLOSED_BEFORE_WIFI ||
                hint == WirelessEndReason.RetryHint.BLUETOOTH_HANDSHAKE_TIMEOUT)
            val delayMs = if (fast) FAST_RETRY_MS else retryDelaysMs.getOrNull(used) ?: return null
            return if (isOpen(nowMs + delayMs)) Retry(++used, retryDelaysMs.size, delayMs) else null
        }

        fun isOpen(nowMs: Long): Boolean = nowMs - startedAtMs in 0 until DISCOVERY_WAIT_MS

        fun remainingDiscoveryMs(nowMs: Long): Long = (DISCOVERY_WAIT_MS - (nowMs - startedAtMs)).coerceIn(0L, DISCOVERY_WAIT_MS)
    }

    data class Retry(val number: Int, val total: Int, val delayMs: Long)

    /** 只延后 CM591 的自动入口；用单调开机时长，校时不会推迟，也不叠加到热启动或手动连接。 */
    fun coldBootDelayMs(
        nowSinceBootMs: Long,
        automaticDiscovery: Boolean,
        settleUptimeMs: Long = DEFAULT_BOOT_SETTLE_UPTIME_MS,
    ): Long = if (automaticDiscovery) (settleUptimeMs - nowSinceBootMs).coerceIn(0L, settleUptimeMs) else 0L

    /** 已进前台的缓冲/重试都能在后台自己继续，开机观察器不必一直握广播或提前让给有线。 */
    fun isBackgroundArmed(foreground: Boolean, radioReady: Boolean, coldBootPending: Boolean, retryPending: Boolean): Boolean =
        foreground && (radioReady || coldBootPending || retryPending)

    fun availableOn(sdk: Int): Boolean = sdk in 16..17

    fun enabled(
        sdk: Int,
        usbBluetooth: Boolean,
        wiredOnly: Boolean,
        optedIn: Boolean,
    ): Boolean = availableOn(sdk) && usbBluetooth && !wiredOnly && optedIn

    // 静默只决定是否显示首页，不能挡住已启用的后台发现。
    fun acceptsTrigger(trigger: Trigger, bootOpen: Boolean, sinceBoot: Long): Boolean = when (trigger) {
        Trigger.BOOT_BROADCAST -> bootOpen
        // 只在系统启动窗口借用这个入口，不把平时重插 USB 当作开机。不依赖 BOOT_COMPLETED 是否送到。
        Trigger.USB_DEFAULT_GRANT -> BootStartPolicy.isFreshBoot(sinceBoot)
        // 界面已经由车主打开，和是否允许车机开机打开界面无关。
        Trigger.APP_FOREGROUND -> true
    }

    /** 前置条件没通过时其它来源还可补一次；开始广播会话/手动操作后不再自动进入。由调度线程使用。 */
    class Gate {
        private val checked = mutableSetOf<Trigger>()
        private var consumed = false

        fun takeProbe(trigger: Trigger): Boolean = !consumed && checked.add(trigger)

        fun consume() {
            consumed = true
        }
    }

    fun shouldRecheck(now: Long, deadline: Long): Boolean = now < deadline
}
