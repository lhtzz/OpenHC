package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.core.session.WirelessTimeouts

/**
 * 无线连接里 WiFi 那一段：车机开热点，手机像连普通 WiFi 一样连上来。纯逻辑，不引用安卓类，由 JVM 单元测试覆盖；
 * 接线见 WirelessController。
 *
 * - 系统要求：安卓 8.0 起用系统的「只供本地通信」热点（`startLocalOnlyHotspot`，手机只借用这条链路、不影响车机上网）；
 *   安卓 8.0 以下退回隐藏接口 `setWifiApEnabled`，开的是**普通个人热点**——手机走这个热点上网时用的是车机的数据网络，
 *   车机没联网时手机也上不了网。这个隐藏接口从安卓 4.0.3 起就有，本应用的 minSdk（安卓 4.1）起都能试；
 *   真能不能开由运行时反射探测（`LegacyHotspot.available()`）决定，不按版本号硬判。
 * - 开始前不要求车机 WiFi 开着：开热点时单射频车机自己连着的 WiFi 本来就会断。
 * - 一般等手机认证通过以后才开热点：等扫码、等回连、没通过认证的连接都不动车机的 WiFi。
 *   例外：CM591 开机发现会在 BLE 广播发出后同步预热热点（手机确认后要直接加入，等认证通过再开容易超时）。
 * - 一般建网限 15 秒。安卓 4.1/4.2 的 USB 蓝牙使用应用热点时，仅在缺 IPv4 的情况下允许重开一次，建网窗口 28 秒。
 */
object WirelessNetworkPlan {
    /**
     * 旧接口（`setWifiApEnabled`）的版本下限，取本应用的 minSdk（安卓 4.1 / API 16）。
     *
     * AOSP 源码核实：`WifiManager.setWifiApEnabled` 从安卓 4.0.3 起就有，`WifiService.setWifiApEnabled` 在
     * 4.0～4.4 上只校验 `CHANGE_WIFI_STATE`（安装即授予），安卓 6.0 起才多要 `WRITE_SETTINGS`。
     * 按版本号卡没有意义——能不能开交给运行时反射探测（`LegacyHotspot.available()`），探测不到时
     * `LocalHotspot` 会报「这台车机的系统没有旧的热点接口，开不了热点」。
     */
    const val LEGACY_HOTSPOT_MIN_SDK = 16

    /** 系统的本地热点从安卓 8.0（API 26）起才有。 */
    const val HOTSPOT_MIN_SDK = 26

    /**
     * 开机后多久才允许开本地热点。安卓 4.x 的旧接口在系统 Wi-Fi 服务初始化完之前开不稳：
     * 2026-12-09 的日志里，开机后 19～21 秒开的热点 3 次里有 3 次被系统收回或拿不到 IPv4；
     * 开机后 30 秒开的 8 次全部正常。冷启动发现整体按这个下限起（除非用「车机自带热点」）。
     */
    const val HOTSPOT_BOOT_SETTLE_MILLIS = 30_000L

    /** 开热点的时限：间隔最多 3.5 秒 + 系统开热点（实测一两秒）+ 等网卡地址最多 3 秒，再留余量。 */
    const val HOTSPOT_NETWORK_START_MILLIS = 15_000L
    private const val LEGACY_USB_RECOVERY_NETWORK_MILLIS = 28_000L

    /** 车机自带热点不需要应用开热点；只有应用在旧系统开热点时才做接口探测。 */
    fun hotspotSupported(sdkInt: Int, carHotspot: Boolean = false, legacyAvailable: () -> Boolean): Boolean =
        sdkInt >= HOTSPOT_MIN_SDK || (usesLegacyHotspot(sdkInt) && (carHotspot || legacyAvailable()))

    /**
     * 这个系统版本开的是不是普通个人热点（安卓 8.0 以下走旧接口）。是的话热点会占用车机的数据网络、
     * 安卓 6～7 还要用户去系统设置里给「修改系统设置」权限，界面上要提醒。
     */
    fun usesLegacyHotspot(sdkInt: Int): Boolean = sdkInt in LEGACY_HOTSPOT_MIN_SDK until HOTSPOT_MIN_SDK

    /** 旧 USB 蓝牙路径区分协商、等手机 WiFi 地址、手机连接 TCP；不改有线或其它无线后端的重试。 */
    fun timeouts(legacyUsbBluetooth: Boolean = false, carHotspot: Boolean = false): WirelessTimeouts =
        if (legacyUsbBluetooth) WirelessTimeouts(
            // 手机偶尔会卡一下：真车日志（2026-12-09）里两次都是车机开了认证子通道、回了通道号，
            // 手机 5 秒内没有任何动作，会话被判死。成功时手机 0.1～0.4 秒就连上了，放宽到 15 秒不影响正常连接。
            authChannelAcceptMillis = 15_000L,
            networkStartMillis = if (carHotspot) HOTSPOT_NETWORK_START_MILLIS else LEGACY_USB_RECOVERY_NETWORK_MILLIS,
            wifiNegotiationMillis = 20_000L,
            peerWifiAddressMillis = 8_000L,
            peerWifiAddressRetryMillis = 2_500L,
            // 无线第一次连的时候手机刚起 HiCar：真车日志里连上控制通道后 5 秒还没握手，放宽到 12 秒。
            nearbyHandshakeMillis = 12_000L,
        ) else WirelessTimeouts(networkStartMillis = HOTSPOT_NETWORK_START_MILLIS)
}
