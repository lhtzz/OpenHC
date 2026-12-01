package io.github.gcbond.openhc

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.ConnectionController
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.connection.PhoneUsbAttachActivity
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.connection.StartPolicy
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.projection.ProjectionFrame
import io.github.gcbond.openhc.projection.ProjectionOwner
import io.github.gcbond.openhc.projection.ProjectionPageSlot
import io.github.gcbond.openhc.projection.ProjectionView
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.settings.LogExport
import io.github.gcbond.openhc.settings.PendingSetting
import io.github.gcbond.openhc.settings.ReconnectReminder
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.ui.HomeActions
import io.github.gcbond.openhc.ui.HomeView
import io.github.gcbond.openhc.ui.MenuContext
import io.github.gcbond.openhc.ui.MenuPalette
import io.github.gcbond.openhc.ui.SettingsView
import io.github.gcbond.openhc.ui.WirelessActions
import io.github.gcbond.openhc.wireless.WirelessController
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStartFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 唯一的界面：首页、设置、全屏投屏页。连接本身在 [ConnectionController] 和前台服务里，界面关掉不影响。
 *
 * android4-support 分支：从 ComponentActivity + Compose 改成系统 [Activity] + 原生 View。
 * 状态仍由 StateFlow 推过来，这里订阅后在主线程重画当前页面。
 * 权限申请从 registerForActivityResult 改成 requestPermissions / startActivityForResult（兼容安卓 4.1）。
 *
 * 界面打开且手机插着，或此时插入手机时，优先尝试有线。无线已经接到手机时不切换。
 */
class MainActivity : Activity() {

    private enum class StartKind(val plugged: Boolean = false) {
        START, BOOT, USB_ATTACHED(plugged = true), USB_PRESENT(plugged = true),
    }

    private enum class Screen { HOME, SETTINGS, PROJECTION }

    private class SettingsEntry(val attempts: ReconnectReminder.Attempts, val values: Map<PendingSetting, Any?>)

    private lateinit var settings: AppSettings
    private var settingsEntry: SettingsEntry? = null
    private var pendingStart: StartKind? = null
    private var vpnConfirmationInFlight = false
    private var usbReceiverRegistered = false

    private val usbAttached = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) checkUsbAttach(intent)
        }
    }

    private val controller: ConnectionController get() = (application as OpenHcApp).connection
    private val wireless: WirelessController get() = (application as OpenHcApp).wireless

    private lateinit var wirelessStart: WirelessStartFlow

    private lateinit var root: FrameLayout
    private lateinit var menuLayer: FrameLayout
    private lateinit var menu: MenuContext
    private var homeView: HomeView? = null
    private var settingsView: SettingsView? = null
    private val projectionPage = ProjectionPageSlot(::mountProjectionPage, ::unmountProjectionPage)
    private var projectionHostStarted = false

    private class ProjectionPage(val frame: ProjectionFrame, val view: ProjectionView, val notice: TextView) {
        var touchResets: Int? = null

        fun setPresenting(value: Boolean) {
            if (!value) frame.setProjectionActive(false)
            view.setPresenting(value)
            if (value) frame.setProjectionActive(true)
        }
    }

    private var screen = Screen.HOME
    private var projectionWireless = false
    private var autoShownAttempt = 0
    private var autoShownWireless = 0

    private lateinit var identity: IdentityLoader.Result
    private var scope: CoroutineScope? = null
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        menu = MenuContext(this, settings.lightMenu)
        identity = IdentityLoader.load(this)
        wirelessStart = WirelessStartFlow(this) { wireless }

        root = FrameLayout(this).apply { setBackgroundColor(MenuPalette.Dark.background) }
        // 首页、设置盖在投屏画布上，而不是令 SurfaceView 不可见或把它移出窗口。
        // 用不透明背景遮住画面，子控件没消费的点击也由这层截住。
        menuLayer = FrameLayout(this).apply {
            setBackgroundColor(menu.palette.background)
            isClickable = true
        }
        root.addView(menuLayer, fillParent())
        setContentView(root)

        if (savedInstanceState == null) handleLaunch(intent)
        observe()
    }

    /**
     * 订阅三份状态（有线、无线、各自的解码器与触摸重置计数）。
     * 菜单按状态重画；投屏画布随当前会话保留，只更新尺寸、解码器和提示，状态变化不重新挂载视图。
     */
    private fun observe() {
        val j = Job()
        job = j
        val s = CoroutineScope(Dispatchers.Main + j)
        scope = s
        s.launch { controller.state.collect { renderCurrent() } }
        s.launch { wireless.state.collect { renderCurrent() } }
        s.launch { controller.decoder.collect { renderCurrent() } }
        s.launch { wireless.decoder.collect { renderCurrent() } }
        s.launch { controller.touchResets.collect { renderCurrent() } }
        s.launch { wireless.touchResets.collect { renderCurrent() } }
        renderCurrent()
    }

    override fun onDestroy() {
        job?.cancel()
        projectionPage.close()
        super.onDestroy()
    }

    /**
     * 决定现在显示哪一页。
     *
     * 自动切投屏：任何一边进入投屏就切到投屏页；用户按返回回首页后，同一次连接不再强拉回去（用 attempt 记）。
     * 投屏结束回首页；要输连接码时也从设置页回首页。
     */
    private fun renderCurrent() {
        val wired = controller.state.value
        val w = wireless.state.value

        if (w.phase == WirelessPhase.PROJECTING && autoShownWireless != w.attempt) {
            autoShownWireless = w.attempt
            projectionWireless = true
            screen = Screen.PROJECTION
        }
        if (wired.phase == Phase.PROJECTING && autoShownAttempt != wired.attempt) {
            autoShownAttempt = wired.attempt
            projectionWireless = false
            screen = Screen.PROJECTION
        }
        if (screen == Screen.PROJECTION) {
            val still = if (projectionWireless) w.phase == WirelessPhase.PROJECTING else wired.phase == Phase.PROJECTING
            if (!still) screen = Screen.HOME
        }
        if (wired.phase == Phase.PAIRING && screen == Screen.SETTINGS) screen = Screen.HOME
        if (screen != Screen.SETTINGS) settingsEntry = null

        val requested = if (screen != Screen.PROJECTION) null else {
            ProjectionOwner(projectionWireless, if (projectionWireless) w.attempt else wired.attempt)
        }
        val retained = projectionPage.reconcile(requested) { owner ->
            if (owner.wireless) w.phase == WirelessPhase.PROJECTING && w.attempt == owner.attempt
            else wired.phase == Phase.PROJECTING && wired.attempt == owner.attempt
        }
        retained?.let { entry ->
            if (requested == null) entry.page.setPresenting(false)
            updateProjection(entry.page, entry.owner, if (entry.owner.wireless) w.projection else wired)
        }

        when (screen) {
            Screen.HOME -> showHome(wired, w)
            Screen.SETTINGS -> showSettings()
            Screen.PROJECTION -> {
                menuLayer.visibility = View.GONE
                retained?.page?.setPresenting(true)
            }
        }
    }

    private fun showHome(
        wired: ConnectionUiState,
        w: io.github.gcbond.openhc.wireless.WirelessUiState,
    ) {
        val view = homeView ?: HomeView(menu).also { homeView = it }
        view.render(
            wired = wired,
            wireless = w,
            identity = identity,
            actions = HomeActions(
                onStart = { requestStart(StartKind.START) },
                onStop = { controller.stop() },
                onRetryNow = { wireless.yieldToWired(controller::retryNow) },
                onGrantVpn = { requestStart(StartKind.START) },
                onResetTrustStore = { wireless.yieldToWired(controller::resetTrustStoreAndStart) },
                phonePlugged = { BootStart.phonePlugged(this) },
            ),
            wirelessActions = WirelessActions(
                onStart = { wirelessStart.start() },
                onStop = { wireless.stop() },
                onShowProjection = {
                    if (w.phase == WirelessPhase.PROJECTING) {
                        projectionWireless = true
                        screen = Screen.PROJECTION
                        renderCurrent()
                    }
                },
                onOpenSettings = ::openSettings,
                onOpenAppSettings = { wirelessStart.openAppSettings() },
                onEnableBluetooth = { wirelessStart.requestEnableBluetooth() },
                onResetTrustStore = { wireless.resetTrustStoreAndStart() },
            ),
            onShowProjection = {
                if (wired.phase == Phase.PROJECTING) {
                    projectionWireless = false
                    screen = Screen.PROJECTION
                    renderCurrent()
                }
            },
            onOpenSettings = ::openSettings,
            onThemeChanged = ::setMenuLight,
        )
        setContent(view)
    }

    private fun openSettings() {
        val attempts = ReconnectReminder.attempts(controller.state.value, wireless.state.value)
        settingsEntry = if (attempts.active) SettingsEntry(attempts, ReconnectReminder.read(this, settings)) else null
        screen = Screen.SETTINGS
        renderCurrent()
    }

    private fun closeSettings() {
        val changes = settingsEntry?.let { entry ->
            ReconnectReminder.changed(
                entry.values, ReconnectReminder.read(this, settings), entry.attempts,
                ReconnectReminder.attempts(controller.state.value, wireless.state.value),
            )
        }.orEmpty()
        settingsEntry = null
        wireless.onSettingsClosed()
        screen = Screen.HOME
        renderCurrent()
        if (changes.isNotEmpty() && screen == Screen.HOME) {
            val names = changes.map { getString(it.title) }.distinct().joinToString("、")
            AlertDialog.Builder(menu.platformContext)
                .setTitle(R.string.settings_reconnect_title)
                .setMessage(getString(R.string.settings_reconnect_message, names))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun showSettings(refresh: Boolean = false) {
        val view = settingsView ?: SettingsView(menu).also { settingsView = it }
        view.render(
            settings = settings,
            systemBluetoothAddress = DeviceInfo.systemBluetoothAddress(this),
            // 「自动读取」按钮：用户手动触发，把所有来源的候选值都列出来让车主挑。
            onReadCandidates = { DeviceInfo.bluetoothAddressCandidates(this) },
            onBack = ::closeSettings,
            onThemeChanged = ::setMenuLight,
            refresh = refresh,
        )
        setContent(view)
    }

    private fun setMenuLight(light: Boolean) {
        if (screen == Screen.PROJECTION || menu.light == light) return
        settings.lightMenu = light
        menu.light = light
        menuLayer.setBackgroundColor(menu.palette.background)
        // 仅刷新菜单，不能重建 Activity 或增加投屏画布的挂载/解绑。
        when (screen) {
            Screen.HOME -> showHome(controller.state.value, wireless.state.value)
            Screen.SETTINGS -> settingsView?.refreshAppearance()
            Screen.PROJECTION -> Unit
        }
    }

    private fun mountProjectionPage(owner: ProjectionOwner): ProjectionPage {
        val immersive = io.github.gcbond.openhc.connection.DisplayArea.activeFullScreen
        val view = ProjectionView(this).apply {
            setHostStarted(projectionHostStarted)
            fullScreen = immersive
            onInput = { input ->
                if (owner.wireless) wireless.sendInput(input) else controller.sendInput(input)
            }
        }
        val notice = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            textSize = 15f
            setBackgroundColor(0xAA000000.toInt())
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val frame = ProjectionFrame(this, immersive, view).apply {
            addView(view, fillParent())
            addView(
                notice,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(12)
                    topMargin = dp(12)
                },
            )
        }
        root.addView(frame, 0, fillParent())
        return ProjectionPage(frame, view, notice)
    }

    private fun updateProjection(page: ProjectionPage, owner: ProjectionOwner, state: ConnectionUiState) {
        page.view.setVideoSize(state.videoWidth, state.videoHeight)
        page.view.attachDecoder(if (owner.wireless) wireless.decoder.value else controller.decoder.value)
        val resets = if (owner.wireless) wireless.touchResets.value else controller.touchResets.value
        if (page.touchResets != resets) {
            page.touchResets = resets
            page.view.resetTouches()
        }
        val message = when {
            !state.firstFrame -> getString(R.string.projection_waiting_frame)
            state.decoderProblem != null -> getString(R.string.projection_decoder_problem, state.decoderProblem)
            else -> ""
        }
        if (page.notice.text != message) page.notice.text = message
        page.notice.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun unmountProjectionPage(page: ProjectionPage) {
        page.setPresenting(false)
        page.view.onInput = null
        page.view.attachDecoder(null)
        root.removeView(page.frame)
    }

    private fun setContent(view: View) {
        if (menuLayer.childCount != 1 || menuLayer.getChildAt(0) !== view) {
            menuLayer.removeAllViews()
            menuLayer.addView(view, fillParent())
        }
        menuLayer.visibility = View.VISIBLE
    }

    private fun fillParent() =
        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onStart() {
        super.onStart()
        projectionHostStarted = true
        projectionPage.mountedPage?.view?.setHostStarted(true)
        try {
            ContextCompat.registerReceiver(
                this, usbAttached, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            usbReceiverRegistered = true
        } catch (e: RuntimeException) {
            Log.w(TAG, "注册 USB 接入监听失败，仍可手动连接", e)
        }
        if (wireless.phoneOnWireless) return
        controller.checkCableStart(wakeSession = false, allowStart = true) {
            if (projectionHostStarted && !isFinishing && (settings.wiredLwipEnabled || VpnConsent.isGranted(this))) {
                requestStart(StartKind.USB_PRESENT)
            }
        }
    }

    override fun onStop() {
        projectionHostStarted = false
        projectionPage.mountedPage?.view?.setHostStarted(false)
        if (usbReceiverRegistered) {
            unregisterReceiver(usbAttached)
            usbReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (screen == Screen.SETTINGS) showSettings(refresh = true)
        // 手机点「车机」图标暂停投屏时要回车机桌面，只在界面在前台时处理（见 CarHome）。
        io.github.gcbond.openhc.connection.CarHome.attach(this)
        wireless.onAppForeground()
    }

    override fun onPause() {
        io.github.gcbond.openhc.connection.CarHome.detach(this)
        super.onPause()
    }

    /**
     * 界面没处理的方向盘、媒体键交给 [io.github.gcbond.openhc.input.MediaKeys]：有能发键的连接时转给手机并吃掉，
     * 系统就不再把它派给别的媒体应用；没有连接时照常交给系统。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyUp(keyCode, event)

    /**
     * 返回键：设置页、投屏页都回首页；投屏时连接保持，可以再回到投屏画面。
     *
     * android4-support 分支：安卓 4.x 没有 OnBackPressedDispatcher / 预测性返回，只能走这个旧回调。
     * lint 的 GestureBackNavigation 是针对新系统的提醒，这里按设计忽略。
     */
    @Deprecated("安卓 4.x 上没有 OnBackPressedDispatcher")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        when (screen) {
            Screen.SETTINGS -> closeSettings()
            Screen.PROJECTION -> {
                screen = Screen.HOME
                renderCurrent()
            }
            Screen.HOME -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (BootStart.isBootLaunch(intent)) {
            if (BootStart.waitForCable(this)) {
                Log.i(TAG, "开机自动打开：开始等插线")
                requestStart(StartKind.BOOT)
            } else if (BootStart.usbDiscoveryWanted(this)) {
                Log.i(TAG, "开机自动打开：CM591 自动发现已启用，不抢空闲有线等待槽")
            } else {
                Log.i(TAG, "开机自动打开：不等插线（插线时由系统拉起本应用再开始有线），无线自动连手机")
            }
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            Log.i(TAG, "手机已连上，投屏界面带到前台")
        } else {
            handleUsbAttach(intent)
        }
    }

    private fun handleUsbAttach(intent: Intent?) {
        if (intent?.action != PhoneUsbAttachActivity.ACTION_PHONE_USB_GRANTED) return
        // 任务最初是插线拉起的话，从「最近任务」重开时系统会把那次的 Intent 再给一遍，那不是插线。
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        checkUsbAttach(intent)
    }

    private fun checkUsbAttach(intent: Intent) {
        @Suppress("DEPRECATION")
        val device = try {
            intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        } catch (e: RuntimeException) {
            return
        }
        val mode = device?.let(UsbDescriber::phoneMode) ?: return
        val allowStart = StartPolicy.newCablePhone(mode)
        if (!allowStart && mode != PhoneUsbMode.NCM) return
        if (wireless.phoneOnWireless) {
            DiagnosticLog.log(TAG, "无线已连接：忽略 USB 接入事件，有线仍停止")
            return
        }
        controller.checkCableStart(wakeSession = true, allowStart = allowStart) {
            if (projectionHostStarted && !isFinishing) requestStart(StartKind.USB_ATTACHED)
        }
    }

    private fun requestStart(kind: StartKind) {
        // 前台检查、系统接入可同时到；不要重复启动权限请求。
        if (pendingStart != null || vpnConfirmationInFlight) return
        if (if (kind.plugged) wireless.phoneOnWireless else wireless.blocksWired) {
            Log.i(TAG, "无线连接正在进行，不开始有线连接（$kind）")
            if (kind == StartKind.START) {
                controller.reportBlocked(Notice.StartFailed(getString(R.string.wireless_notice_wireless_active)))
            }
            return
        }
        pendingStart = kind
        if (!vpnConfirmationInFlight) askNextPermission()
    }

    /** 开始前的运行时权限按顺序问，每样只自动问一次；问完（同意与否）接着 [continueStart]。 */
    private fun askNextPermission() {
        val kind = pendingStart ?: return
        if (kind.plugged && wireless.phoneOnWireless) {
            pendingStart = null
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !settings.notificationPermissionAsked &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            settings.notificationPermissionAsked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
            return
        }
        val audio = AudioPreferences(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audio.micEnabled && !audio.micPermissionAsked && !MicPermission.granted(this)) {
            audio.micPermissionAsked = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        continueStart()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            WirelessStartFlow.REQUEST_CODE -> wirelessStart.onPermissionResult()
            REQ_NOTIFICATION -> askNextPermission()
            REQ_MIC -> {
                if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                    Log.i(TAG, "用户没有给录音权限：这次不声明车机麦克风")
                    Toast.makeText(this, R.string.mic_permission_denied, Toast.LENGTH_LONG).show()
                }
                askNextPermission()
            }
        }
    }

    private fun continueStart() {
        val kind = pendingStart ?: return
        if (vpnConfirmationInFlight) return
        if (settings.wiredLwipEnabled) {
            pendingStart = null
            dispatch(kind)
            return
        }
        when (val consent = VpnConsent.check(this)) {
            VpnConsent.Status.Granted -> {
                pendingStart = null
                dispatch(kind)
            }
            is VpnConsent.Status.NeedsUserConsent -> {
                if (kind == StartKind.USB_PRESENT) {
                    pendingStart = null
                    return
                }
                try {
                    // 开机拉起和插线请求可能同时到，不重复拉起同一个系统确认框。
                    vpnConfirmationInFlight = true
                    @Suppress("DEPRECATION")
                    startActivityForResult(consent.intent, REQ_VPN)
                    DiagnosticLog.log(TAG, "有线 VPN 授权：系统要求确认（$kind，API ${Build.VERSION.SDK_INT}）")
                } catch (e: ActivityNotFoundException) {
                    vpnConfirmationInFlight = false
                    pendingStart = null
                    controller.reportBlocked(Notice.VpnUnavailable(getString(R.string.vpn_dialog_missing)))
                }
            }
            is VpnConsent.Status.Unavailable -> {
                pendingStart = null
                controller.reportBlocked(Notice.VpnUnavailable(consent.reason))
            }
        }
    }

    @Deprecated("安卓 4.x 上没有 Activity Result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // 设置页「导出日志」：系统「另存为」界面选完目录回来，把日志写进去。
        if (requestCode == LogExport.REQ_SAVE) {
            val uri = if (resultCode == RESULT_OK) data?.data else null
            Toast.makeText(this, LogExport.finishSave(this, uri), Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode != REQ_VPN) return
        vpnConfirmationInFlight = false
        val kind = pendingStart
        pendingStart = null
        if (kind == null) return
        if (resultCode == RESULT_OK && VpnConsent.isGranted(this)) {
            DiagnosticLog.log(TAG, "有线 VPN 授权：已确认")
            dispatch(kind)
        } else {
            DiagnosticLog.log(TAG, "有线 VPN 授权：未获系统授权")
            controller.reportBlocked(Notice.VpnConsentRequired)
        }
    }

    private fun dispatch(kind: StartKind) {
        if (kind.plugged) {
            wireless.yieldToPluggedCable(controller::startPluggedCable)
            return
        }
        wireless.yieldToWired(controller::start)
    }

    private companion object {
        const val TAG = "OpenHC-App"
        const val REQ_NOTIFICATION = 1001
        const val REQ_MIC = 1002
        const val REQ_VPN = 1003
    }
}
