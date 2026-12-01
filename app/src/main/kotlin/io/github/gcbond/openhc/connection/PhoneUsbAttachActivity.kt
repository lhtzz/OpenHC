package io.github.gcbond.openhc.connection

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import io.github.gcbond.openhc.MainActivity
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.DiagnosticLog

/** 系统默认 USB 入口先在这里判断，不能先启动 MainActivity 再决定是否接管投屏。 */
class PhoneUsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            handleSystemAttach(intent)
        } finally {
            // Theme.NoDisplay 要在首次 onResume 之前退出，不创建投屏布局或 Surface。
            finish()
        }
    }

    private fun handleSystemAttach(attach: Intent?) {
        if (attach?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED ||
            attach.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        ) return
        val app = application as? OpenHcApp ?: return
        if (!UsbAutoConnect.isEnabled(app)) return
        val usb = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        try {
            val device = currentPhone(usb, attach) ?: return
            val mode = UsbDescriber.phoneMode(device)
            val wirelessConnected = app.wireless.phoneOnWireless
            val route = PhoneUsbAttachPolicy.route(
                mode, granted = !wirelessConnected && usb.hasPermission(device), wirelessConnected = wirelessConnected,
                wiredRunning = app.connection.ownsConnectionSlot,
            )
            if (route == PhoneUsbAttachPolicy.Route.KEEP_WIRELESS) {
                DiagnosticLog.log(TAG, "无线已连接：忽略手机 USB 接入，不打开页面或切换到有线")
                return
            }
            if (route == PhoneUsbAttachPolicy.Route.IGNORE) return
            AppSettings(app).usbAttachAccepted = true
            when (route) {
                PhoneUsbAttachPolicy.Route.WAKE_WIRED -> {
                    app.connection.checkCableStart(wakeSession = true, allowStart = false) {}
                    // 保持原来的普通插线入口：等待有线时，显出已有首页/授权说明。网卡重新枚举只唤醒会话。
                    if (StartPolicy.newCablePhone(mode)) openMainIfNotWireless(app, device)
                }
                PhoneUsbAttachPolicy.Route.OPEN_MAIN -> openMainIfNotWireless(app, device)
                else -> Unit
            }
        } catch (e: RuntimeException) {
            DiagnosticLog.log(TAG, "处理手机 USB 接入失败：${e.javaClass.simpleName}")
        }
    }

    private fun currentPhone(usb: UsbManager, attach: Intent): UsbDevice? {
        @Suppress("DEPRECATION")
        val reported = attach.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        val connected = usb.deviceList
        if (reported != null) {
            // 导出别名可以收到外部 Intent；只认系统中真实在位、标识核对得上的设备。
            return connected[reported.deviceName]?.takeIf {
                it.vendorId == reported.vendorId && it.productId == reported.productId
            }
        }
        // 有些 4.x 车机的系统接入 Intent 没带设备。只在有唯一且已授权的手机时补认，不能任意挑。
        return connected.values.singleOrNull { device ->
            PhoneUsbAttachPolicy.isPhoneMode(UsbDescriber.phoneMode(device)) && usb.hasPermission(device)
        }
    }

    private fun openMainIfNotWireless(app: OpenHcApp, device: UsbDevice) {
        if (app.wireless.phoneOnWireless) return
        startActivity(
            Intent(this, MainActivity::class.java)
                .setAction(ACTION_PHONE_USB_GRANTED)
                .putExtra(UsbManager.EXTRA_DEVICE, device)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    internal companion object {
        const val ACTION_PHONE_USB_GRANTED = "io.github.gcbond.openhc.action.PHONE_USB_GRANTED"
        private const val TAG = "OpenHC-UsbAttach"
    }
}

/** 手机确实在位后，系统接入入口的决策；不会主动申请权限。 */
internal object PhoneUsbAttachPolicy {
    enum class Route { IGNORE, KEEP_WIRELESS, WAKE_WIRED, OPEN_MAIN }

    fun isPhoneMode(mode: PhoneUsbMode): Boolean = StartPolicy.newCablePhone(mode) || mode == PhoneUsbMode.NCM

    fun route(mode: PhoneUsbMode, granted: Boolean, wirelessConnected: Boolean, wiredRunning: Boolean): Route = when {
        !isPhoneMode(mode) -> Route.IGNORE
        wirelessConnected -> Route.KEEP_WIRELESS
        !granted -> Route.IGNORE
        wiredRunning -> Route.WAKE_WIRED
        mode == PhoneUsbMode.NCM -> Route.IGNORE
        else -> Route.OPEN_MAIN
    }
}
