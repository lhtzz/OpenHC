package io.github.gcbond.openhc.platform.wifi

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock

/** 车主在设置里填的车机自带热点：名称、密码、频段。toString 不含名称和密码。 */
class CarHotspotSettings(
    val networkName: String,
    val passphrase: String,
    val band: WifiBand,
    val autoStartSaved: Boolean = false,
) {
    override fun toString() = "CarHotspotSettings(${band.label}，自动打开=${if (autoStartSaved) "开" else "关"}，网络名与密码不显示)"
}

/**
 * 用车机自带的热点（车主在车机设置里打开、在 OpenHC 里填名称和密码）给手机加入，不开本地热点。用法同 [LocalHotspotHandle]。
 *
 * - 默认等车主自己开热点。[start] 后找开着的热点网卡；旧车机可选择在手机认证后用系统已保存的配置打开。
 * - 自动打开只在热点确实没开、Wi-Fi 客户端已关、配置可读且名称和密码一致时才试，不改系统热点配置；
 *   系统不接受时仍可手动打开。[FIND_WAIT_MS] / [AUTO_FIND_WAIT_MS] 控制找网卡时限；
 * - 名称、密码用车主填的；BSSID 读热点网卡的硬件地址，读不到（安卓 11 起）由它的 IPv6 链路本地地址反推
 *   （[LocalHotspotRules.pickBssid]）；手机按 BSSID 找网，地址不对不加入；
 * - 频率按车主选的频段报常用信道（[LocalHotspotRules.estimateFrequency]）：同一频段内信道报错了手机还能自己找到（2026-11 实车）。
 * - 热点是车主的，[stop] 不关它；开着期间每 [WATCH_MS] 看一次网卡上的地址还在不在，没了报 [LocalHotspotEvents.onLost]。
 *
 * 车机自带热点能开在 5 GHz（本地热点在不少车机上只能 2.4 GHz），开着时系统不扫描 WiFi，投屏不容易被打断。
 * 线程：自己的工作线程；[LocalHotspotEvents] 在这条线程上回调。
 */
class CarHotspot(
    context: Context,
    private val settings: CarHotspotSettings,
    private val events: LocalHotspotEvents,
    private val log: (String) -> Unit,
) : LocalHotspotHandle {
    private val app: Context = context.applicationContext ?: context
    private val thread = HandlerThread("OpenHC-CarHotspot").also { it.start() }
    private val handler = Handler(thread.looper)

    // stop() 可由其他线程发出，避免停止后又开始请求打开热点。
    @Volatile private var stopped = false
    // 以下只在工作线程上访问。
    private var wifi: WifiManager? = null
    private var deadline = 0L
    private var openedByRequest = false
    private var autoHint: String? = null
    private var ready: LocalHotspot? = null
    private val find = Runnable { find() }
    private val watch = Runnable { watch() }

    override fun start() {
        handler.post {
            if (stopped || deadline != 0L) return@post
            wifi = runCatching { app.getSystemService(Context.WIFI_SERVICE) as? WifiManager }.getOrNull()
            log("用车机自带热点（$settings）：准备热点网卡")
            val manager = wifi
            if (settings.autoStartSaved && supportsSavedAutoStart(Build.VERSION.SDK_INT) && manager != null) {
                startSavedHotspot(manager)
            }
            deadline = now() + if (openedByRequest) AUTO_FIND_WAIT_MS else FIND_WAIT_MS
            find()
        }
    }

    /** 停止并退出工作线程。没找到热点、热点丢了时自己已经置了 [stopped]，这里照样要退线程。 */
    override fun stop() {
        stopped = true
        handler.post {
            handler.removeCallbacksAndMessages(null)
            // 队列已经清空；quitSafely() 从 API 18 才有。
            thread.quit()
        }
    }

    /** 只在用户打开试验开关时调用，最多提交一次开启请求。 */
    @Suppress("DEPRECATION")
    private fun startSavedHotspot(manager: WifiManager) {
        if (!LegacyHotspot.available()) {
            noteAutoSkipped("系统没有可用的旧热点接口")
            return
        }
        try {
            val decision = SavedCarHotspotPolicy.decide(LegacyHotspot.state(manager), isStationDisabled(manager)) {
                val config = LegacyHotspot.currentConfiguration(manager)
                val keyManagement = config?.allowedKeyManagement
                val hasPsk = keyManagement != null && !keyManagement.get(WifiConfiguration.KeyMgmt.NONE) &&
                    (keyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) || keyManagement.get(WifiConfiguration.KeyMgmt.WPA2_PSK))
                SavedCarHotspotPolicy.matches(settings, config?.SSID, config?.preSharedKey, hasPsk)
            }
            when (decision) {
                SavedCarHotspotPolicy.Decision.EXISTING -> log("系统热点已开启或正在启动，不重复打开")
                SavedCarHotspotPolicy.Decision.STATION_ACTIVE -> noteAutoSkipped("车机 Wi-Fi 客户端未关闭，不自动切断")
                SavedCarHotspotPolicy.Decision.CONFIG_MISMATCH -> noteAutoSkipped("无法核对系统已保存的加密热点，或热点名/密码不一致")
                SavedCarHotspotPolicy.Decision.OTHER_STATE -> noteAutoSkipped("当前热点状态不适合自动打开")
                SavedCarHotspotPolicy.Decision.OPEN_SAVED -> {
                    if (stopped) return
                    // 再查一次，避免和车主在设置里手动启动或打开车机 Wi-Fi 争抢。
                    if (LegacyHotspot.state(manager) != SavedCarHotspotPolicy.AP_DISABLED || !isStationDisabled(manager)) {
                        noteAutoSkipped("热点或车机 Wi-Fi 状态已变化")
                        return
                    }
                    if (stopped) return
                    // null = 用系统原来保存的配置，不写新名称、密码或信道。
                    openedByRequest = LegacyHotspot.enable(manager, null, true)
                    if (openedByRequest) log("已请求用系统原配置打开车机热点，等待网卡就绪")
                    else noteAutoSkipped("车机拒绝自动打开热点")
                }
            }
        } catch (e: RuntimeException) {
            noteAutoSkipped("车机不允许自动打开热点（${e.javaClass.simpleName}）")
        }
    }

    private fun isStationDisabled(manager: WifiManager) = manager.wifiState == WifiManager.WIFI_STATE_DISABLED

    private fun noteAutoSkipped(reason: String) {
        autoHint = reason
        log("车机自带热点未自动打开：$reason；可手动打开后重试")
    }

    private fun pickHotspot(): Pair<String, String>? {
        val manager = wifi
        if (openedByRequest && manager != null) {
            val state = LegacyHotspot.state(manager)
            if (state == SavedCarHotspotPolicy.AP_FAILED) autoHint = "系统报告热点启动失败"
            if (state != SavedCarHotspotPolicy.AP_ENABLED) return null
        }
        return LocalHotspotRules.pickInterface(emptyMap(), InterfaceAddresses.ipv4Snapshot(), stationIpv4())
    }

    private fun find() {
        if (stopped || ready != null) return
        val picked = pickHotspot()
        if (picked == null) {
            if (now() < deadline) {
                handler.postDelayed(find, POLL_MS)
                return
            }
            stopped = true
            val reason = autoHint ?: if (openedByRequest) "已请求自动打开，但热点网卡未就绪" else null
            val wait = (if (openedByRequest) AUTO_FIND_WAIT_MS else FIND_WAIT_MS) / 1000
            val hint = reason?.let { "（$it）" }.orEmpty()
            events.onFailed("没找到车机自带热点$hint：请在车机设置里打开热点，再连接（等了 $wait 秒）")
            return
        }
        val (iface, ip) = picked
        val hardware = InterfaceAddresses.hardwareAddress(iface)
        val linkLocal = InterfaceAddresses.linkLocalMac(iface)
        val (bssid, macSource) = LocalHotspotRules.pickBssid(null, hardware, null, linkLocal)
        log(
            "热点网卡 $iface（$ip）：硬件地址 ${MacText.mask(MacText.of(hardware) ?: "读不到")}，" +
                "由 IPv6 链路本地地址反推 ${MacText.mask(linkLocal ?: "推不出")}；BSSID 用 ${macSource.label}",
        )
        InterfaceAddresses.crossCheck(MacText.of(hardware), linkLocal)?.let(log)
        if (macSource == HotspotMacSource.PLACEHOLDER) log("读不到热点的真实地址，连接串里用占位值：手机认不出这个热点，多半连不上")
        val (frequency, frequencySource) = LocalHotspotRules.estimateFrequency(HotspotBandHint(settings.band, 0))
        val hotspot = LocalHotspot(
            ip, settings.networkName, bssid, settings.passphrase, frequency, iface, macSource, frequencySource, HotspotSecurity.OK,
        )
        ready = hotspot
        if (stopped) return
        log("车机自带热点就绪：$hotspot；频率：${frequencySource.label}")
        events.onReady(hotspot)
        handler.postDelayed(watch, WATCH_MS)
    }

    private fun watch() {
        val current = ready ?: return
        if (stopped) return
        val addresses = InterfaceAddresses.ipv4Snapshot()[current.interfaceName].orEmpty()
        if (current.localIp !in addresses) {
            stopped = true
            events.onLost("车机自带热点关了（网卡 ${current.interfaceName} 上没有地址了）")
            return
        }
        handler.postDelayed(watch, WATCH_MS)
    }

    /** 车机作为终端连着别的 WiFi 时的 IPv4：选热点网卡时排除它。 */
    @Suppress("DEPRECATION")
    private fun stationIpv4(): String? = try {
        val ip = wifi?.connectionInfo?.ipAddress ?: 0
        if (ip == 0) null else "${ip and 0xFF}.${ip ushr 8 and 0xFF}.${ip ushr 16 and 0xFF}.${ip ushr 24 and 0xFF}"
    } catch (e: RuntimeException) {
        null
    }

    private fun now() = SystemClock.elapsedRealtime()

    companion object {
        /** 只给本分支已支持的 Jelly Bean 4.1 / 4.2 暴露自动打开试验。 */
        fun supportsSavedAutoStart(sdkInt: Int): Boolean = sdkInt in 16..17

        /** 车主刚打开热点时网卡可能还没地址，最多等这么久。 */
        private const val FIND_WAIT_MS = 5_000L
        private const val AUTO_FIND_WAIT_MS = 11_000L // 不超过协议层的 15 秒
        private const val POLL_MS = 500L
        private const val WATCH_MS = 2_000L
    }
}

/** 旧系统开车机原热点的判定，不依赖 Android stub 或实际网卡。 */
internal object SavedCarHotspotPolicy {
    const val AP_DISABLED = 11
    private const val AP_ENABLING = 12
    const val AP_ENABLED = 13
    const val AP_FAILED = 14

    enum class Decision { EXISTING, STATION_ACTIVE, CONFIG_MISMATCH, OTHER_STATE, OPEN_SAVED }

    fun decide(apState: Int, stationDisabled: Boolean, matchesConfiguration: () -> Boolean): Decision = when {
        apState == AP_ENABLED || apState == AP_ENABLING -> Decision.EXISTING
        apState != AP_DISABLED -> Decision.OTHER_STATE
        !stationDisabled -> Decision.STATION_ACTIVE
        !matchesConfiguration() -> Decision.CONFIG_MISMATCH
        else -> Decision.OPEN_SAVED
    }

    fun matches(settings: CarHotspotSettings, ssid: String?, passphrase: String?, psk: Boolean): Boolean =
        psk && settings.networkName.isNotEmpty() && settings.passphrase.isNotEmpty() &&
            sameSavedValue(ssid, settings.networkName) && sameSavedValue(passphrase, settings.passphrase)

    private fun sameSavedValue(saved: String?, configured: String): Boolean = saved == configured || saved == "\"$configured\""
}
