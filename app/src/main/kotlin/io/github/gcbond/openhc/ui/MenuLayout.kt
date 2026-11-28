package io.github.gcbond.openhc.ui

import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.wireless.WirelessPhase

/** 页面按实际可用的 dp 排布，而不是按车机的物理像素数。 */
internal data class MenuLayout(val width: Float, val height: Float) {
    val compact = height < 500f
    val side = if (width >= 600f) 28f else 16f
    val gap = if (compact) 12f else 18f
    val contentWidth = (width - 2 * side).coerceAtLeast(1f)
    val cardPadding = if (compact) 16f else 24f
    val cardWidth = (contentWidth - 2 * cardPadding).coerceAtLeast(1f)
    val homeColumns = contentWidth >= 640f
    val settingsRail = contentWidth >= 700f
    val railWidth = if (compact) 176f else 212f
    val themePlacement = when {
        contentWidth >= 720f -> ThemePlacement.CENTER
        contentWidth >= 254f -> ThemePlacement.INLINE
        else -> ThemePlacement.SECOND_ROW
    }

    /** 矮屏先缩二维码但不丢连接码，剩下的内容可以随整页滚动。 */
    fun qrSize(): Float {
        val width = if (homeColumns) (cardWidth - gap) / 2 else cardWidth
        val heightBudget = (height - if (homeColumns) 172f else 216f).coerceAtLeast(QrPinLayout.FLOOR_QR)
        return minOf(width, heightBudget, QrPinLayout.MAX_QR).coerceAtLeast(1f)
    }
}

internal enum class ThemePlacement { CENTER, INLINE, SECOND_ROW }

internal enum class HomeCard { IDLE, WIRED, WIRELESS, SCAN }

/** 只选择要显示的卡片，不参与启动、权限和有线/无线的互斥。 */
internal object HomeCardPolicy {
    fun select(wired: Phase, wireless: WirelessPhase, hasQr: Boolean, usbBluetooth: Boolean): HomeCard {
        // USB 蓝牙准备阶段会先请空等插线的会话收尾，不要把无线进度和停止入口藏起来。
        val usbTakingWait = usbBluetooth &&
            (wired == Phase.PREPARING || wired == Phase.WAITING_FOR_PHONE || wired == Phase.STOPPING)
        if (wired != Phase.IDLE && !(usbTakingWait && wireless != WirelessPhase.IDLE)) return HomeCard.WIRED
        return when {
            wireless == WirelessPhase.IDLE -> HomeCard.IDLE
            wireless == WirelessPhase.WAITING_FOR_SCAN && hasQr -> HomeCard.SCAN
            else -> HomeCard.WIRELESS
        }
    }

    fun offerUsbScanWhileWaiting(wired: Phase, wiredOnly: Boolean, usbBluetooth: Boolean, phonePlugged: () -> Boolean): Boolean =
        (wired == Phase.PREPARING || wired == Phase.WAITING_FOR_PHONE) && !wiredOnly && usbBluetooth && !phonePlugged()
}
