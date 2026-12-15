package io.github.gcbond.openhc.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.net.wifi.WifiManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.UsbBootDiscoveryPolicy
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.audio.AudioOutput
import io.github.gcbond.openhc.connection.BluetoothAddressPolicy
import io.github.gcbond.openhc.connection.BluetoothChoice
import io.github.gcbond.openhc.connection.CarHome
import io.github.gcbond.openhc.connection.BluetoothSource
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.VideoClarity
import io.github.gcbond.openhc.connection.withClarity
import io.github.gcbond.openhc.core.common.identity.HostIdentity
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.BleAdvertisement
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionLayer
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.core.session.WirelessEvent
import io.github.gcbond.openhc.core.session.WirelessReceiverConfig
import io.github.gcbond.openhc.core.session.WirelessReceiverSession
import io.github.gcbond.openhc.core.session.WirelessRunnerBridge
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.platform.bluetooth.BleBeacon
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.platform.bluetooth.RfcommClient
import io.github.gcbond.openhc.platform.bluetooth.RfcommListeners
import io.github.gcbond.openhc.platform.bluetooth.RfcommServer
import io.github.gcbond.openhc.platform.bluetooth.usb.UsbBluetoothSession
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.wifi.LocalHotspotOwner
import io.github.gcbond.openhc.platform.wifi.CarHotspot
import io.github.gcbond.openhc.platform.wifi.CarHotspotSettings
import io.github.gcbond.openhc.platform.wifi.MacText
import io.github.gcbond.openhc.platform.wifi.LegacyHotspot
import io.github.gcbond.openhc.platform.wifi.WifiStatus
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.WirelessNetworkPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.trust.ConnectionTrust
import io.github.gcbond.openhc.trust.FileTrustStore
import io.github.gcbond.openhc.trust.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 无线投屏（扫码 → 蓝牙 → 车机开热点 → 投屏）的总调度。进程内唯一（应用对象持有），有连接期间由前台服务
 * [WirelessService] 保活。和有线的 [io.github.gcbond.openhc.connection.ConnectionController] 互斥：同时只能有一种连接。
 *
 * 一次连接的接线：
 * 1. 检查条件（系统能开本地热点、身份资产、车机真实蓝牙地址、蓝牙开着、运行时权限、信任库、画布），
 *    建 [WirelessReceiverConfig]（声明接受触摸、声音按设置）；
 * 2. 起前台服务；[SocketRunner] 经 [WirelessRunnerBridge] 跑 [WirelessReceiverSession]：TCP 部分由执行器做，蓝牙、WiFi 动作
 *    交给 [WirelessPlatformExecutor] 接到平台层；
 * 3. 会话事件、无线事件归并成 [state]：PairingReady 时显示二维码和连接码；VideoNegotiated 时在协议线程上建 [VideoDecoder]，
 *    之后每帧同步送进解码器；声音沿用有线的 [AudioOutput]。
 *
 * 收尾：会话结束（WirelessEvent.Ended）或用户停止 → 执行器 close（会话按顺序发 TEARDOWN、关蓝牙、关热点）→ 声音、解码器关掉
 * → 平台资源兜底关闭 → 回到空闲，显示原因。和有线不同，没有「拔线重插」：结束后点开始就能再来一次（会出新的二维码）。
 *
 * 自动连接手机（设置「自动连接手机」，默认开；规则在 [ReconnectPolicy]、[ReconnectTriggers]）：只拨用无线连成功过的手机，
 * 由车机主动拨（车机当蓝牙客户端发起，[startReconnect][io.github.gcbond.openhc.core.session.WirelessReceiverSession.startReconnect]），
 * 手机热点关着时手机不弹框直接连。两个触发点：
 * - 手机的经典蓝牙连上车机（[onPhoneBluetooth]，系统广播经 [BluetoothConnectionReceiver] 转来，本应用没在运行时由系统拉起）；
 * - 界面回到前台（[onAppForeground]，含开机自动打开）：拨最近连成功的那台。一次蓝牙连接只拨一次，用户点了停止也不重拨。
 * 界面不在前台时先把它带到前台再拨（[surfaceUi]）：车主要看到投屏；而且安卓 10 起定位权限只在界面在前台时算数，否则开不了热点。
 * 有线在等插线时，认识的手机蓝牙连上就请有线停下、改走无线。拨号没成就回到空闲，界面上一行说明，不再等。
 * 用户点「开始无线连接」是扫码连接（新手机配对，配对过的手机扫码免输码）。被动等手机回连（「等已配对的手机回连」、BLE 广播）
 * 已不再自动进入，相关代码待删。
 *
 * WiFi（规则在 [WirelessNetworkPlan]）：由 [LocalHotspotOwner] 开热点，或使用已配置的车机自带热点。
 * 有连接在进行时就先把热点开好留着（车机主动回连要等车机连上手机的蓝牙控制通道之后才开，手机不在时不碰车机 WiFi；
 * CM591 开机发现则在 BLE 广播发出后同步预热，手机确认后直接加入）。手机认证通过后直接用；连接结束就关
 * （[syncHotspotStandby]），这期间车机自己的 WiFi 会被热点顶掉。
 * 「退出后恢复车机 WiFi」开着时，热点关掉后由 [wifiRestore] 把车机 WiFi 开回来（安卓 10 起改为提示车主）。
 *
 * 另一个设置：「只用数据线连接」开着时完全不做无线（不拨手机、开始不了，手机还没连上的扫码等待立刻停）。
 *
 * 线程：调度在自己的 [HandlerThread] 上串行执行，公开方法可以在任意线程调用（[sendInput] 在主线程，直接投到协议线程）。
 * 日志标签 `OpenHC-Wireless`。
 */
class WirelessController(
    context: Context,
    private val wiredActive: () -> Boolean,
    /** 有线只是在等插线（手机还没插上）。 */
    private val wiredWaitingForPhone: () -> Boolean = { false },
    /** 请有线停下等插线（认识的手机蓝牙连上、要改走无线时）。 */
    private val stopWiredWaiting: () -> Unit = {},
    /** 让有线回到等插线（为无线让路之后，无线没拨成或连接结束时）。 */
    private val resumeWiredWaiting: () -> Unit = {},
    /**
     * 车机上插着能走有线的手机。插线会拉起有线，但有线的开始请求生效前有一小段时间状态还没变（[wiredActive] 为假），
     * 自动拨手机看这一项，免得和刚开始的有线同时进行。
     */
    private val phoneOnCable: () -> Boolean = { false },
    private val pauseWiredForUsbBluetooth: ((Boolean) -> Unit) -> Unit = { it(false) },
) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val worker = HandlerThread("OpenHC-Wireless").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trustDir by lazy { ConnectionTrust.directory(app, usbBluetooth = false) }
    private val usbTrustDir by lazy { ConnectionTrust.directory(app, usbBluetooth = true) }

    private val mutableState = MutableStateFlow(WirelessUiState())

    /** 无线连接页看的状态。 */
    val state: StateFlow<WirelessUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（回控刚就绪、或发送端报告状态对不上时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：有连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    /** 有一次无线连接在进行（含等已配对的手机回连）。 */
    val isActive: Boolean get() = state.value.active

    /** 有线要不要因为无线而不开始：扫码等待里手机还没连上时不挡（有线来了就让出）。 */
    val blocksWired: Boolean get() = ReconnectPolicy.blocksWired(state.value)

    /** 已接到无线手机就保护现有会话；监听即时标记也覆盖界面状态还没更新的时刻。 */
    internal val phoneOnWireless: Boolean
        get() = inputTarget?.phoneArrival?.phoneConnected == true || ReconnectPolicy.blocksWired(state.value, plugged = true)

    /** NoDisplay 接入后可能还在冷启动缓冲：前台服务已经保活，未开始蓝牙监听/发现。 */
    internal val usbColdBootPending: Boolean get() = inputTarget?.coldBootStart != null

    /** 自动回连排着下一次等待（两次等待之间）：前台服务的通知据此显示「正在等已配对的手机回连」。 */
    @Volatile
    var autoRetryPending: Boolean = false
        private set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()
    private val wirelessPrefs = WirelessPreferences(app)
    private val networkPrefs = WirelessNetworkPreferences(app)

    /** 「退出后恢复车机 WiFi」：连接结束后复查车机 WiFi，安卓 10 起打不开时 [WifiRestorer.needsUser] 给无线页显示提示。 */
    internal val wifiRestore = WifiRestorer(app, handler, { networkPrefs.restoreWifiOnExit }) { Log.i(TAG, it) }

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    private var attempt: Attempt? = null
    private var usbPreparation: UsbPreparation? = null
    private val usbDiscoveryGate = UsbBootDiscoveryPolicy.Gate()
    private var usbBootProbe: Runnable? = null
    private var usbBootRetryBudget: UsbBootDiscoveryPolicy.RetryBudget? = null
    // 从收到插线接管请求到有线处理结束，新无线请求不得占用资源。
    private var cableHandoffActive = false
    private var pendingCableStart: (() -> Unit)? = null
    private var attemptCounter = 0
    /** 车机主动回连什么时候拨、拨谁（冷却、一次蓝牙连接只拨一次）。 */
    private val triggers = ReconnectTriggers(RECONNECT_COOLDOWN_MS)

    /** 有线在等插线时来了要拨的手机：先请有线停下，等它停好再拨（[onWiredChanged]）。 */
    private var pendingAfterWired: PendingReconnect? = null

    /** 用户点了停止：空闲说明显示「手机蓝牙重新连上时再自动连」，下次开始连接时清掉。 */
    private var userStopped = false

    /** 正在等界面带到前台再拨（那 1.5 秒里别的入口不拨，免得拨成另一台）。 */
    private var waitingForUi = false
    private var autoRetry: Runnable? = null

    /**
     * 到这个时刻之前热点都留着：自动重试排队、以及重试刚开始、新会话还没建出来的一小段空档。
     * 只靠 autoRetry 判断不够——重试任务会先清掉它再开始新会话，中间那一瞬热点会被关掉（v40241 实测）。
     */
    private var keepHotspotWarmUntil = 0L

    /** 投屏中途断开后自动重开过几次（每次用户开始/停止清零，最多两次，避免来回重连）。 */
    private var dropReconnects = 0
    private var lastWiredActive = false

    /**
     * 热点提前开好：认证通过才申请时正赶上手机关掉自己的热点、车机 WiFi 刚断，实测安卓 10 车机上系统一直不回话。
     * 什么时候开、什么时候关见 [syncHotspotStandby]。
     */
    private var hotspotStandby = false

    /** 最近一次无线停下是不是用户点了停止（给「退出后恢复车机 WiFi」）。 */
    private var lastEndByUser = false

    /** 广播序列号：进程起来时随机取初值，每发布一次加 1。 */
    private var beaconSequence = SecureRandom().nextInt(SEQUENCE_RANGE)

    init {
        // 蓝牙打开时看看要不要进入等待（车机开机时蓝牙常常比应用晚就绪）。这是只有系统能发的广播，导出也无妨。
        val bluetoothState = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val on = intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
                if (on) post { refreshIdleStatus("蓝牙打开了") }
            }
        }
        try {
            ContextCompat.registerReceiver(
                app, bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "注册不了蓝牙开关的广播：${e.message}")
        }
        // 清单里「手机蓝牙连上」的入口按设置启停（安装后第一次启动、设置在别处被改过时对齐）。
        handler.post { syncBluetoothReceiver() }
    }

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /**
     * 「开始无线连接」：亮二维码等扫码；最近连成功的那台手机蓝牙正连着车机时，同时由车机去拨它，谁先连上走谁
     * （手机自己回连在断开后一段时间内不会来，车机拨号不受这个限制）。运行时权限由界面先申请好（见 [WirelessStartFlow]）。
     */
    fun start() = post {
        if (attempt != null || usbPreparation != null) return@post
        usbDiscoveryGate.consume()
        cancelUsbBootProbe()
        cancelAutoRetry()
        dropReconnects = 0
        begin(Kind.MANUAL, dial = if (wirelessPrefs.usbBluetooth) null else manualDialTarget())
    }

    /**
     * 点「开始」时顺带拨的手机：最近连成功的那台、蓝牙正连着车机、读得到设备名才拨。是用户点的，不看「自动连接手机」开关、
     * 冷却和「一次蓝牙连接只拨一次」。
     */
    private fun manualDialTarget(): ReconnectTarget? {
        val last = wirelessPrefs.lastPhone ?: return null
        val adapter = BluetoothStatus.adapter(app) ?: return null
        if (phoneConnected(adapter, last) != true) return null
        val name = phoneName(adapter, last) ?: return null
        return ReconnectTarget(last, name)
    }

    /** 「停止」：按顺序收尾。之后这次蓝牙连接里不再自动拨（手机蓝牙重新连上车机时再拨）。 */
    fun stop() = post {
        usbDiscoveryGate.consume()
        cancelUsbBootProbe()
        cancelAutoRetry()
        keepHotspotWarmUntil = 0L
        dropReconnects = 0
        userStopped = true
        usbPreparation?.let {
            stopUsbPreparation(it)
            return@post
        }
        val current = attempt
        apply(WirelessSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次无线连接")
        current.stopReason = StopReason.USER
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面回到前台（含开机自动打开）：「自动连接手机」开着就拨最近连成功的那台（一次蓝牙连接只拨一次）。 */
    fun onAppForeground() = post {
        scheduleUsbDiscovery(UsbBootDiscoveryPolicy.Trigger.APP_FOREGROUND)
        dialFromUi("界面回到前台")
        // 在后台申请热点会被系统拒绝：回到前台时补一次（已经开着或在申请时什么都不做）。
        if (hotspotStandby) warmHotspot()
    }

    /**
     * 开机静默连接（开机广播接收器转来，没有界面）：不拨手机（没有界面开不了热点），只把「自动连接手机」现在能不能起作用
     * 记在 [WirelessUiState.autoHold]，开机那边据此决定待命（等手机蓝牙连上时系统把本应用叫起来）还是改为打开界面。
     */
    fun onSilentBoot() = post {
        refreshIdleStatus("开机静默连接")
    }

    /** 由系统开机广播或已获授权的 CM591 接入入口提示；不请求 USB 权限。 */
    internal fun onUsbDiscoveryTrigger(trigger: UsbBootDiscoveryPolicy.Trigger) = post {
        if (trigger == UsbBootDiscoveryPolicy.Trigger.USB_DEFAULT_GRANT && allowsUsbDiscoveryTrigger(trigger)) {
            // 若开机广播先到了，已经授权的接入事件可立即唤醒正在等枚举的检查，不用再等下一轮轮询。
            usbBootProbe?.let {
                handler.removeCallbacks(it)
                it.run()
                return@post
            }
        }
        scheduleUsbDiscovery(trigger)
    }

    private fun allowsUsbDiscoveryTrigger(trigger: UsbBootDiscoveryPolicy.Trigger): Boolean =
        UsbBootDiscoveryPolicy.acceptsTrigger(trigger, BootStart.isEnabled(app), SystemClock.elapsedRealtime())

    private fun scheduleUsbDiscovery(trigger: UsbBootDiscoveryPolicy.Trigger) {
        if (!BootStart.usbDiscoveryWanted(app) || usbBootProbe != null || attempt != null || usbPreparation != null || autoRetry != null) return
        if (!usbDiscoveryGate.takeProbe(trigger)) return
        val prefix = "CM591 发现（${trigger.label}）"
        if (!allowsUsbDiscoveryTrigger(trigger)) {
            DiagnosticLog.log(TAG, "$prefix 跳过：开机后 ${SystemClock.elapsedRealtime() / 1_000} 秒，" +
                "开机打开=${BootStart.isEnabled(app)}，静默=${BootStart.isSilent(app)}；打开应用后可补启动")
            return
        }
        if (!File(usbTrustDir, FileTrustStore.FILE_NAME).isFile) {
            DiagnosticLog.log(TAG, "$prefix 跳过：没有 USB 蓝牙的 HiCar 配对记录，请先扫码投屏一次")
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + UsbBootDiscoveryPolicy.USB_READY_WAIT_MS
        val probe = object : Runnable {
            override fun run() = post {
                if (usbBootProbe !== this) return@post
                if (!BootStart.usbDiscoveryWanted(app) || !allowsUsbDiscoveryTrigger(trigger) || attempt != null || usbPreparation != null) {
                    cancelUsbBootProbe()
                    return@post
                }
                if (!usbDiscoveryHasFreeSlot()) {
                    cancelUsbBootProbe()
                    DiagnosticLog.log(TAG, "$prefix 让给有线连接")
                    return@post
                }
                val status = UsbBluetoothSession.cm591Availability(app)
                when {
                    status == UsbBluetoothSession.Cm591Availability.READY -> {
                        cancelUsbBootProbe()
                        usbDiscoveryGate.consume()
                        val now = SystemClock.elapsedRealtime()
                        DiagnosticLog.log(TAG, "$prefix：CM591 已获系统授权（检查用时 ${now - startedAt}ms），准备发现会话")
                        begin(Kind.USB_BOOT)
                    }
                    UsbBootDiscoveryPolicy.shouldRecheck(SystemClock.elapsedRealtime(), deadline) ->
                        handler.postDelayed(this, UsbBootDiscoveryPolicy.USB_RECHECK_MS)
                    else -> {
                        cancelUsbBootProbe()
                        DiagnosticLog.log(TAG, "$prefix 跳过：${status.description}；请手动开始无线连接")
                    }
                }
            }
        }
        usbBootProbe = probe
        DiagnosticLog.log(TAG, "$prefix：检查枚举和系统授权（不弹框）")
        // 系统默认 USB 入口通常已经授权；立即尝试，不固定等 900ms。还没好时才按节奏重查。
        probe.run()
    }

    private fun usbDiscoveryHasFreeSlot(): Boolean =
        !phoneOnCable() && !cableHandoffActive && (!wiredActive() || wiredWaitingForPhone())

    internal fun onUsbDiscoverySettingsChanged() = post { stopDisabledUsbDiscovery() }

    private fun stopDisabledUsbDiscovery() {
        if (BootStart.usbDiscoveryWanted(app)) return
        cancelUsbBootProbe()
        keepHotspotWarmUntil = 0L
        if (cancelAutoRetry()) refreshIdleStatus("关闭了 CM591 开机发现")
        usbPreparation?.takeIf { it.kind == Kind.USB_BOOT }?.let { stopUsbPreparation(it) }
        val current = attempt?.takeIf { it.kind == Kind.USB_BOOT && !it.tearingDown } ?: return
        if (!current.phoneArrival.tryYield()) return // 设置更改不打断已接到的手机。
        current.stopReason = StopReason.AUTO_OFF
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
    }

    /** 有线的状态变了（主线程回调转来）：有线开始时让出扫码等待；有线停下后接着拨等着的手机，或更新空闲说明。 */
    fun onWiredChanged() = post {
        val active = wiredActive()
        if (!active) usbPreparation?.let(::continueUsbPreparation)
        if (active == lastWiredActive) return@post
        lastWiredActive = active
        if (active) {
            cancelAutoRetry()
            usbPreparation?.let { if (it.session != null) stopUsbPreparation(it, WirelessNotice.WiredActive) }
            yieldAutoWaiting("有线连接开始了")
            if (attempt == null) {
                setAutoHold(AutoHold.WIRED_ACTIVE)
                releaseForeground()
            }
        } else {
            val pending = pendingAfterWired
            if (pending != null) {
                pendingAfterWired = null
                Log.i(TAG, "有线已经停下，接着拨手机（${pending.why}）")
                beginReconnect(pending.address, pending.why, preemptWired = false, resumeWiredAfter = true)
                return@post
            }
            refreshIdleStatus("有线连接结束了")
        }
    }

    /** 手动开始或开机等线只接管自动等待，且要等 USB HCI/信任库连同旧的会话一起收好。 */
    internal fun yieldToWired(start: (() -> Unit) -> Unit) = post {
        if (cableHandoffActive || blocksWired) return@post
        handoffCable(start, "有线要开始", consumeDiscovery = false)
    }

    /** 真插线可以接管任何尚未接到手机的无线等待。 */
    internal fun yieldToPluggedCable(start: (() -> Unit) -> Unit) = post {
        // 拿权限期间可能已经拔线，或者无线已经接到手机。两种情况都不打断无线。
        if (cableHandoffActive || !ReconnectPolicy.mayTakeOverWithCable(state.value, phoneOnCable())) return@post
        handoffCable(start, "插上了手机", consumeDiscovery = true)
    }

    private fun handoffCable(start: (() -> Unit) -> Unit, why: String, consumeDiscovery: Boolean) {
        val waiting = attempt?.takeUnless { it.tearingDown }
        if (waiting != null && !waiting.phoneArrival.tryYield()) return
        cableHandoffActive = true
        pendingCableStart = { start { post { cableHandoffActive = false } } }
        if (consumeDiscovery) usbDiscoveryGate.consume()
        cancelUsbBootProbe()
        cancelAutoRetry()
        pendingAfterWired = null
        usbPreparation?.let { stopUsbPreparation(it) }
        waiting?.let { yieldWaiting(it, why) }
    }

    /** 从设置页回来：设置可能改了（例如刚打开「自动连接手机」），照界面回到前台一样看要不要拨。 */
    fun onSettingsClosed() = post {
        if (attempt == null) {
            scheduleUsbDiscovery(UsbBootDiscoveryPolicy.Trigger.APP_FOREGROUND)
            dialFromUi("从设置页回来")
        }
    }

    /** 设置里切了「只用数据线连接」：开 → 手机还没连上的无线（等扫码、在拨）立刻停，之后不做无线；关 → 刷新空闲说明。 */
    fun onWiredOnlyChanged() = post {
        syncBluetoothReceiver()
        cancelAutoRetry()
        if (!wirelessPrefs.wiredOnly) {
            refreshIdleStatus("关掉了只用数据线连接")
            return@post
        }
        cancelUsbBootProbe()
        usbPreparation?.let {
            stopUsbPreparation(it)
            return@post
        }
        val current = attempt
        if (current != null && !current.tearingDown && current.phoneArrival.tryYield()) {
            Log.i(TAG, "打开了只用数据线连接，停止第 ${current.id} 次无线连接（手机还没连上）")
            current.stopReason = StopReason.AUTO_OFF
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else if (current == null) {
            setAutoHold(AutoHold.WIRED_ONLY)
            releaseForeground()
        }
        // 手机已经连上的无线连接照常进行到结束，之后不再做无线。
    }

    /** Apply a backend change to the next connection and cancel any pending USB start. */
    fun onUsbBluetoothChanged() = post {
        syncBluetoothReceiver()
        cancelAutoRetry()
        if (!wirelessPrefs.usbBluetooth) {
            stopDisabledUsbDiscovery()
            usbPreparation?.let { stopUsbPreparation(it) }
        }
        if (attempt == null && usbPreparation == null) apply(WirelessSignal.Blocked(null))
        refreshIdleStatus("切换无线蓝牙方式")
    }

    /** 设置里切了「自动连接手机」。 */
    fun onConnectOnBluetoothChanged() = post {
        syncBluetoothReceiver()
        refreshIdleStatus("切了自动连接手机")
    }

    /**
     * 手机的经典蓝牙连上 / 断开了车机（任意线程，[BluetoothConnectionReceiver] 转来，只报蓝牙设备类是手机的）。
     * 只在「自动连接手机」开着、没开「只用数据线连接」时有用：连上是一次新的蓝牙连接，认识的手机就拨（[ReconnectTriggers]）；
     * 断开清掉「这次蓝牙连接里拨过」。
     */
    fun onPhoneBluetooth(connected: Boolean, address: String) = post {
        if (!BluetoothTrigger.listens(wirelessPrefs.systemBluetoothAutoConnect, wirelessPrefs.wiredOnly)) return@post
        if (connected) onPhoneBluetoothConnected(address) else onPhoneBluetoothDisconnected(address)
    }

    /** 界面那边就开始不了（例如权限被拒）。 */
    fun reportBlocked(notice: WirelessNotice) = post {
        if (attempt == null && usbPreparation == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null || usbPreparation != null || cableHandoffActive || wiredActive()) return@post
        val notice = state.value.notice as? WirelessNotice.TrustStoreCorrupt ?: return@post
        if (notice.usbBluetooth != wirelessPrefs.usbBluetooth) return@post
        val dir = if (notice.usbBluetooth) usbTrustDir else trustDir
        try {
            FileTrustStore.setAside(dir, System.currentTimeMillis())?.let {
                Log.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        cancelAutoRetry()
        begin(Kind.MANUAL)
    }

    /** 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住。 */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.runner.submit {
            try {
                current.bridge.sendInput(input)
            } catch (e: IllegalStateException) {
                Log.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                mutableTouchResets.update { it + 1 }
                emptyList()
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "触摸不合法，丢弃：${e.message}")
                emptyList()
            }
        }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来。自动进入的等待安静放弃，等界面回到前台再试。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        // 两次等待之间、或自动进入的等待：都是自动回连这边的，安静放弃。
        val automatic = autoRetry != null || state.value.autoReconnect
        cancelAutoRetry()
        val current = attempt
        if (current == null) {
            if (automatic) setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE) else block(WirelessNotice.StartFailed(message))
        } else if (current.kind.automaticListener) {
            Log.w(TAG, "前台服务起不来（$message），放弃这次等待，界面回到前台时再试")
            current.stopReason = StopReason.SERVICE_GONE
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else {
            current.causes.onFailure(message)
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接（自动回连等界面回到前台再试）。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        Log.w(TAG, "前台服务被系统结束，停止无线连接")
        wantsForeground = false
        cancelAutoRetry()
        usbPreparation?.let {
            stopUsbPreparation(it, WirelessNotice.StartFailed("无线前台服务已停止"))
            return@post
        }
        val current = attempt ?: return@post
        apply(WirelessSignal.StopRequested)
        current.stopReason = StopReason.SERVICE_GONE
        current.causes.onUserStop()
        teardown(current)
    }

    // ---------------------------------------------------------------- 开始

    /**
     * 开一次连接。[kind] 是 [Kind.AUTO]（自动进入的等待）时开始不了只记日志、界面上一行说明（[AutoHold]），不报错。
     */
    private fun begin(
        kind: Kind,
        bluetoothTrigger: String? = null,
        reconnect: ReconnectTarget? = null,
        resumeWiredAfter: Boolean = false,
        dial: ReconnectTarget? = null,
        usb: UsbReady? = null,
    ) {
        if (cableHandoffActive || attempt != null || (usbPreparation != null && usb == null)) return
        if (kind == Kind.USB_BOOT && !BootStart.usbDiscoveryWanted(app)) {
            usbPreparation?.let { stopUsbPreparation(it) }
            return
        }
        userStopped = false
        if (wirelessPrefs.wiredOnly) return blocked(kind, WirelessNotice.WiredOnly, AutoHold.WIRED_ONLY)
        val useUsb = wirelessPrefs.usbBluetooth
        if (useUsb && kind != Kind.MANUAL && kind != Kind.USB_BOOT) {
            setAutoHold(AutoHold.USB_MANUAL)
            if (resumeWiredAfter && !wiredActive()) resumeWiredWaiting()
            return
        }
        if (usb != null && !useUsb) return stopUsbPreparation(checkNotNull(usbPreparation))
        val wired = wiredActive()
        val canPauseWired = wired && useUsb && usb == null && wiredWaitingForPhone()
        if ((wired && !canPauseWired) || (useUsb && phoneOnCable())) {
            return blocked(kind, WirelessNotice.WiredActive, AutoHold.WIRED_ACTIVE)
        }
        // 车机自带热点由车主开启，不依赖本应用调用隐藏的 setWifiApEnabled。
        if (!hotspotSupported(Build.VERSION.SDK_INT)) {
            return blocked(kind, WirelessNotice.HotspotUnsupported, AutoHold.HOTSPOT_UNSUPPORTED)
        }
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return blocked(kind, WirelessNotice.IdentityMissing, AutoHold.IDENTITY_MISSING)
            is IdentityLoader.Result.Invalid ->
                return blocked(kind, WirelessNotice.IdentityInvalid(loaded.reason), AutoHold.IDENTITY_MISSING)
        }
        val sdk = Build.VERSION.SDK_INT
        val missing = WirelessPermissions.missing(sdk, systemBluetooth = !useUsb, granted = ::granted)
        if (missing.isNotEmpty()) {
            return blocked(kind, WirelessNotice.PermissionsDenied(missing, permanently = false), AutoHold.PERMISSIONS_MISSING)
        }
        val carHotspot = wirelessPrefs.carHotspotSettings()
        if (wirelessPrefs.carHotspot && carHotspot == null) {
            return blocked(kind, WirelessNotice.StartFailed(CAR_HOTSPOT_MISSING), AutoHold.START_FAILED)
        }
        if (useUsb && usb == null) {
            prepareUsbBluetooth(kind, identity.host.deviceName, waitForWired = canPauseWired, resumeWiredAfter = resumeWiredAfter)
            return
        }
        val adapter = if (usb == null) {
            val system = BluetoothStatus.adapter(app)
                ?: return blocked(kind, WirelessNotice.BluetoothUnsupported, AutoHold.BLUETOOTH_OFF)
            if (BluetoothStatus.state(system) != BluetoothStatus.State.ON) {
                return blocked(kind, WirelessNotice.BluetoothOff, AutoHold.BLUETOOTH_OFF)
            }
            system
        } else null
        val bluetooth = if (usb == null) systemBluetoothChoice()
            else BluetoothChoice(usb.address, BluetoothSource.USB_ADAPTER)
        val address = bluetooth.address
            ?: return blocked(kind, WirelessNotice.BluetoothAddressMissing, AutoHold.BLUETOOTH_ADDRESS_MISSING)
        val addressMismatch = bluetooth.source == BluetoothSource.MANUAL && BluetoothAddressPolicy.isLocallyAdministered(address)
        if (addressMismatch) {
            Log.w(TAG, "用的是手填的蓝牙地址；它像是编出来的地址，不是车机真实地址时扫码后不会有反应")
        }
        val wifi = WifiStatus.read(app)
        val trustStore = try {
            FileTrustStore.open(if (usb == null) trustDir else usbTrustDir)
        } catch (e: TrustStoreCorruptException) {
            return blocked(kind, WirelessNotice.TrustStoreCorrupt(e.message.orEmpty(), usb != null), AutoHold.START_FAILED)
        } catch (e: IOException) {
            return blocked(kind, WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName), AutoHold.START_FAILED)
        }
        if (kind != Kind.MANUAL && trustStore.peerCount == 0) {
            return blocked(kind, WirelessNotice.StartFailed("没有配对过的手机"), AutoHold.NO_PAIRED_PHONE)
        }
        val fullScreen = settings.fullScreen
        val display = try {
            DisplayPlan.resolve(
                io.github.gcbond.openhc.connection.DisplayArea.screenFor(app, fullScreen),
                io.github.gcbond.openhc.connection.ResolutionChoice.Auto,
                settings.fps,
                settings.uiScalePercent,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("屏幕参数不对：${e.message}"), AutoHold.START_FAILED)
        }
        io.github.gcbond.openhc.connection.DisplayArea.activeFullScreen = fullScreen
        Log.i(TAG, "画布 ${display.width}x${display.height}（全屏${if (fullScreen) "开" else "关"}，界面大小 ${settings.uiScalePercent}%）")
        val clarity = ClarityPreferences(app).clarity
        val audio = AudioPreferences(app).toSettings()
        val beacon = adapter?.let { beaconPlan(kind, it) }
        if (kind == Kind.AUTO && beacon == null) {
            return blocked(kind, WirelessNotice.StartFailed("发不了 BLE 广播"), AutoHold.ADVERTISING_UNSUPPORTED)
        }
        val config = try {
            WirelessReceiverConfig(
                identity = identity,
                bluetoothAddress = address,
                display = display.withClarity(clarity),
                trustStore = trustStore,
                supportsUsb = true,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                timeouts = WirelessNetworkPlan.timeouts(legacyUsbBluetooth = usb != null && sdk in 16..17, carHotspot = carHotspot != null),
                audio = audio,
                trustedReconnectOnly = kind == Kind.USB_BOOT,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("配置不合法：${e.message}"), AutoHold.START_FAILED)
        }
        if (!requestForeground()) {
            return blocked(kind, WirelessNotice.StartFailed(FOREGROUND_FAILED), AutoHold.FOREGROUND_UNAVAILABLE)
        }

        cancelAutoRetry()
        val preparing = usbPreparation
        val current = Attempt(
            preparing?.id ?: ++attemptCounter, kind, config, adapter, identity.host, beacon, bluetoothTrigger, reconnect,
            preparing?.resumeWiredAfter ?: resumeWiredAfter, dial, carHotspot, usb?.session,
        )
        attempt = current
        usbPreparation = null
        // 点「开始」顺带拨的也记进拨号规则：自动拨号不再叠着拨这台手机。
        (reconnect ?: dial)?.let { triggers.commitDial(it.address, SystemClock.elapsedRealtime()) }
        inputTarget = current
        val trigger = when (kind) {
            Kind.AUTO -> "等已配对的手机回连"
            Kind.USB_BOOT -> "CM591 自动发现"
            Kind.RECONNECT -> "车机主动回连"
            Kind.MANUAL -> "用户开始"
        }
        val beaconDescription = if (kind == Kind.USB_BOOT) "待 USB BLE 广播" else beacon?.let {
            "开（重新发布 ${it.republishMillis / 1000} 秒，GATT ${if (it.gatt) "开" else "关"}${if (it.declareRandomAddress) "，声明随机地址" else ""}）"
        } ?: "不发"
        DiagnosticLog.log(
            TAG,
            "第 ${current.id} 次无线连接（$trigger）：" +
                "蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}，系统 ${Build.VERSION.SDK_INT}，$wifi，" +
                "已配对手机 ${trustStore.peerCount} 台，声音 ${audio ?: "关"}，" +
                "手机加入的网络 ${if (carHotspot != null) "车机自带热点（$carHotspot）" else "本地热点"}，" +
                "广播 $beaconDescription",
        )
        DiagnosticLog.log(TAG, "第 ${current.id} 次无线连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        // 蓝牙的现状一起记下来：开监听失败时（安卓 4.4 上只报「Error: -1」）要靠这几项判断是权限、多用户还是协议栈不支持。
        if (adapter != null) {
            DiagnosticLog.log(TAG, "第 ${current.id} 次无线连接的蓝牙现状：${RfcommListeners.environment(adapter)}")
        }
        setAutoHold(null)
        apply(
            WirelessSignal.AttemptStarted(
                current.id,
                addressMismatch,
                autoReconnect = kind.automaticListener,
                bluetoothAddress = address,
                bluetoothSource = bluetooth.source,
                usingCarHotspot = carHotspot != null,
            ),
        )
        startRunnerWhenReady(current)
    }

    /** 先初始化 HCI 但暂不启用经典蓝牙扫描或 BLE，避免手机已开始计时、车机才去等冷启动。 */
    private fun startRunnerWhenReady(current: Attempt) {
        if (current !== attempt || current.tearingDown) return
        val now = SystemClock.elapsedRealtime()
        val automatic = current.kind == Kind.USB_BOOT
        if (automatic) {
            if (!BootStart.usbDiscoveryWanted(app)) return stopDisabledUsbDiscovery()
            if (cableHandoffActive || wiredActive() || phoneOnCable()) {
                if (current.phoneArrival.tryYield()) endUsbDiscovery(current, "检测到手机插线或有线连接，取消 CM591 自动发现")
                return
            }
        }
        val settleSeconds = wirelessPrefs.usbBootDelaySeconds
        // 本地热点（旧接口）在开机后 30 秒内开不稳：系统 Wi-Fi 服务还没初始化完，热点会被收回、或者
        // 网卡一直拿不到 IPv4（2026-12-09 日志：19～21 秒开的热点 3/5 次失败，30 秒开的 8/8 次成功）。
        // 热点是这条连接必须的，所以这次发现整体等够 30 秒；选「车机自带热点」时不碰本地热点，仍按设置的时间起。
        val hotspotFloorMs =
            if (automatic && current.carHotspot == null) WirelessNetworkPlan.HOTSPOT_BOOT_SETTLE_MILLIS else 0L
        val settleMs = maxOf(settleSeconds * 1000L, hotspotFloorMs)
        val remaining = UsbBootDiscoveryPolicy.coldBootDelayMs(now, automatic, settleMs)
        if (remaining > 0) {
            val task = Runnable { post { startRunnerWhenReady(current) } }
            current.coldBootStart = task
            val why = if (settleMs > settleSeconds * 1000L) {
                "本地热点要等开机后 ${settleMs / 1000} 秒才稳，比设置里的 ${settleSeconds} 秒晚"
            } else {
                "设定开机后 ${settleSeconds} 秒广播"
            }
            DiagnosticLog.log(TAG, "[${current.id}] CM591 冷启动缓冲：已开机 ${now}ms，再等 ${remaining}ms（$why）开始经典蓝牙监听和 BLE 发现")
            handler.postDelayed(task, remaining)
            return
        }
        current.coldBootStart = null
        if (automatic) {
            if (usbBootRetryBudget == null) usbBootRetryBudget = UsbBootDiscoveryPolicy.RetryBudget(now)
            DiagnosticLog.log(TAG, "[${current.id}] CM591 开始自动发现（开机后 ${now}ms）")
        }
        current.runner.start()
        watchTermination(current)
    }

    private fun systemBluetoothChoice(): BluetoothChoice {
        val systemAddress = DeviceInfo.systemBluetoothAddress(app)
        val choice = BluetoothAddressPolicy.chooseForWireless(systemAddress, settings.manualBluetoothAddress)
        if (choice.source == BluetoothSource.MANUAL && systemAddress != null && systemAddress != choice.address) {
            Log.i(TAG, "手填的蓝牙地址和系统里读到的不一致，按手填的来（系统读到的是 $systemAddress）")
        }
        return choice
    }

    private fun prepareUsbBluetooth(kind: Kind, name: String, waitForWired: Boolean, resumeWiredAfter: Boolean) {
        val pending = UsbPreparation(++attemptCounter, kind, name, waitForWired).also { it.resumeWiredAfter = resumeWiredAfter }
        usbPreparation = pending
        apply(
            WirelessSignal.AttemptStarted(
                pending.id,
                autoReconnect = kind.automaticListener,
                bluetoothSource = BluetoothSource.USB_ADAPTER,
            ),
        )
        if (!waitForWired) return continueUsbPreparation(pending)
        pauseWiredForUsbBluetooth { paused ->
            post {
                if (usbPreparation !== pending) return@post
                pending.waitingForDecision = false
                pending.resumeWiredAfter = pending.resumeWiredAfter || paused
                if (paused || pending.closing) continueUsbPreparation(pending)
                else stopUsbPreparation(pending, WirelessNotice.WiredActive)
            }
        }
    }

    private fun continueUsbPreparation(pending: UsbPreparation) {
        if (usbPreparation !== pending) return
        if (pending.session != null || pending.waitingForDecision || (pending.resumeWiredAfter && wiredActive())) return
        if (pending.closing) return finishUsbPreparation(pending, pending.notice)
        if (!wirelessPrefs.usbBluetooth || wirelessPrefs.wiredOnly) return stopUsbPreparation(pending)
        if (pending.kind == Kind.USB_BOOT && !BootStart.usbDiscoveryWanted(app)) {
            return stopUsbPreparation(pending)
        }
        if (wiredActive() || phoneOnCable()) return stopUsbPreparation(pending, WirelessNotice.WiredActive)
        val usb = UsbBluetoothSession(app, pending.bluetoothName, object : UsbBluetoothSession.Callback {
            override fun onReady(source: UsbBluetoothSession, address: String) = post {
                if (usbPreparation !== pending || pending.closing || source.isTerminated) return@post
                begin(pending.kind, usb = UsbReady(source, address))
            }

            override fun onClosed(source: UsbBluetoothSession, problem: String?) = post {
                onUsbBluetoothClosed(pending, source, problem)
            }
        }, bootDiscovery = pending.kind == Kind.USB_BOOT) {
            DiagnosticLog.log("OpenHC-UsbBluetooth", "[${pending.id}] $it")
        }
        pending.session = usb
        usb.start()
    }

    private fun stopUsbPreparation(pending: UsbPreparation, notice: WirelessNotice? = null) {
        if (pending.closing) return
        pending.closing = true
        pending.notice = notice
        apply(WirelessSignal.StopRequested)
        val usb = pending.session
        if (usb == null || usb.isTerminated) {
            if (!pending.waitingForDecision && (!pending.resumeWiredAfter || !wiredActive())) finishUsbPreparation(pending, notice)
        } else {
            usb.close()
        }
    }

    private fun finishUsbPreparation(pending: UsbPreparation, notice: WirelessNotice?) {
        usbPreparation = null
        if (notice == null) apply(WirelessSignal.AttemptFinished(WirelessEndCause.UserStop)) else block(notice)
        refreshIdleStatus("USB 蓝牙准备结束")
        if (pending.kind == Kind.USB_BOOT) usbBootRetryBudget = null
        restoreWiredAfterWireless(pending.resumeWiredAfter, pending.kind == Kind.USB_BOOT && notice != null)
    }

    private fun onUsbBluetoothClosed(pending: UsbPreparation, source: UsbBluetoothSession, problem: String?) {
        if (usbPreparation === pending) {
            val notice = if (pending.closing) pending.notice else problem?.let { WirelessNotice.StartFailed(it) }
            finishUsbPreparation(pending, notice)
            return
        }
        val current = attempt?.takeIf { it.usb === source } ?: return
        if (problem != null) DiagnosticLog.log(TAG, "[${current.id}] $problem")
        if (!current.tearingDown && !current.phoneOnWifi) {
            current.causes.onFailure(problem ?: "USB 蓝牙连接已关闭")
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else maybeFinish(current)
    }

    private fun granted(permission: String) = WirelessPermissionCheck.granted(app, permission)

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: WirelessNotice) {
        usbPreparation?.let { return stopUsbPreparation(it, notice) }
        DiagnosticLog.log(TAG, "无线连接不能开始（安卓 API ${Build.VERSION.SDK_INT}）：$notice")
        apply(WirelessSignal.Blocked(notice))
        releaseForeground()
    }

    /** 开始不了：用户开始的显示原因；自动进入的只记日志、界面上一行说明。 */
    private fun blocked(kind: Kind, notice: WirelessNotice, hold: AutoHold) {
        if (kind == Kind.MANUAL || kind == Kind.USB_BOOT) return block(notice)
        Log.i(TAG, "自动回连这次不进入等待：$hold（$notice）")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 这次连接发不发广播、怎么发：被动等待或用户开始扫码时发，没配对或删过车机的手机可通过「发现车机」提醒连接；
     * 车机主动回连不发。这个入口只管系统蓝牙，要求 Android 5.0+、广播权限及车机支持；USB 的开机发现独立处理。
     */
    private fun beaconPlan(kind: Kind, adapter: BluetoothAdapter): ReconnectBeacon.Options? {
        // 经典蓝牙扫码不依赖 BLE；老系统也不加载 API 21 才有的广告组件。
        if (kind == Kind.RECONNECT || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return null
        val missing = WirelessPermissions.advertise(Build.VERSION.SDK_INT).filterNot { granted(it) }
        if (missing.isNotEmpty()) {
            Log.i(TAG, "没有蓝牙广播权限，这次不发广播（${if (kind == Kind.AUTO) "不进入等待" else "仍可扫码"}）")
            return null
        }
        val support = BleBeacon.support(adapter)
        if (support !is BleBeacon.Support.Available) {
            Log.w(TAG, "这台车机发不了 BLE 广播：$support，已配对的手机不能自动回连，只能扫码")
            return null
        }
        return ReconnectBeacon.Options(
            gatt = wirelessPrefs.gattServer,
            republishMillis = wirelessPrefs.republishSeconds * 1000L,
            declareRandomAddress = wirelessPrefs.declareRandomAddress,
        )
    }

    // ---------------------------------------------------------------- 自动连接手机

    /** 更新空闲时的一行说明（「自动连接手机」能不能起作用）；没有连接时退出前台。 */
    private fun refreshIdleStatus(why: String) {
        if (attempt != null || usbPreparation != null || autoRetry != null) return
        lastWiredActive = wiredActive()
        var hold = when {
            wirelessPrefs.wiredOnly -> AutoHold.WIRED_ONLY
            wirelessPrefs.usbBluetooth -> AutoHold.USB_MANUAL
            else -> ReconnectPolicy.hold(reconnectConditions())
        }
        if (hold == AutoHold.READY && userStopped) hold = AutoHold.PAUSED_BY_USER
        if (hold != state.value.autoHold) Log.i(TAG, "自动连接手机（$why）：$hold")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 界面在前台时（回到前台、开机自动打开、从设置页回来）拨最近连成功的那台。能查到手机蓝牙连没连着车机时只在连着时拨，
     * 有线在等插线也请它让出；查不到时照拨（手机不在就连不上，热点要等连上手机的蓝牙才开，不碰车机 WiFi），但不打断有线。
     */
    private fun dialFromUi(why: String) {
        refreshIdleStatus(why)
        if (attempt != null || usbPreparation != null || waitingForUi || !wirelessPrefs.systemBluetoothAutoConnect || wirelessPrefs.wiredOnly) return
        if (userStopped) {
            Log.i(TAG, "点过停止，回到界面不自动拨；手机蓝牙重新连上车机时再拨（$why）")
            return
        }
        val last = wirelessPrefs.lastPhone ?: return
        val connected = BluetoothStatus.adapter(app)?.let { phoneConnected(it, last) }
        if (connected == false) {
            Log.i(TAG, "最近那台手机的蓝牙没连着车机，不拨（$why）")
            return
        }
        if (connected == null && wiredActive()) {
            Log.i(TAG, "查不到手机蓝牙连没连着、有线在进行：不拨（$why）")
            return
        }
        when (val decision = triggers.onUiShown(last, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial ->
                beginReconnect(decision.address, "$why（手机蓝牙${if (connected == true) "连着" else "连没连着查不到"}）", preemptWired = connected == true)
            is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "不自动拨（$why）：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothConnected(address: String) {
        Log.i(TAG, "手机蓝牙连上了车机（${MacText.mask(address)}）")
        when (val decision = triggers.onBluetoothConnected(address, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial -> beginReconnect(decision.address, "手机蓝牙连上了", preemptWired = true)
            is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "手机蓝牙连上了，不拨：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothDisconnected(address: String) {
        triggers.onBluetoothDisconnected(address)
        // 认识的手机蓝牙断开：点过的停止只管到这次蓝牙连接为止。
        if (userStopped && wirelessPrefs.knownPhones.any { it.equals(address, ignoreCase = true) }) {
            userStopped = false
            refreshIdleStatus("手机蓝牙断开了")
        }
    }

    /**
     * 车机主动回连（任意线程）：马上拨蓝牙地址为 [address] 的手机，不看「自动连接手机」开关和记录。给调试入口用；
     * 真的拨出去了同样计入冷却和这次蓝牙连接（[ReconnectTriggers.commitDial]，在 [begin] 里记）。
     */
    fun reconnectPhone(address: String, why: String) = post {
        beginReconnect(address, why, preemptWired = true)
    }

    /**
     * 拨 [address]：先判前置条件（不满足只在界面上一行说明，不弹界面），有线在等插线时按 [preemptWired] 请它让出，
     * 界面不在前台先带到前台、等 [SURFACE_WAIT_MS] 后确认界面真出来了再拨（出不来就不拨：开不了热点，拨了也白拨、手机还会记一次失败）。
     * [resumeWiredAfter]：有线是为这次让出来的，这次没拨成、或连接结束后让有线回到等插线。
     * 真的开始拨了才记进拨号规则（[begin] 里 [ReconnectTriggers.commitDial]），没拨成不占名额。
     */
    private fun beginReconnect(address: String, why: String, preemptWired: Boolean, resumeWiredAfter: Boolean = false) {
        if (cableHandoffActive) return
        fun giveUp() {
            if (resumeWiredAfter && !cableHandoffActive && !wiredActive()) {
                Log.i(TAG, "这次没拨成，让有线回到等插线")
                resumeWiredWaiting()
            }
        }
        if (wirelessPrefs.usbBluetooth) {
            if (attempt == null && usbPreparation == null) giveUp()
            return
        }
        if (attempt != null || usbPreparation != null || waitingForUi) {
            Log.i(TAG, "已经有连接在进行或在等界面，不拨手机（$why）")
            return
        }
        val hold = ReconnectPolicy.hold(reconnectConditions(forDial = true)).takeUnless { it == AutoHold.READY }
        if (hold != null) {
            Log.i(TAG, "不拨手机（$why）：$hold")
            setAutoHold(hold)
            return giveUp()
        }
        if (wiredActive()) {
            if (preemptWired && wiredWaitingForPhone()) {
                Log.i(TAG, "有线在等插线：请它先停下，改为车机主动拨手机（$why）")
                pendingAfterWired = PendingReconnect(address, why)
                stopWiredWaiting()
            } else {
                Log.i(TAG, "有线连接在进行，不拨手机（$why）")
                setAutoHold(AutoHold.WIRED_ACTIVE)
            }
            return
        }
        if (phoneOnCable()) {
            Log.i(TAG, "手机插着数据线，有线优先，不拨手机（$why）")
            return giveUp()
        }
        val adapter = BluetoothStatus.adapter(app)
        val name = adapter?.let { phoneName(it, address) }
        if (name == null) {
            Log.i(TAG, "${if (adapter == null) "车机没有蓝牙" else "读不到这台手机的蓝牙名"}，不拨（$why）")
            return giveUp()
        }
        cancelAutoRetry()
        val target = ReconnectTarget(address, name)
        if (!surfaceUi(why)) {
            Log.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why")
            begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
            if (attempt == null) giveUp()
            return
        }
        Log.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why；界面带到前台 $SURFACE_WAIT_MS 毫秒后再拨")
        waitingForUi = true
        handler.postDelayed({
            waitingForUi = false
            when {
                cableHandoffActive || attempt != null || wiredActive() -> Log.i(TAG, "等界面时已经有连接在进行，不拨了")
                phoneOnCable() -> giveUp()
                !uiVisible() -> {
                    Log.i(TAG, "界面没能打开（多半缺悬浮窗权限或被系统拦了），这次不拨：开不了热点")
                    setAutoHold(AutoHold.UI_NOT_SHOWN)
                    giveUp()
                }
                else -> {
                    begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
                    if (attempt == null) giveUp()
                }
            }
            syncHotspotStandby()
        }, SURFACE_WAIT_MS)
    }

    private fun uiVisible(): Boolean = (app as? OpenHcApp)?.uiVisibility?.visible != false

    /**
     * 车机主动回连前把界面带到前台；界面已经在前台返回 false，否则发出打开请求后返回 true。
     *
     * 一是车主要看到投屏；二是安卓 10 起定位权限是「使用期间允许」，只有界面在前台才算数（前台服务不算），
     * 界面不在前台时系统不让开热点（2026-11-22 实车：手机蓝牙连上触发、界面在后台，认证通过后开热点被拒
     * 「does not have Coarse/Fine Location permission」）。安卓 10 起后台打开界面要悬浮窗权限，没有时请求不报错、界面不出来。
     */
    private fun surfaceUi(why: String): Boolean {
        if (uiVisible()) return false
        Log.i(
            TAG,
            "车机主动回连：界面不在前台，先带到前台（$why）" + if (overlayGranted()) "" else "；没有悬浮窗权限，多半被系统拦下",
        )
        try {
            app.startActivity(BootStart.surfaceIntent(app))
        } catch (e: RuntimeException) {
            Log.w(TAG, "带不到前台：${e.javaClass.simpleName}：${e.message}")
        }
        return true
    }

    private fun overlayGranted(): Boolean = !BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) || BootStart.canDrawOverlays(app)

    /** 车机蓝牙记下的这台手机的名字（请手机开认证子通道时当业务标签；实车只验证过和手机蓝牙名一致的情况）。 */
    @SuppressLint("MissingPermission")
    private fun phoneName(adapter: BluetoothAdapter, address: String): String? = try {
        adapter.getRemoteDevice(address).name?.takeIf { it.isNotBlank() }
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: SecurityException) {
        null
    }

    /**
     * 这台手机的经典蓝牙现在连没连着车机。用的是系统的隐藏接口（BluetoothDevice.isConnected），拿不到时返回 null（不知道）。
     */
    private fun phoneConnected(adapter: BluetoothAdapter, address: String): Boolean? = try {
        val device = adapter.getRemoteDevice(address)
        (android.bluetooth.BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean).also {
            Log.i(TAG, "手机蓝牙连着车机：$it（${MacText.mask(address)}）")
        }
    } catch (e: Exception) {
        Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
        null
    } catch (e: RuntimeException) {
        Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
        null
    }

    /** 清单里「手机蓝牙连上」的入口：开关开着、没开只用数据线连接时启用。 */
    private fun syncBluetoothReceiver() {
        BluetoothConnectionReceiver.sync(app, BluetoothTrigger.listens(wirelessPrefs.systemBluetoothAutoConnect, wirelessPrefs.wiredOnly))
    }

    /**
     * 判断「自动连接手机」时的条件快照。[forDial]：马上要拨（触发规则已经定了拨谁），不再看开关、记录和悬浮窗（悬浮窗另看界面出没出来），
     * 有线在进行另外处理。
     */
    private fun reconnectConditions(forDial: Boolean = false): ReconnectPolicy.Conditions {
        val adapter = BluetoothStatus.adapter(app)
        val sdk = Build.VERSION.SDK_INT
        val address = BluetoothAddressPolicy.chooseForWireless(DeviceInfo.systemBluetoothAddress(app), settings.manualBluetoothAddress).address
        return ReconnectPolicy.Conditions(
            enabled = forDial || wirelessPrefs.connectOnBluetooth,
            wiredOnly = wirelessPrefs.wiredOnly,
            wiredActive = !forDial && wiredActive(),
            hotspotSupported = hotspotSupported(sdk),
            identityLoaded = IdentityLoader.load(app) is IdentityLoader.Result.Loaded,
            bluetoothAddressKnown = address != null,
            bluetoothOn = BluetoothStatus.state(adapter) == BluetoothStatus.State.ON,
            permissionsGranted = WirelessPermissions.missing(sdk) { granted(it) }.isEmpty(),
            knownPhones = if (forDial) 1 else wirelessPrefs.knownPhones.size,
            overlayGranted = forDial || overlayGranted(),
        )
    }

    private fun hotspotSupported(sdk: Int): Boolean =
        WirelessNetworkPlan.hotspotSupported(sdk, wirelessPrefs.carHotspot, LegacyHotspot::available)

    private fun cancelUsbBootProbe() {
        val probe = usbBootProbe ?: return
        handler.removeCallbacks(probe)
        usbBootProbe = null
    }

    private fun cancelAutoRetry(): Boolean {
        val retry = autoRetry ?: return false
        handler.removeCallbacks(retry)
        autoRetry = null
        autoRetryPending = false
        notifyHost()
        return true
    }

    private fun setAutoHold(hold: AutoHold?) {
        apply(WirelessSignal.AutoHoldChanged(hold))
    }

    private fun yieldAutoWaiting(why: String) {
        val current = attempt ?: return
        if (!current.kind.automaticListener || current.tearingDown || !current.phoneArrival.tryYield()) return
        yieldWaiting(current, why)
    }

    /** 调用方已经抢到让出权：后续蓝牙事件不能反过来阻止有线。 */
    private fun yieldWaiting(current: Attempt, why: String) {
        DiagnosticLog.log(TAG, "$why，第 ${current.id} 次无线连接尚未接到手机，让给有线")
        current.stopReason = StopReason.YIELD
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
    }

    /** 下一个广播序列号。 */
    private fun nextBeaconSequence(): Int {
        beaconSequence = BleAdvertisement.nextSequence(beaconSequence)
        return beaconSequence
    }

    // ---------------------------------------------------------------- 一次连接

    /** 这次连接是怎么开始的。 */
    private enum class Kind {
        /** 用户点了开始（或清除配对记录后重新开始）。 */
        MANUAL,

        /** 自动进入的「等已配对的手机回连」。 */
        AUTO,

        /** 开机后经 CM591 发发现广播，只接已配对的手机。 */
        USB_BOOT,

        /** 车机主动回连：车机去拨已配对的手机（手机蓝牙连上车机时、或调试入口），不发广播、不出二维码。 */
        RECONNECT;

        val automaticListener: Boolean get() = this == AUTO || this == USB_BOOT
    }

    /** 车机主动回连要拨的手机：蓝牙地址和设备名（请手机开认证子通道时的业务标签）。 */
    private class ReconnectTarget(val address: String, val name: String)

    /** 有线在等插线时来了要拨的手机：等有线停好后再拨。 */
    private class PendingReconnect(val address: String, val why: String)

    private class UsbPreparation(val id: Int, val kind: Kind, val bluetoothName: String, var waitingForDecision: Boolean) {
        var session: UsbBluetoothSession? = null
        var resumeWiredAfter = false
        var closing = false
        var notice: WirelessNotice? = null
    }

    private class UsbReady(val session: UsbBluetoothSession, val address: String)

    /** 本机为什么停掉这次连接（会话自己结束的为 null）。决定之后自动回连多久再来。 */
    private enum class StopReason {
        USER,

        /** 让给有线。 */
        YIELD,

        /** 按新设置重开等待。 */
        RESTART,

        /** 关掉了自动回连。 */
        AUTO_OFF,

        /** 前台服务起不来或被系统结束：等界面回到前台再试。 */
        SERVICE_GONE,
    }

    private inner class Attempt(
        val id: Int,
        val kind: Kind,
        config: WirelessReceiverConfig,
        adapter: BluetoothAdapter?,
        val hostIdentity: HostIdentity,
        beaconOptions: ReconnectBeacon.Options?,
        /** 这次等待是这台手机的经典蓝牙连上才开始的（地址），其他为 null。 */
        val bluetoothTrigger: String?,
        /** 车机主动回连的目标（[Kind.RECONNECT]），其他为 null。 */
        reconnect: ReconnectTarget?,
        /** 有线是为这次让出来的：结束后让有线回到等插线。 */
        val resumeWiredAfter: Boolean = false,
        /** 扫码等待时同时由车机去拨的手机（[Kind.MANUAL] 点「开始」时），其他为 null。 */
        val dial: ReconnectTarget? = null,
        /** 这次不开本地热点，用车主已经打开的车机自带热点（设置里选了「车机自带热点」）。 */
        val carHotspot: CarHotspotSettings? = null,
        val usb: UsbBluetoothSession? = null,
    ) {
        /** 投屏开始过。 */
        var projected = false
        @Volatile var phoneOnWifi = false
        @Volatile var appHotspotRequested = false

        /** CM591 发现广播已发出：同步预热热点，手机确认后直接加入，不再等认证通过才开。 */
        @Volatile var discoveryAdvertising = false

        /**
         * 分阶段时刻（单调时钟毫秒，0 = 没到这一步）：广播确认、手机蓝牙连上、认证通过、热点就绪、
         * 协商确认、连接串发出、手机连上热点上的控制端口、设备会话就绪、PLAY 被接受、第一帧。
         * 只给收尾时那条耗时摘要用；都在调度线程上写。
         */
        var advAt = 0L
        var phoneBluetoothAt = 0L
        var authAt = 0L
        var networkAt = 0L
        var negotiatedAt = 0L
        var infoSentAt = 0L
        var phoneWifiAt = 0L
        var sessionReadyAt = 0L
        var playAt = 0L
        var videoAt = 0L
        var timingLogged = false

        /** 这次连的手机的蓝牙地址：主动回连时是拨的那台，扫码时手机经蓝牙连上来才知道；投屏开始后记进「连成功过的手机」。 */
        var phoneAddress: String? = reconnect?.address

        val sink = ForwardingSink()
        val startedAt = SystemClock.elapsedRealtime()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上经桥接发给手机。 */
        val keys = MediaKeys.Target("无线 #$id") { key ->
            if (!tearingDown) runner.submit { MediaKeys.sendNow("无线 #$id", key, bridge::sendInput) }
        }
        val mediaKeysDeclared = config.mediaKeyInput

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。日志里的连接编号加上偏移，和有线的区分开。
         * 车机这边的焦点变化投到协议线程上经桥接发给手机。
         */
        val audio: AudioOutput = AudioOutput(
            app, AUDIO_ID_BASE + id,
            wireless = true,
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
        ) { change -> runner.submit { bridge.sendAudioFocus(change) } }
        val session: WirelessReceiverSession = WirelessReceiverSession(config, sink, audio)
        private val results = RunnerResults()
        val executor = WirelessPlatformExecutor(
            openRfcomm = { name, uuid, events ->
                usb?.listen(name, uuid, events)
                    ?: RfcommServer(checkNotNull(adapter), name, uuid, events, "OpenHC-Rfcomm-$id")
            },
            dialRfcomm = { address, uuid, channel, events ->
                val byChannel = channel.takeUnless { DebugOverrides.forceRfcommSdp }
                if (channel != null && byChannel == null) Log.i(TAG, "[$id] 调试开关：认证子通道改按 SDP 查")
                RfcommClient(checkNotNull(adapter), address, uuid, events, "OpenHC-Wireless-$id-dial", byChannel)
            },
            // 会话在手机认证通过后才要热点；无线开着时热点已经先开好留着，这里直接接手。之前排的「恢复车机 WiFi」作废。
            startHotspot = { events ->
                val car = carHotspot
                if (car != null) {
                    // 车主的热点配置不会被替换或在停止投屏时关闭，也不排「恢复车机 WiFi」。
                    CarHotspot(app, car, events) {
                        val line = "[$id] 车机热点：$it"
                        if (usb != null) DiagnosticLog.log(TAG, line) else Log.i(TAG, line)
                    }
                } else {
                    // 收尾已经开始（停止之前排着的认证通过才走到这里）：别把收尾马上要排的复查取消掉。
                    if (!tearingDown) {
                        appHotspotRequested = true
                        wifiRestore.onHotspotRequested()
                    }
                    LocalHotspotOwner.get(app).create(events, recoverMissingIpv4 = usb != null && Build.VERSION.SDK_INT in 16..17) {
                        val line = "[$id] 应用热点：$it"
                        if (usb != null && Build.VERSION.SDK_INT in 16..17) DiagnosticLog.log(TAG, line)
                        else Log.i(TAG, line)
                    }
                }
            },
            results = results,
            onEvent = { event -> onWirelessEvent(this, event) },
            log = {
                if (usb != null) DiagnosticLog.log(TAG, "[$id] $it") else Log.i(TAG, "[$id] $it")
            },
        )
        val bridge: WirelessRunnerBridge = WirelessRunnerBridge(
            session,
            reconnect?.let { target -> { now: Long -> session.startReconnect(target.address, target.name, now) } }
                ?: dial?.let { target -> { now: Long -> session.startWithDial(target.address, target.name, now) } }
                ?: session::start,
        ) { output -> executor.execute(output) }
        val runner: SocketRunner = SocketRunner(
            bridge,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "OpenHC-Wireless-$id", log = { Log.i(TAG, "[$id] 执行器：$it") }),
        )
        val causes = WirelessEndTracker()
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        val phoneArrival = WirelessPhoneArrival()
        var stopReason: StopReason? = null
        @Volatile var coldBootStart: Runnable? = null

        val usbDiscoveryTimeout = Runnable {
            post {
                if (phoneArrival.tryYield()) endUsbDiscovery(this, "开机发现等待超时；可手动开始扫码")
            }
        }

        /** BLE 广播和 GATT 服务端；这次不发广播为 null。只在调度线程上用。 */
        val beacon: ReconnectBeacon? = beaconOptions?.let { options ->
            ReconnectBeacon(
                context = app,
                adapter = checkNotNull(adapter),
                host = hostIdentity,
                options = options,
                sequence = { nextBeaconSequence() },
                handler = handler,
                onStatus = { status -> onBeaconStatus(this, status) },
                log = { Log.i(TAG, "[$id] 广播：$it") },
            )
        }

        /** 协议线程建、调度线程收尾时关。 */
        @Volatile
        var videoDecoder: VideoDecoder? = null

        @Volatile
        var inputReady = false

        init {
            results.runner = runner
            results.bridge = bridge
            bridge.attach(runner)
        }
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件（TCP 段与认证），在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.PhoneConnected) current.phoneOnWifi = true
        if (event is SessionEvent.Diagnostic) {
            Log.d(TAG, "[${current.id}] $event")
            // DMSDP 层的诊断（手机回了什么、没认出来的消息、SETUP 应答原文）必须落盘：
            // 车机读不到 logcat，只有写进诊断文件用户才能发出来。其它层的诊断量大、多为过程噪声，
            // 仍旧只进 logcat。
            // USB 车机另外保留认证层自己的摘要（标志、消息类型、状态），不写 PIN 或认证报文。
            if (event.layer == SessionLayer.DMSDP || (current.usb != null && event.layer == SessionLayer.AUTH)) {
                DiagnosticLog.log(TAG, "[${current.id}] $event")
            }
        } else {
            Log.i(TAG, "[${current.id}] $event")
            DiagnosticLog.log(TAG, "[${current.id}] $event")
        }
        // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
        if (event is SessionEvent.VideoNegotiated) prepareDecoder(current, event.video)
        // 回车机桌面（点「车机」图标）：在协议线程上直接投给界面层，不等调度线程。
        if (event is SessionEvent.DeviceSessionReady) CarHome.onDeviceSessionReady()
        if (event is SessionEvent.ProjectionPaused) CarHome.onProjectionPaused("无线 #${current.id}")
        post { onSessionEvent(current, event) }
    }

    /** 无线事件，在协议线程上（经执行器转来）。 */
    private fun onWirelessEvent(current: Attempt, event: WirelessEvent) {
        // 先记下蓝牙已接入，不能等界面归并后才阻止插线接管。
        if (event is WirelessEvent.PhoneBluetoothConnected) current.phoneArrival.onConnected()
        Log.i(TAG, "[${current.id}] $event")
        DiagnosticLog.log(TAG, "[${current.id}] $event")
        // 结束原因按发生的先后记，不等调度线程排到。
        if (event is WirelessEvent.Ended) {
            current.causes.onSessionEnded(event.reason)
            // 在收尾之前记：收尾自己会关热点，收尾之后再读就分不清是系统关的还是我们关的。
            val sincePhone = if (current.phoneBluetoothAt != 0L) {
                "手机连上后 ${SystemClock.elapsedRealtime() - current.phoneBluetoothAt}ms"
            } else {
                "手机没连上过"
            }
            DiagnosticLog.log(
                TAG,
                "[${current.id}] 结束瞬间的热点状态：${hotspotStateText()}；IPv4 网卡：${interfaceText()}；$sincePhone（${event.reason}）",
            )
        }
        post {
            if (current !== attempt || current.finished) return@post
            when (event) {
                // 蓝牙控制监听开好了，手机连上来有地方接：这时才挂 GATT、发广播。
                is WirelessEvent.PairingReady -> current.beacon?.onListenerReady()
                WirelessEvent.TrustedReconnectReady -> publishUsbDiscovery(current)
                is WirelessEvent.PhoneBluetoothConnected -> {
                    val now = SystemClock.elapsedRealtime()
                    current.phoneAddress = event.address
                    current.phoneBluetoothAt = now
                    // 用户能看到手机"正在连接"动画的这一刻，热点到底在不在：记下来，省得靠猜。
                    DiagnosticLog.log(TAG, "[${current.id}] 手机蓝牙连上时：${hotspotStateText()}")
                    current.beacon?.stop("手机经蓝牙连上了")
                    if (current.kind == Kind.USB_BOOT) {
                        stopUsbDiscovery(current)
                        apply(WirelessSignal.Beacon(BeaconStatus.Stopped))
                        DiagnosticLog.log(TAG, "[${current.id}] 已接到配对手机的蓝牙控制通道（会话开始后 ${now - current.startedAt}ms）")
                    }
                }
                // 热点和协商的耗时都记下来：预热有没有赶上、手机隔多久发协商请求，都靠这几个点。
                is WirelessEvent.WifiNetworkReady -> current.networkAt = SystemClock.elapsedRealtime()
                is WirelessEvent.DataChannelNegotiated -> current.negotiatedAt = SystemClock.elapsedRealtime()
                is WirelessEvent.ConnectionInfoSent -> current.infoSentAt = SystemClock.elapsedRealtime()
                is WirelessEvent.Ended -> {
                    current.beacon?.stop("连接结束")
                    stopUsbDiscovery(current)
                }
                else -> Unit
            }
            apply(WirelessSignal.Wireless(event))
            if (event is WirelessEvent.Ended) {
                if (current.tearingDown) maybeFinish(current) else teardown(current)
            }
        }
    }

    /** 广播的情况（调度线程上，ReconnectBeacon 回调）。 */
    private fun onBeaconStatus(current: Attempt, status: BeaconStatus) {
        if (current !== attempt || current.finished) return
        if (status is BeaconStatus.Advertising && current.advAt == 0L) {
            current.advAt = SystemClock.elapsedRealtime()
            DiagnosticLog.log(TAG, "[${current.id}] BLE 广播已在发（第 ${status.publishes} 次，开机后 ${current.advAt}ms）")
        }
        if (status is BeaconStatus.Failed) Log.w(TAG, "[${current.id}] 广播发不了：${status.reason}，已配对的手机不能自动回连，只能扫码")
        apply(WirelessSignal.Beacon(status))
    }

    private fun publishUsbDiscovery(current: Attempt) {
        val usb = current.usb ?: return
        if (current.kind != Kind.USB_BOOT || current.tearingDown || current.phoneArrival.phoneConnected) return
        val data = BleAdvertisement.legacyAdvertisingData(BleAdvertisement.payload(current.hostIdentity, nextBeaconSequence()))
        apply(WirelessSignal.Beacon(BeaconStatus.Starting))
        val waitMs = usbBootRetryBudget?.remainingDiscoveryMs(SystemClock.elapsedRealtime()) ?: UsbBootDiscoveryPolicy.DISCOVERY_WAIT_MS
        if (waitMs == 0L && current.phoneArrival.tryYield()) {
            return endUsbDiscovery(current, "开机发现等待超时；可手动开始扫码")
        }
        handler.postDelayed(current.usbDiscoveryTimeout, waitMs)
        usb.startDiscovery(data) { problem ->
            post {
                if (current !== attempt || current.tearingDown || current.phoneArrival.phoneConnected) return@post
                if (problem == null) {
                    val now = SystemClock.elapsedRealtime()
                    // 广播一发出就同步把热点开好：手机确认后通常直接连 WiFi，等认证通过再开容易赶不上。
                    current.discoveryAdvertising = true
                    if (current.advAt == 0L) current.advAt = now
                    DiagnosticLog.log(
                        TAG,
                        "[${current.id}] CM591 已确认启动 BLE 发现广播（间隔 ${UsbBluetoothSession.LE_ADVERTISING_INTERVAL_MS}ms，" +
                            "开机后 ${now}ms，会话准备后 ${now - current.startedAt}ms）；同步预热热点，等经典蓝牙回连",
                    )
                    apply(WirelessSignal.Beacon(BeaconStatus.Advertising(publishes = 1)))
                    maybePagePhone(current, usb)
                } else if (current.phoneArrival.tryYield()) {
                    apply(WirelessSignal.Beacon(BeaconStatus.Failed(problem)))
                    endUsbDiscovery(current, "CM591 没能启动开机发现：$problem；可手动开始扫码")
                }
            }
        }
    }

    /**
     * 车机主动拨号（试验，设置里默认关）：广播一发出就建一条到上次连成功过的手机的 ACL，
     * 看手机自己的 HiCar 会不会马上发起 RFCOMM。只建链路；USB 侧 25 秒没等到就自己断开并重发广播。
     */
    private fun maybePagePhone(current: Attempt, usb: UsbBluetoothSession) {
        if (!wirelessPrefs.pagePhoneOnDiscovery) return
        val address = wirelessPrefs.lastPhone ?: run {
            DiagnosticLog.log(TAG, "[${current.id}] 车机主动拨号：还没有用无线连成功过的手机，跳过")
            return
        }
        DiagnosticLog.log(TAG, "[${current.id}] 车机主动拨号（试验）：向 ${MacText.mask(address)} 申请建一条 ACL，看手机会不会自己发起投屏")
        usb.page(address) { problem ->
            post {
                if (current !== attempt || current.finished) return@post
                val line = if (problem == null) {
                    "车机主动拨号：建链命令已交给控制器，等 ACL 建立"
                } else {
                    "车机主动拨号没成：$problem"
                }
                Log.i(TAG, "[${current.id}] $line")
                DiagnosticLog.log(TAG, "[${current.id}] $line")
            }
        }
    }

    private fun stopUsbDiscovery(current: Attempt) {
        if (current.kind != Kind.USB_BOOT) return
        handler.removeCallbacks(current.usbDiscoveryTimeout)
        current.usb?.stopDiscovery()
    }

    private fun endUsbDiscovery(current: Attempt, notice: String) {
        if (current !== attempt || current.kind != Kind.USB_BOOT || current.tearingDown) return
        DiagnosticLog.log(TAG, "[${current.id}] $notice")
        current.causes.onFailure(notice)
        apply(WirelessSignal.StopRequested)
        teardown(current)
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        val now = SystemClock.elapsedRealtime()
        // 耗时摘要用的时刻，都按事件真正到达的先后记。
        when (event) {
            is SessionEvent.PhoneConnected -> current.phoneWifiAt = now
            is SessionEvent.Authenticated -> {
                current.authAt = now
                // 认证通过、马上要拿热点给手机的时候，热点在不在（手机连上了 TCP 却没画面时主要看这一行）。
                DiagnosticLog.log(TAG, "[${current.id}] 手机认证通过时：${hotspotStateText()}")
            }
            is SessionEvent.DeviceSessionReady -> current.sessionReadyAt = now
            SessionEvent.PlayAccepted -> current.playAt = now
            is SessionEvent.VideoStarted -> current.videoAt = now
            else -> Unit
        }
        apply(WirelessSignal.Session(event))
        when (event) {
            // 投屏开始了才算连成功：记下这台手机，之后「自动连接手机」就会拨它。
            is SessionEvent.VideoStarted -> {
                current.projected = true
                // USB 蓝牙棒连出来的也记下：地址就是手机的公开蓝牙地址，开机发现要拿它主动拨号
                // （原来只记系统蓝牙的，导致 CM591 用户从来没有「连成功过的手机」，主动拨号永远跳过）。
                current.phoneAddress?.let { address ->
                    if (wirelessPrefs.rememberPhone(address)) Log.i(TAG, "记下连成功的手机（${MacText.mask(address)}），之后会自动连它")
                }
                logTiming(current, "投屏开始")
            }
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.mediaKeysDeclared, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            else -> Unit
        }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        val decoder = current.videoDecoder ?: VideoDecoder(DecoderListener(current.id)).also {
            current.videoDecoder = it
            current.sink.target = it
            mutableDecoder.value = it
        }
        // 有视频流了：让音频改用薄缓冲。视频解码到上屏只要 13ms，音频厚缓冲却要 1000ms，
        // 差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
        current.audio.onVideoActive(true)
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onSurfaceRecovery(message: String) {
            DiagnosticLog.log("OpenHC-Projection", "无线 #$attemptId：$message")
        }

        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.DecoderProblem(detail)) }
        }
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-WirelessWatch-${current.id}", isDaemon = true) {
            try {
                while (!current.runner.awaitTermination(WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        current.runner.failure?.let { failure ->
            Log.e(TAG, "第 ${current.id} 次无线连接的执行器意外结束", failure)
            current.causes.onFailure("执行器意外结束：${failure.javaClass.simpleName}：${failure.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        current.tearingDown = true
        current.coldBootStart?.let(handler::removeCallbacks)
        current.coldBootStart = null
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 0. 先停广播：收尾可能要几秒，别让手机这时再按广播连过来。
        current.beacon?.stop("连接收尾")
        stopUsbDiscovery(current)
        // 1. 协议层：会话按顺序收尾（TEARDOWN、关蓝牙、拆 WiFi 网络）；已经结束时立即返回，否则最多阻塞几秒。
        current.runner.close()
        // 2. 声音、解码器：执行器已经停了，不会再有回调。
        current.audio.close()
        current.sink.target = null
        current.videoDecoder?.close()
        current.videoDecoder = null
        mutableDecoder.value = null
        // 3. 平台资源兜底：正常收尾时会话已经逐个关过，这里什么都不剩；执行器意外退出时靠这一步撤掉服务记录、拆 WiFi 网络。
        current.executor.closeAll()
        current.usb?.close()
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown || !current.runner.isTerminated || current.usb?.isTerminated == false) return
        current.finished = true
        // 兜底：广播、GATT、定时一样不留。
        current.beacon?.stop("兜底")
        if (current.beacon?.isClean == false) Log.e(TAG, "[${current.id}] 广播资源没有收干净")
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        Log.i(TAG, "第 ${current.id} 次无线连接已收尾：$cause")
        apply(WirelessSignal.AttemptFinished(cause))
        afterAttempt(current)
    }

    /**
     * 一条分阶段耗时摘要，格式固定、便于实车对照：
     * `连接耗时（投屏开始）：广播 3200ms｜蓝牙 1800ms｜认证 1200ms｜热点 -1500ms｜协商 1000ms｜...｜合计 10700ms（开机后 26000ms）`。
     *
     * 每个数字是与上一阶段的差值；负数表示这一步比上一阶段更早就绪（例如热点是预热好的，认证通过时它早就在了）。
     * 只打一条：投屏开始时打，没到投屏就结束的在收尾时打。
     */
    private fun logTiming(current: Attempt, why: String) {
        if (current.timingLogged) return
        current.timingLogged = true
        val marks = listOf(
            "广播" to current.advAt,
            "蓝牙" to current.phoneBluetoothAt,
            "认证" to current.authAt,
            "热点" to current.networkAt,
            "协商" to current.negotiatedAt,
            "连接串" to current.infoSentAt,
            "入网" to current.phoneWifiAt,
            "会话" to current.sessionReadyAt,
            "PLAY" to current.playAt,
            "首帧" to current.videoAt,
        )
        var last = current.startedAt
        val parts = ArrayList<String>(marks.size + 1)
        for ((label, at) in marks) {
            if (at == 0L) continue
            parts += "$label ${at - last}ms"
            // 热点常常比认证更早就绪：这一格的差值是负的，但后面的阶段仍从较晚的那个时刻算。
            if (at > last) last = at
        }
        val end = if (current.videoAt != 0L) current.videoAt else SystemClock.elapsedRealtime()
        parts += "合计 ${end - current.startedAt}ms（开机后 ${end}ms）"
        val text = "连接耗时（$why）：${parts.joinToString("｜")}"
        Log.i(TAG, "[${current.id}] $text")
        DiagnosticLog.log(TAG, "[${current.id}] $text")
    }

    /** 一次连接收尾之后：回到空闲（更新空闲说明、退出前台）。 */
    private fun afterAttempt(current: Attempt) {
        logTiming(current, if (current.projected) "投屏结束" else "连接结束")
        // 断开时热点到底还在不在：视频/保活 socket 报网络错误时，这一行能区分是热点没了还是手机走了。
        val endedAt = SystemClock.elapsedRealtime()
        val projectedSeconds = if (current.videoAt != 0L) (endedAt - current.videoAt) / 1000 else 0
        DiagnosticLog.log(
            TAG,
            "[${current.id}] 连接结束时的热点状态：${hotspotStateText()}；IPv4 网卡：${interfaceText()}；这次投屏 $projectedSeconds 秒",
        )
        // 热点跟着连接走：连接结束就关、复查车机 WiFi（见 [syncHotspotStandby]）。不再自动回到等待。
        lastEndByUser = current.stopReason == StopReason.USER
        if (current.usb != null && current.appHotspotRequested) wifiRestore.onConnectionOver(lastEndByUser)
        if (current.usb == null) {
            current.phoneAddress?.let { triggers.onSessionEnded(it, current.projected, stoppedByUser = lastEndByUser) }
        }
        val reason = (current.causes.result() as? WirelessEndCause.Session)?.reason
        val usbDiscovery = current.kind == Kind.USB_BOOT
        if (usbDiscovery && retryUsbDiscovery(current, reason)) return
        if (usbDiscovery) usbBootRetryBudget = null
        // 投屏好好的突然断（手机/网络侧掉线）：自动重开一次发现，省得车主自己点。
        // 只对开机自动发现、投屏满一分钟的那种；每次开始/停止清零，最多两次。
        if (current.projected && current.videoAt != 0L && current.stopReason == null &&
            endedAt - current.videoAt >= 60_000L && usbDiscovery && dropReconnects < 2 &&
            BootStart.usbDiscoveryWanted(app)
        ) {
            dropReconnects++
            DiagnosticLog.log(TAG, "投屏中途断开：8 秒后自动重新开始 CM591 发现（第 $dropReconnects/2 次）")
            handler.postDelayed({
                post {
                    if (attempt == null && usbPreparation == null && !userStopped && BootStart.usbDiscoveryWanted(app)) {
                        begin(Kind.USB_BOOT)
                    }
                }
            }, 8_000L)
        }
        restoreWiredAfterWireless(
            current.resumeWiredAfter && (current.usb != null || !wirelessPrefs.wiredOnly),
            usbDiscovery && current.stopReason == null,
        )
        if (current.stopReason == StopReason.SERVICE_GONE) {
            setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE)
            releaseForeground()
            return
        }
        // 点「开始」时车机拨通了手机、手机却没跟着连（没确认、要输码……）：再亮一次二维码等扫码，这次不拨，不会来回重复。
        if (current.dial != null && current.stopReason == null && !current.projected && reason is WirelessEndReason.ReconnectFailed &&
            !wirelessPrefs.wiredOnly && !wiredActive()
        ) {
            Log.i(TAG, "车机拨通了手机但没连成（$reason），改为只等扫码")
            begin(Kind.MANUAL)
            if (attempt != null) return
        }
        refreshIdleStatus("上一次连接结束")
    }

    private fun retryUsbDiscovery(current: Attempt, reason: WirelessEndReason?): Boolean {
        val budget = usbBootRetryBudget ?: return false
        if (!BootStart.usbDiscoveryWanted(app) || !usbDiscoveryHasFreeSlot()) return false
        val retry = budget.next(SystemClock.elapsedRealtime(), reason, current.projected, current.stopReason != null) ?: return false
        val task = object : Runnable {
            override fun run() = post {
                if (autoRetry !== this) return@post
                cancelAutoRetry()
                if (attempt == null && usbPreparation == null && budget.isOpen(SystemClock.elapsedRealtime()) &&
                    BootStart.usbDiscoveryWanted(app) && usbDiscoveryHasFreeSlot() &&
                    UsbBluetoothSession.cm591Availability(app) == UsbBluetoothSession.Cm591Availability.READY
                ) {
                    DiagnosticLog.log(TAG, "CM591 开始自动重试 ${retry.number}/${retry.total}")
                    begin(Kind.USB_BOOT, resumeWiredAfter = current.resumeWiredAfter)
                }
                if (attempt == null && usbPreparation == null) {
                    usbBootRetryBudget = null
                    restoreWiredAfterWireless(current.resumeWiredAfter, silentDiscoveryEnded = true)
                    refreshIdleStatus("CM591 不再自动重试")
                }
            }
        }
        DiagnosticLog.log(TAG, "CM591 本次未连成：$reason；${retry.delayMs}ms 后自动重试 ${retry.number}/${retry.total}")
        // 重试排队 + 重试刚起的空档里热点不关（含切换窗口），避免关掉再开、以及旧接口重开拿不到 IPv4。
        keepHotspotWarmUntil = SystemClock.elapsedRealtime() + retry.delayMs + 3_000L
        autoRetry = task
        autoRetryPending = true
        notifyHost()
        handler.postDelayed(task, retry.delayMs)
        return true
    }

    private fun restoreWiredAfterWireless(restoreBorrowedSlot: Boolean, silentDiscoveryEnded: Boolean) {
        if (cableHandoffActive || wiredActive()) return
        val silent = silentDiscoveryEnded && BootStart.silentEffective(app) && BootStart.wiredAvailableWithoutDialog(app)
        if (!silent && !restoreBorrowedSlot) return
        if (silent) DiagnosticLog.log(TAG, "CM591 静默发现结束，回到后台等插线")
        else Log.i(TAG, "无线连接结束，让有线回到等插线（之前为无线让出来的）")
        resumeWiredWaiting()
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, WirelessService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            Log.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: WirelessSignal) {
        val before = mutableState.value
        val after = WirelessReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            Log.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post {
            block()
            syncHotspotStandby()
            if (attempt == null && usbPreparation == null) {
                val start = pendingCableStart
                pendingCableStart = null
                start?.invoke()
            }
        }
    }

    /**
     * 按现在的情况开着或关掉留着的热点。有连接在进行就开着；能确定手机就在旁边时提前开好，
     * 认证通过后直接接手，不用等 [WirelessAction.StartWifiNetwork]（手机认证成功后大约 1 秒才发协商请求，
     * 热点那时才开就排在认证之后，白等一两秒）。连接结束（或切到仅有线、有线接手）就关掉，
     * 「退出后恢复车机 WiFi」开着时复查车机 WiFi（下一次又开热点时作废）。
     */
    private fun syncHotspotStandby() {
        val current = attempt
        // 用车机自带热点的连接不开本地热点：开本地热点会把车主开的热点挤掉。
        // 各入口的预热时机：
        // - CM591 开机发现：广播一发出就开（手机确认后直接加入）；
        // - 车机主动回连：等连上手机的蓝牙控制通道才开（手机不在旁边时不顶掉车机自己的 WiFi）；
        // - 手动扫码 / 自动等待：系统蓝牙路径一点「开始」就开；USB 蓝牙棒要等手机蓝牙连上来
        //   （USB 路径要等车主先授权、再扫码，手机没出现之前不动车机的 WiFi）。
        // 自动重试排队期间热点不关：关掉再开要隔 3.5 秒，这台车机的旧接口热点重开经常拿不到 IPv4
        // （2026-12-09 12:25:51 的重试就是这么失败的），用户还会看到热点图标闪一下。
        val retryQueued = autoRetry != null
        val retryWarm = SystemClock.elapsedRealtime() < keepHotspotWarmUntil
        val wanted = (current != null || retryQueued || retryWarm) && current?.carHotspot == null &&
            !wirelessPrefs.wiredOnly && !wiredActive() &&
            when {
                current == null -> true
                // 一次开机发现里热点开好就一直留着；重试排队、重试刚起的空档里也别关。
                current.kind == Kind.USB_BOOT -> current.discoveryAdvertising || retryQueued || retryWarm || hotspotStandby
                current.kind == Kind.RECONNECT -> current.phoneArrival.phoneConnected || hotspotStandby
                current.usb == null -> true
                else -> current.phoneArrival.phoneConnected || hotspotStandby
            }
        if (wanted == hotspotStandby) return
        hotspotStandby = wanted
        if (wanted) {
            val why = when {
                current?.kind == Kind.USB_BOOT -> "发现广播已发出"
                current?.phoneArrival?.phoneConnected == true -> "手机蓝牙已连上"
                else -> "已开始等手机"
            }
            logStandby("[${current?.id}] 预热热点（$why）：认证通过后直接接手，不再等 StartWifiNetwork")
            warmHotspot()
        } else {
            val id = current?.id
            logStandby(if (id == null) "热点不再留着：没有连接在用" else "无线 #$id 的热点不再留着：连接结束、让给有线或切到仅有线")
            LocalHotspotOwner.existing()?.coolDown()
            wifiRestore.onConnectionOver(userStopped = lastEndByUser)
        }
    }

    /** 本机网卡的 IPv4 情况，写成一行给日志用（只列名和数量，不列地址）。 */
    private fun interfaceText(): String = try {
        val parts = ArrayList<String>(6)
        val all = java.net.NetworkInterface.getNetworkInterfaces()
        while (all != null && all.hasMoreElements()) {
            val nif = all.nextElement()
            if (!nif.isUp || nif.isLoopback) continue
            var count = 0
            val addresses = nif.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is java.net.Inet4Address && !address.isLinkLocalAddress) count++
            }
            if (count > 0) parts += "${nif.name}=$count"
            if (parts.size >= 8) break
        }
        if (parts.isEmpty()) "没有 IPv4 网卡" else parts.joinToString("，")
    } catch (e: RuntimeException) {
        "读不到网卡（${e.javaClass.simpleName}）"
    } catch (e: java.net.SocketException) {
        "读不到网卡（${e.javaClass.simpleName}）"
    }

    /** 系统热点和车机 WiFi 现在的状态，写成一行给日志用（13=热点开启，11=关闭，12=正在开，14=失败）。 */
    private fun hotspotStateText(): String {
        val wifi = try {
            app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        } catch (e: RuntimeException) {
            null
        } ?: return "读不到系统的 WiFi 服务"
        val ap = try {
            LegacyHotspot.state(wifi)
        } catch (e: RuntimeException) {
            -1
        }
        val station = try {
            wifi.isWifiEnabled
        } catch (e: RuntimeException) {
            false
        }
        return "系统 AP 状态=$ap，车机 WiFi ${if (station) "开着" else "关着"}"
    }

    /** 预热相关的事件同时进 logcat 和诊断日志（USB 车机上只有后者取得到）。 */
    private fun logStandby(message: String) {
        Log.i(TAG, message)
        DiagnosticLog.log(TAG, message)
    }

    /** 申请把热点开好留着；之前排的「恢复车机 WiFi」复查作废（WiFi 马上又会被热点顶掉）。 */
    private fun warmHotspot() {
        wifiRestore.onHotspotRequested()
        val usb = attempt?.usb != null
        LocalHotspotOwner.get(app).keepWarm { line ->
            Log.i(TAG, "热点（预热）：$line")
            // 系统蓝牙路径的热点过程原来只进 logcat；USB 路径的日志要能导出，这里一并写诊断日志。
            if (usb) DiagnosticLog.log(TAG, "热点（预热）：$line")
        }
    }

    private companion object {
        const val CAR_HOTSPOT_MISSING = "无线方式选了「车机自带热点」，但还没在设置里填热点名和密码"

        /** 同一台手机两次车机主动回连之间至少隔这么久。 */
        const val RECONNECT_COOLDOWN_MS = 60_000L

        /** 车机主动回连时界面不在前台：带到前台后等这么久再拨（界面一般 1 秒内出来；出不来也照拨）。 */
        const val SURFACE_WAIT_MS = 1_500L

        const val TAG = "OpenHC-Wireless"

        /** 声音日志里的连接编号：无线的从 1001 起，和有线的 1、2、3… 分开。 */
        const val AUDIO_ID_BASE = 1000

        /** 广播序列号的取值个数（1 字节）。 */
        const val SEQUENCE_RANGE = 256
        const val WATCH_SLICE_MS = 60_000L
        const val FOREGROUND_FAILED = "前台服务启动失败"
    }
}
