package io.github.gcbond.openhc.connection

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.AppIntents
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.audio.AudioOutput
import io.github.gcbond.openhc.audio.MicInput
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.auth.ServiceId
import io.github.gcbond.openhc.core.common.identity.IdentityAssets
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.NearbySession
import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.core.session.ReceiverConfig
import io.github.gcbond.openhc.core.session.ReceiverSession
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionLayer
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.SystemSessionSockets
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.net.LwipIpv4Tunnel
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.platform.usb.UsbStage
import io.github.gcbond.openhc.platform.usb.WiredEndReason
import io.github.gcbond.openhc.platform.usb.WiredNetwork
import io.github.gcbond.openhc.platform.usb.WiredSession
import io.github.gcbond.openhc.platform.usb.WiredSessionConfig
import io.github.gcbond.openhc.platform.usb.WiredState
import io.github.gcbond.openhc.platform.usb.WiredTimeouts
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.settings.diagnosticStack
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.VideoPreferences
import io.github.gcbond.openhc.platform.bluetooth.usb.UsbBluetoothSession
import io.github.gcbond.openhc.trust.ConnectionTrust
import io.github.gcbond.openhc.trust.FileTrustStore
import io.github.gcbond.openhc.trust.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 有线投屏的总调度：一次连接从开始到收尾、拔线重插的闸门、界面状态。进程内唯一（应用对象持有），
 * 有连接要求期间由前台服务 [ConnectionService] 保活，切到后台也不断。
 *
 * 一次连接里各零件的接线顺序：
 * 1. 读身份资产、选有线网络方式（使用系统 VPN 时检查授权）、打开信任库，准备蓝牙地址、画布和端口，建 [ReceiverConfig]；
 * 2. 起前台服务，用 [SocketRunner] 跑 [ReceiverSession]，在所选网络上提前开控制监听；
 * 3. 收到 ControlListening(端口) 后，用 nearby 按这个端口和配置里同一个蓝牙地址生成 carInfo，开 [WiredSession] 等手机；
 * 4. 收到 VideoNegotiated 时在协议线程上建 [VideoDecoder] 接到会话的视频回调，之后每帧同步送进解码器；
 * 5. 会话事件、有线状态映射成 [ConnectionSignal]，归并成 [state] 给界面。
 *
 * 收尾（不管哪头先结束，都要带走另一头）：执行器 close（趁链路还在发 TEARDOWN、关全部连接）→ 解码器 close →
 * 稍等让最后几个包经 USB 发出 → 有线会话 stop → 等到它报 Ended 才算结束，之后才能开下一次
 * （同一进程同时只能有一个有线会话）。界面显示最先结束的那一头的原因。
 *
 * 发过 carInfo 的连接结束后不立刻重开：手机约 1.5 秒后才退回普通状态，这时发 carInfo 它不理。
 * 要用户拔线等 5 秒再插，手机离开够久后自动开始下一次（[ReplugGate]）。
 *
 * 线程：除 [sendInput]（主线程，直接投到协议线程）外，调度都在自己的 [HandlerThread] 上串行执行；
 * 公开方法可以在任意线程调用。
 */
class ConnectionController(context: Context) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val worker = HandlerThread("OpenHC-Connection").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    /** 此次被报告损坏的信任库；重置按钮只能移走报告中的那一个。只在调度线程访问。 */
    private var corruptTrustDir: File? = null

    private val mutableState = MutableStateFlow(ConnectionUiState())

    /** 界面看的连接状态。 */
    val state: StateFlow<ConnectionUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（发送端报告状态对不上、或回控刚就绪时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：用户要求连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    /** 用户要求连接（从开始到停止，含等拔线重插）。 */
    @Volatile private var connectionWanted = false
    /** Includes the short preparation before the public phase changes (e.g. reading the USB Bluetooth address). */
    internal val ownsConnectionSlot: Boolean get() = connectionWanted || state.value.active

    private var attempt: Attempt? = null
    private var attemptCounter = 0
    /** 只保留本进程最后一次成功输码配对的车机身份，不被失败的回连覆盖。 */
    private var lastWiredPairing: WiredIdentitySnapshot? = null
    private val gate = ReplugGate(REPLUG_ABSENT_MS)
    // 用户停止以后只抑制本次插入的自动启动，不挡手动开始。
    private val stoppedCable = ReplugGate(REPLUG_ABSENT_MS)
    private var gatePolling = false

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /** 首页「开始」。 */
    fun start(onHandled: () -> Unit = {}) = post {
        try {
            stoppedCable.disarm()
            onStartRequest(StartTrigger.BUTTON)
        } finally {
            onHandled()
        }
    }

    /** 真插线或回到前台时询问。已有会话则只在接入事件到达时唤醒它扫描设备。 */
    internal fun checkCableStart(wakeSession: Boolean, allowStart: Boolean, onReady: () -> Unit) = post {
        val current = attempt
        if (current != null) {
            if (wakeSession && !current.tearingDown) current.wired?.onUsbAttached()
        } else if (allowStart && !connectionWanted && canAutoStartCable()) {
            mainHandler.post(onReady)
        }
    }

    /** 权限弹窗、无线收尾期间可能已经拔线；收尾完成后再核对一次。 */
    internal fun startPluggedCable(onHandled: () -> Unit) = post {
        try {
            if (attempt == null && !connectionWanted && canAutoStartCable()) onStartRequest(StartTrigger.USB_ATTACH)
        } finally {
            onHandled()
        }
    }

    /** 等拔线重插时，用户坚持马上再试（例如手机其实已经换过）。 */
    fun retryNow(onHandled: () -> Unit = {}) = post {
        try {
            if (attempt != null) return@post
            stoppedCable.disarm()
            gate.disarm()
            connectionWanted = true
            beginAttempt()
        } finally {
            onHandled()
        }
    }

    /** 首页「停止」：本次连接按顺序收尾，不再自动重连。 */
    fun stop() = post {
        if (phonePresent()) {
            stoppedCable.arm(SystemClock.elapsedRealtime(), phonePresent = true)
            ensureGatePolling()
        }
        stopCurrent()
    }

    /** 无线让有线结束等插线，不等同于用户停止。 */
    internal fun stopWaitingForWireless() = post { stopCurrent() }

    /** Give a manual wireless start the idle cable slot only while no phone is on USB. */
    internal fun pauseForUsbBluetooth(decision: (Boolean) -> Unit) = post {
        val idle = attempt?.tearingDown == false &&
            state.value.phase in setOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE) && !phonePresent()
        decision(idle)
        if (idle) stopCurrent()
    }

    private fun stopCurrent() {
        connectionWanted = false
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return
        }
        Log.i(TAG, "停止第 ${current.id} 次有线连接")
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面那边就开始不了（例如用户没同意 VPN 授权）。 */
    fun reportBlocked(notice: Notice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart(onHandled: () -> Unit = {}) = post {
        try {
            if (attempt != null || state.value.notice !is Notice.TrustStoreCorrupt) return@post
            val dir = corruptTrustDir ?: return@post
            try {
                FileTrustStore.setAside(dir, System.currentTimeMillis())?.let {
                    Log.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
                }
            } catch (e: IOException) {
                block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
                return@post
            }
            gate.disarm()
            connectionWanted = true
            beginAttempt()
        } finally {
            onHandled()
        }
    }

    /**
     * 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住：
     * 任务里抛出的异常会让整个执行器退出。
     */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.runner.submit {
            try {
                current.session.sendInput(input)
            } catch (e: IllegalStateException) {
                // 两边的按下状态对不上（例如回控就绪前的按下没发出去）：清本地状态，下一次按下重新开始。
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

    /** 前台服务起不来（例如安卓 14 起前台服务的前置条件不满足）。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        if (current == null) {
            block(Notice.StartFailed(message))
        } else {
            current.causes.onFailure(message)
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        Log.w(TAG, "前台服务被系统结束，停止连接")
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current != null) {
            current.causes.onUserStop()
            teardown(current)
        }
    }

    // ---------------------------------------------------------------- 开始

    private fun onStartRequest(trigger: StartTrigger) {
        val decision = StartPolicy.decide(trigger, connectionWanted || attempt != null, gateOpen())
        Log.i(TAG, "开始请求（$trigger）：$decision")
        when (decision) {
            StartDecision.IGNORE -> Unit
            StartDecision.START -> {
                gate.disarm()
                connectionWanted = true
                beginAttempt()
            }
            StartDecision.WAIT_FOR_REPLUG -> {
                connectionWanted = true
                if (!requestForeground()) {
                    block(Notice.StartFailed(FOREGROUND_FAILED))
                    return
                }
                apply(ConnectionSignal.ReplugWaiting(unplugged = gate.phoneAway))
                ensureGatePolling()
            }
        }
    }

    private fun beginAttempt() {
        if (attempt != null) return
        val startedAtMs = SystemClock.elapsedRealtime()
        corruptTrustDir = null
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return block(Notice.IdentityMissing)
            is IdentityLoader.Result.Invalid -> return block(Notice.IdentityInvalid(loaded.reason))
        }
        // 后端锁定在本次会话。只在需要 Android VPN 的模式下重查授权。
        val useLwip = settings.wiredLwipEnabled
        if (!useLwip) when (val consent = VpnConsent.check(app)) {
            VpnConsent.Status.Granted -> Unit
            is VpnConsent.Status.NeedsUserConsent -> return block(Notice.VpnConsentRequired)
            is VpnConsent.Status.Unavailable -> return block(Notice.VpnUnavailable(consent.reason))
        }
        val systemAddress = DeviceInfo.systemBluetoothAddress(app)
        val currentChoice = settings.wiredBluetoothChoice(systemAddress)
        val bluetooth = if (currentChoice.source in setOf(BluetoothSource.UNAVAILABLE, BluetoothSource.WIRED_LOCAL)) {
            val usbAddress = UsbBluetoothSession.readAuthorizedAddress(app) { DiagnosticLog.log(TAG_SESSION, it) }
            settings.wiredBluetoothChoice(systemAddress, createIfMissing = true, usbAddress = usbAddress)
        } else currentChoice
        if (bluetooth.source == BluetoothSource.UNAVAILABLE) {
            DiagnosticLog.log(TAG_SESSION, "未能保存有线虚拟地址，本次沿用旧占位规则。")
        }
        // 同一个蓝牙棒的有线和无线使用同样的车机 ID 和长期身份，其它有线身份继续用原库。
        val trustDir = ConnectionTrust.directory(app, usbBluetooth = bluetooth.source == BluetoothSource.USB_ADAPTER)
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            corruptTrustDir = trustDir
            return block(Notice.TrustStoreCorrupt(e.message ?: ""))
        } catch (e: IOException) {
            return block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
        }
        val fullScreen = settings.fullScreen
        val display = try {
            DisplayPlan.resolve(DisplayArea.screenFor(app, fullScreen), ResolutionChoice.Auto, settings.fps, settings.uiScalePercent)
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("屏幕参数不对：${e.message}"))
        }
        DisplayArea.activeFullScreen = fullScreen
        val clarity = ClarityPreferences(app).clarity
        // 先打开应用内接口并监听，成功之后才给手机发 carInfo，不消耗坏掉的启动尝试。
        val localTunnel = if (useLwip) try {
            LwipIpv4Tunnel.open(CAR_ADDRESS, WIRED_PREFIX_LENGTH)
        } catch (e: IOException) {
            DiagnosticLog.log(TAG_SESSION, "lwIP 数据面未就绪：${e.message}")
            return block(Notice.StartFailed("免 VPN 后端启动失败：${e.message}；可在设置中关闭「有线免 VPN」后重试"))
        } else null
        val port = try {
            localTunnel?.sockets?.listen(CAR_IP, 0, 1)?.use { it.localPort } ?: pickControlPort()
        } catch (e: IOException) {
            localTunnel?.close()
            return block(Notice.StartFailed("找不到能用的端口：${e.message}"))
        }
        val audio = AudioPreferences(app).toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = AudioPreferences(app).micSettings(micGranted)
        val config = try {
            ReceiverConfig(
                identity = identity,
                bluetoothAddress = bluetooth.address,
                localIp = CAR_IP,
                controlPort = port,
                controlBindHost = if (localTunnel != null) CAR_IP else "0.0.0.0",
                display = display.withClarity(clarity),
                authEnvelopeVersion = identity.authEnvelopeVersion,
                trustStore = trustStore,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                audio = audio,
                mic = mic,
            )
        } catch (e: IllegalArgumentException) {
            localTunnel?.close()
            return block(Notice.StartFailed("配置不合法：${e.message}"))
        }
        if (!requestForeground()) {
            localTunnel?.close()
            return block(Notice.StartFailed(FOREGROUND_FAILED))
        }

        val grace = UsbAutoConnectPolicy.permissionGraceMs(UsbAutoConnect.isEnabled(app), settings.usbAttachAccepted)
        val current = Attempt(++attemptCounter, identity, config, grace, bluetooth.source, localTunnel, startedAtMs)
        attempt = current
        inputTarget = current
        Log.i(
            TAG,
            "第 ${current.id} 次连接：蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%）GOP ${display.gop}" +
                "（全屏${if (fullScreen) "开" else "关，保留顶部和底部系统栏"}），控制端口 $port，" +
                "已配对手机 ${trustStore.peerCount} 台，USB 授权宽限 ${grace}ms",
        )
        Log.i(TAG, "第 ${current.id} 次连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        Log.i(TAG, "第 ${current.id} 次连接的声音设置：${audio ?: "关（不声明扬声器）"}")
        Log.i(
            TAG,
            "第 ${current.id} 次连接的车机麦克风：" +
                (mic?.toString() ?: if (micGranted) "关（设置里关了，不声明麦克风）" else "不声明（没有录音权限）"),
        )
        DiagnosticLog.log(TAG_SESSION, "[${current.id}] 有线网络后端：${if (useLwip) "lwIP（免系统 VPN）" else "Android VPN"}")
        DiagnosticLog.log(TAG_SESSION, "[${current.id}] 有线车机身份：${current.identitySnapshot().diagnostic(lastWiredPairing)}")
        apply(ConnectionSignal.AttemptStarted(current.id))
        current.runner.start()
        watchTermination(current)
    }

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: Notice) {
        Log.w(TAG, "不能开始：$notice")
        connectionWanted = false
        apply(ConnectionSignal.Blocked(notice))
        releaseForeground()
    }

    // ---------------------------------------------------------------- 一次连接

    /** 一次连接持有的全部资源。 */
    private inner class Attempt(
        val id: Int,
        val identity: IdentityAssets,
        val config: ReceiverConfig,
        val permissionGraceMs: Long,
        private val bluetoothSource: BluetoothSource,
        val localTunnel: LwipIpv4Tunnel?,
        val startedAtMs: Long,
    ) {
        @Volatile
        var networkReadyAtMs: Long? = null

        fun identitySnapshot(): WiredIdentitySnapshot {
            val key = config.trustStore.findLocalIdentity(
                ServiceId.of(identity.authService),
                config.deviceId.toByteArray(Charsets.US_ASCII),
            )?.publicKey
            return WiredIdentitySnapshot(bluetoothSource, config.deviceId, key)
        }

        val sink = ForwardingSink()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上发给手机。 */
        val keys = MediaKeys.Target("有线 #$id") { key ->
            if (!tearingDown) runner.submit { MediaKeys.sendNow("有线 #$id", key, session::sendInput) }
        }

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。车机这边的焦点变化（别的应用抢走焦点等）
         * 投到协议线程上发给手机；媒体焦点拿着与否报给 [MediaKeys]（媒体按钮会话跟着它建和关）。
         */
        val audio: AudioOutput = AudioOutput(app, id, mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) }) { change ->
            runner.submit { session.sendAudioFocus(change) }
        }

        /** 车机麦克风入口：麦克风回调在协议线程上，采到的声音经执行器投回协议线程送出；收尾时同样在执行器停下之后关。 */
        val mic: MicInput = MicInput(app, id)
        val session: ReceiverSession = ReceiverSession(config, sink, audio, mic)
        val runner: SocketRunner = SocketRunner(
            session,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "OpenHC-Session-$id", log = { Log.i(TAG_SESSION, "[$id] $it") }),
            sockets = localTunnel?.sockets ?: SystemSessionSockets,
        )

        init {
            mic.attach { bytes, done ->
                runner.submit { now ->
                    done()
                    session.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
        val causes = EndCauseTracker()
        var wired: WiredSession? = null
        var wiredEnded = false
        var replugRequired = false
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 有线会话在等手机切成 USB 网卡（已发 carInfo）。 */
        var waitingForSwitch = false
        var switchWatchRunning = false
        val switchAbsence = AbsenceTimer()

        /** 等切换时手机已经连续拔下够久：拔线重插的要求已经满足，下一次不用再等。 */
        var replugSatisfied = false

        /** 协议线程建、调度线程收尾时关。 */
        @Volatile
        var videoDecoder: VideoDecoder? = null

        /**
         * 保护 [videoDecoder]：协议线程建、调度线程收尾时关，两边都在这把锁里改。收尾在关执行器之前就置了 tearingDown，
         * 但执行器关闭超时、被强行放弃时协议线程可能还在建解码器；靠这把锁保证建了的一定被收尾关掉，收尾之后不再建。
         */
        val decoderLock = Any()

        /** 解码器选项（上屏节拍开关），开始连接时在调度线程上读一次设置。 */
        val videoOptions: VideoDecoder.Options = VideoPreferences(app).decoderOptions()

        @Volatile
        var inputReady = false
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件，在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) Log.d(TAG_SESSION, "[${current.id}] $event") else Log.i(TAG_SESSION, "[${current.id}] $event")
        val checkpoint = when (event) {
            is SessionEvent.PhoneConnected -> {
                val elapsed = current.networkReadyAtMs?.let { "（距 USB 网卡就绪 ${SystemClock.elapsedRealtime() - it}ms）" }
                "手机的 TCP 控制连接已建立${elapsed.orEmpty()}"
            }
            is SessionEvent.ControlHandshakeCompleted -> "控制握手完成"
            is SessionEvent.AuthStarted -> "开始认证：${event.mode}"
            is SessionEvent.ShowPinCode -> "已生成连接码（不记录内容）"
            is SessionEvent.Authenticated -> "认证完成：${event.mode}"
            is SessionEvent.DeviceSessionReady -> "设备会话已就绪"
            is SessionEvent.VideoNegotiated -> "已协商视频参数"
            is SessionEvent.VideoStarted -> "收到首帧视频"
            // 只持久化认证层的摘要：握手标志、收发消息码；不写连接码、身份或认证报文。
            is SessionEvent.Diagnostic -> if (event.layer == SessionLayer.AUTH) "认证：${event.message}" else null
            is SessionEvent.Ended -> when (val reason = event.reason) {
                is EndReason.AuthFailed -> "协议会话结束：认证失败（${reason.failure}）"
                else -> "协议会话结束：${reason.javaClass.simpleName}"
            }
            else -> null
        }
        if (checkpoint != null) DiagnosticLog.log(TAG_SESSION, "[${current.id}] $checkpoint")
        when (event) {
            // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
            is SessionEvent.VideoNegotiated -> prepareDecoder(current, event.video)
            // 结束原因按发生的先后记，不等调度线程排到。
            is SessionEvent.Ended -> current.causes.onSessionEnded(event.reason)
            // 回车机桌面（点「车机」图标）：在协议线程上直接投给界面层，不等调度线程。
            is SessionEvent.DeviceSessionReady -> CarHome.onDeviceSessionReady()
            SessionEvent.ProjectionPaused -> CarHome.onProjectionPaused("有线 #${current.id}")
            else -> Unit
        }
        post { onSessionEvent(current, event) }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.videoDecoder ?: VideoDecoder(DecoderListener(current.id), current.videoOptions).also {
                current.videoDecoder = it
                current.sink.target = it
                mutableDecoder.value = it
            }
        }
        // 有视频流了：让音频改用薄缓冲。视频解码到上屏只要 13ms，音频厚缓冲却要 1000ms，
        // 差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
        current.audio.onVideoActive(true)
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onSurfaceRecovery(message: String) {
            DiagnosticLog.log("OpenHC-Projection", "有线 #$attemptId：$message")
        }

        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.DecoderProblem(detail)) }
        }
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(ConnectionSignal.Session(event))
        when (event) {
            is SessionEvent.ControlListening -> startWired(current, event.port)
            is SessionEvent.Authenticated -> if (event.mode == AuthMode.PIN_PAIRING) {
                val snapshot = current.identitySnapshot()
                if (snapshot.hasStoredCarKey) {
                    lastWiredPairing = snapshot
                    DiagnosticLog.log(TAG_SESSION, "[${current.id}] 已记录本次有线配对身份的比较基准（仅内存）")
                }
            }
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.config.mediaKeyInput, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.Ended -> if (current.tearingDown) maybeFinish(current) else teardown(current)
            else -> Unit
        }
    }

    private fun startWired(current: Attempt, port: Int) {
        if (current.tearingDown || current.wired != null) return
        val carInfo = try {
            // 端口取监听实际开在的端口；蓝牙地址必须和会话配置里的是同一个，几处的 deviceId 才同源。
            NearbySession.carInfo(current.identity.host, current.config.bluetoothAddress, CAR_IP, port)
        } catch (e: IllegalArgumentException) {
            current.causes.onFailure("生成 carInfo 失败：${e.message}")
            teardown(current)
            return
        }
        val wiredConfig = WiredSessionConfig(
            carInfo = carInfo,
            carAddress = CAR_ADDRESS,
            prefixLength = WIRED_PREFIX_LENGTH,
            timeouts = WiredTimeouts(permissionGraceMs = current.permissionGraceMs),
            vpnSessionName = VPN_SESSION_NAME,
            vpnConfigureIntent = AppIntents.openApp(app),
        )
        val wired = WiredSession(app, wiredConfig, object : WiredSession.Callback {
            override fun onStateChanged(state: WiredState) {
                post { onWiredState(current, state) }
            }

            override fun onNetworkReady(network: WiredNetwork) {
                current.networkReadyAtMs = SystemClock.elapsedRealtime()
            }
        }, localTunnel = current.localTunnel, diagnosticLog = { DiagnosticLog.log("OpenHC-Wired", "[${current.id}] $it") })
        current.wired = wired
        DiagnosticLog.log(
            TAG_SESSION,
            "[${current.id}] 控制监听和 carInfo 已就绪（车机连接准备 ${SystemClock.elapsedRealtime() - current.startedAtMs}ms）",
        )
        wired.start()
    }

    private fun onWiredState(current: Attempt, state: WiredState) {
        if (current !== attempt || current.finished) return
        state.toProgress()?.let { apply(ConnectionSignal.Wired(it)) }
        current.waitingForSwitch = state is WiredState.WaitingForPhoneSwitch
        if (current.waitingForSwitch) watchUnplugWhileSwitching(current)
        if (state is WiredState.Ended) {
            current.wiredEnded = true
            current.replugRequired = state.replugRequired
            current.causes.onWiredEnded(state.reason, state.detail)
            if (current.tearingDown) maybeFinish(current) else teardown(current)
        }
    }

    /**
     * 等手机切成 USB 网卡时，平台层对拔线只记一笔、对重插回来的普通状态手机也不理，要等满切换上限（90 秒）才结束。
     * 界面这时让用户「拔线等 5 秒再插」，所以这里自己看：手机连续不在 [REPLUG_ABSENT_MS] 就结束这次连接，
     * 这段离开算作已经满足拔线重插，马上开始下一次等插线。正常切换只断开一两秒，等用户在手机上点「连接」时手机一直在。
     */
    private fun watchUnplugWhileSwitching(current: Attempt) {
        if (current.switchWatchRunning) return
        current.switchWatchRunning = true
        current.switchAbsence.reset()
        handler.post(object : Runnable {
            override fun run() {
                if (current.finished || current.tearingDown || !current.waitingForSwitch) {
                    current.switchWatchRunning = false
                    return
                }
                val now = SystemClock.elapsedRealtime()
                current.switchAbsence.update(phonePresent(), now)
                if (current.switchAbsence.awayFor(now) >= REPLUG_ABSENT_MS) {
                    current.switchWatchRunning = false
                    Log.i(TAG, "等手机切换时手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上：结束这次连接，重新等插线")
                    current.replugSatisfied = true
                    current.causes.onWiredEnded(WiredEndReason.PHONE_UNPLUGGED, null)
                    apply(ConnectionSignal.StopRequested)
                    teardown(current)
                    return
                }
                handler.postDelayed(this, GATE_POLL_MS)
            }
        })
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-SessionWatch-${current.id}", isDaemon = true) {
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
            Log.e(TAG, "第 ${current.id} 次连接的执行器意外结束", failure)
            DiagnosticLog.log(TAG_SESSION, "[${current.id}] 执行器意外退出：${diagnosticStack(failure)}")
            current.causes.onFailure("执行器意外结束：${failure.javaClass.simpleName}：${failure.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        current.tearingDown = true
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 1. 协议层：链路还在时 TEARDOWN 才发得出去；会话已经结束时立即返回，否则最多阻塞几秒。
        current.runner.close()
        // 声音：执行器已经停了，不会再有音频回调。
        current.audio.close()
        current.mic.close()
        // 2. 解码器：执行器已经停了，不会再有帧送进来。
        // 执行器停了就不会再有帧送进来；关闭超时、强行放弃时协议线程可能还在建，见 [Attempt.decoderLock]。
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        decoder?.close()
        // 3. 有线链路：稍等一下，让 TEARDOWN 和关连接的包经 TUN、USB 发到手机，再停。
        val wired = current.wired
        if (wired != null && !current.wiredEnded) {
            handler.postDelayed({ if (!current.wiredEnded) wired.stop() }, LINK_DRAIN_MS)
            handler.postDelayed({
                if (!current.finished && !current.wiredEnded) {
                    Log.w(TAG, "有线会话 ${WIRED_STOP_TIMEOUT_MS / 1000} 秒内没有结束，不再等（下次开始可能报「已有有线会话」）")
                    current.wiredEnded = true
                    maybeFinish(current)
                }
            }, WIRED_STOP_TIMEOUT_MS)
        }
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown || !current.runner.isTerminated) return
        if (current.wired != null && !current.wiredEnded) return
        // 协议 socket 和 NCM 搬运都结束后才销毁应用内 IPv4 接口。
        current.localTunnel?.close()
        current.finished = true
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        val keepConnecting = connectionWanted && current.replugRequired && cause !is EndCause.UserStop
        // 等切换时已经拔下够久：不用再等拔线重插。
        val replugPending = current.replugRequired && !current.replugSatisfied
        Log.i(
            TAG,
            "第 ${current.id} 次连接已收尾：$cause；" + when {
                !current.replugRequired -> "没有发过 carInfo"
                replugPending -> "等待 USB 重新接入：拔线等 5 秒再插（上次已发 carInfo）"
                else -> "手机已经拔下够久，可以直接再插"
            },
        )
        if (replugPending) gate.arm(SystemClock.elapsedRealtime(), phonePresent())
        if (!keepConnecting) connectionWanted = false
        apply(ConnectionSignal.AttemptFinished(cause, replugPending, keepConnecting))
        if (!keepConnecting) {
            releaseForeground()
        } else if (!replugPending) {
            beginAttempt()
        }
        ensureGatePolling()
    }

    // ---------------------------------------------------------------- 拔线重插

    private fun canAutoStartCable(): Boolean {
        val modes = phoneModes()
        val now = SystemClock.elapsedRealtime()
        val present = modes.any { it in PRESENT_MODES }
        updateStoppedCable(present, now)
        gate.onPresence(present, now)
        return StartPolicy.canStartOnCable(modes, gate.isOpen(now), stoppedCable.isArmed)
    }

    private fun updateStoppedCable(present: Boolean, now: Long) {
        stoppedCable.onPresence(present, now)
        if (stoppedCable.isArmed && stoppedCable.isOpen(now)) stoppedCable.disarm()
    }

    private fun gateOpen(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (gate.isArmed) gate.onPresence(phonePresent(), now)
        return gate.isOpen(now)
    }

    /** 闸门关着时每半秒查一次手机在不在：用户没在连接时也查，好判断下一次插线是不是拔够了时间。 */
    private fun ensureGatePolling() {
        if (gatePolling || (!gate.isArmed && !stoppedCable.isArmed)) return
        gatePolling = true
        handler.post(gatePoll)
    }

    private val gatePoll = object : Runnable {
        override fun run() {
            gatePolling = false
            if (!gate.isArmed && !stoppedCable.isArmed) return
            val now = SystemClock.elapsedRealtime()
            val present = phonePresent()
            updateStoppedCable(present, now)
            gate.onPresence(present, now)
            if (gate.isArmed) {
                if (gate.isOpen(now)) {
                    gate.disarm()
                    Log.i(TAG, "手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上，可以重新连接")
                    if (connectionWanted && attempt == null) beginAttempt()
                } else if (connectionWanted && attempt == null) {
                    apply(ConnectionSignal.ReplugWaiting(unplugged = !present))
                }
            }
            if (gate.isArmed || stoppedCable.isArmed) {
                gatePolling = true
                handler.postDelayed(this, GATE_POLL_MS)
            }
        }
    }

    /** 车机上插着处于可用状态（普通、USB 调试、USB 网卡）的华为 / 荣耀手机。 */
    private fun phonePresent(): Boolean = phoneModes().any { it in PRESENT_MODES }

    private fun phoneModes(): List<PhoneUsbMode> {
        val usb = usbManager ?: return emptyList()
        return try {
            usb.deviceList.values.map(UsbDescriber::phoneMode)
        } catch (e: RuntimeException) {
            emptyList()
        }
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        // 先置位：服务起来时据此决定留在前台还是退出。
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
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

    private fun apply(signal: ConnectionSignal) {
        val before = mutableState.value
        val after = ConnectionReducer.reduce(before, signal)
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
        handler.post(block)
    }

    private fun WiredState.toProgress(): WiredProgress? = when (this) {
        WiredState.Idle -> null
        WiredState.WaitingForPhone -> WiredProgress.WaitingForPhone
        WiredState.UsbDebuggingOn -> WiredProgress.UsbDebuggingOn
        is WiredState.WaitingForUsbPermission -> WiredProgress.WaitingForUsbPermission(forNetwork = stage == UsbStage.USB_NETWORK)
        WiredState.SendingCarInfo -> WiredProgress.SendingCarInfo
        is WiredState.WaitingForPhoneSwitch -> WiredProgress.WaitingForPhoneSwitch(slow)
        WiredState.OpeningNetwork -> WiredProgress.OpeningNetwork
        is WiredState.Connected -> WiredProgress.NetworkReady
        is WiredState.Ended -> WiredProgress.Ended(reason, replugRequired, detail)
    }

    /** 选一个空闲端口作控制监听端口（配置要求具体端口）。之后执行器在同一端口上开监听，中间被占的概率可以忽略。 */
    @Throws(IOException::class)
    private fun pickControlPort(): Int {
        // 不能用 use{}：ServerSocket 实现 Closeable 是 API 19 才有，安卓 4.1 上会 ClassCastException。
        val probe = ServerSocket()
        try {
            probe.reuseAddress = true
            probe.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0))
            return probe.localPort
        } finally {
            try {
                probe.close()
            } catch (ignored: IOException) {
            }
        }
    }

    companion object {
        private const val TAG = "OpenHC-Connection"
        private const val TAG_SESSION = "OpenHC-Session"

        /** 车机在 USB 网卡上的地址：carInfo 里这个字段定长 14 个字符，取 192.168.66.x 里正好 14 个字符的一个。 */
        const val CAR_IP = "192.168.66.150"
        private val CAR_ADDRESS =
            InetAddress.getByAddress(CAR_IP.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address

        private const val WIRED_PREFIX_LENGTH = 24
        private const val VPN_SESSION_NAME = "OpenHC"

        /** 执行器收尾后再等这么久才停有线链路，让 TEARDOWN 等最后几个包经 USB 发出去。 */
        private const val LINK_DRAIN_MS = 200L

        /** 停有线会话后等它报结束的上限。 */
        private const val WIRED_STOP_TIMEOUT_MS = 15_000L

        /** 手机要连续拔下这么久，才自动开始下一次连接。 */
        private const val REPLUG_ABSENT_MS = 5_000L
        private const val GATE_POLL_MS = 500L
        private const val WATCH_SLICE_MS = 60_000L

        private const val FOREGROUND_FAILED = "前台服务启动失败"

        private val PRESENT_MODES = setOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING, PhoneUsbMode.NCM)
    }
}
