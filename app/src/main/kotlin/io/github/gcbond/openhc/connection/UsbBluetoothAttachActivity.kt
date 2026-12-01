package io.github.gcbond.openhc.connection

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.UsbBootDiscoveryPolicy

/** 独立于有线插线就连；开关只控制系统是否可把这款棒交给本应用。 */
internal object UsbBluetoothDefaultApp {
    /** 两个独立的系统入口，不将旧 A729 开关自动扩展到其它型号。ID 与各自的 XML 过滤器一致。 */
    enum class Target(private val vendor: Int, private val product: Int, val activity: Class<out Activity>) {
        A729(0x0bda, 0xa729, UsbBluetoothAttachActivity::class.java),
        CM591(0x10d7, 0xb012, Cm591UsbBluetoothAttachActivity::class.java);

        fun matches(vendorId: Int, productId: Int): Boolean = vendorId == vendor && productId == product
        fun matches(device: UsbDevice): Boolean = matches(device.vendorId, device.productId)
    }

    private fun component(context: Context, target: Target) = ComponentName(context, target.activity)

    fun isEnabled(context: Context, target: Target): Boolean = try {
        context.packageManager.getComponentEnabledSetting(component(context, target)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    } catch (_: RuntimeException) {
        false
    }

    fun setEnabled(context: Context, target: Target, enabled: Boolean): Boolean = try {
        context.packageManager.setComponentEnabledSetting(
            component(context, target),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.DONT_KILL_APP,
        )
        true
    } catch (_: RuntimeException) {
        false
    }
}

/** 系统若已在接入时授予权限，后续手动开始无线连接会用 UsbManager.hasPermission 复查。 */
open class UsbBluetoothAttachActivity : Activity() {
    protected open fun matches(device: UsbDevice): Boolean = UsbBluetoothDefaultApp.Target.A729.matches(device)

    /** USB 已存在且由系统授予权限之后的提示，不在这个入口请求权限或打开设备。 */
    protected open fun onExistingGrant() = Unit

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            logAttachedGrant()
        } catch (_: RuntimeException) {
            // 忽略不完整的 Intent 或 OEM USB 服务异常；绝不在此申请权限或打开设备。
        } finally {
            finish()
        }
    }

    private fun logAttachedGrant() {
        val attach = intent ?: return
        if (attach.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        if (attach.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        @Suppress("DEPRECATION")
        val reported = attach.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
        if (!matches(reported)) return
        val usb = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        // 不能只信导出 Activity 的 Intent，必须是实际在车机上且已经由系统授权的设备。
        val current = usb.deviceList[reported.deviceName] ?: return
        if (matches(current) && usb.hasPermission(current)) {
            DiagnosticLog.log("OpenHC-UsbBluetooth", "蓝牙棒接入时车机已授予 USB 权限（系统打开入口）")
            onExistingGrant()
        }
    }
}

class Cm591UsbBluetoothAttachActivity : UsbBluetoothAttachActivity() {
    override fun matches(device: UsbDevice): Boolean = UsbBluetoothDefaultApp.Target.CM591.matches(device)

    override fun onExistingGrant() {
        // 外部 Activity Intent 不是权限来源。前面已按真实枚举、精确型号和 UsbManager.hasPermission 核验；
        // 控制器还要按显式开关、开机窗口和配对记录去重并再次确认授权。
        val app = application as? OpenHcApp ?: return
        val wanted = BootStart.usbDiscoveryWanted(app)
        DiagnosticLog.log("OpenHC-UsbBluetooth", "CM591 默认 USB 授权入口：发现配置=$wanted")
        if (wanted) {
            app.wireless.onUsbDiscoveryTrigger(UsbBootDiscoveryPolicy.Trigger.USB_DEFAULT_GRANT)
        }
    }
}
