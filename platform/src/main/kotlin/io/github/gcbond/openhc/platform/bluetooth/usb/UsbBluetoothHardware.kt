package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.platform.usb.HuaweiPhone
import io.github.gcbond.openhc.platform.usb.UsbDeviceDescription
import io.github.gcbond.openhc.platform.usb.UsbEndpointDescription
import io.github.gcbond.openhc.platform.usb.UsbInterfaceDescription

/** 无需 USB 授权即可预筛选描述符；是否具备经典蓝牙能力要在打开后读 HCI 特性。 */
internal object UsbBluetoothHardware {
    data class Pipes(
        val control: UsbInterfaceDescription,
        val eventIn: UsbEndpointDescription,
        val aclIn: UsbEndpointDescription,
        val aclOut: UsbEndpointDescription,
    )

    data class Profile(val knownCm591: Boolean, val pipes: List<Pipes>)

    fun isCm591(vendorId: Int, productId: Int) = vendorId == 0x10d7 && productId == 0xb012

    fun classify(device: UsbDeviceDescription): Profile? {
        if (HuaweiPhone.isHuaweiVendor(device.vendorId)) return null
        val knownCm591 = isCm591(device.vendorId, device.productId)
        if (knownCm591) {
            // 保留 CM591 的兼容路径：优先标准接口，允许厂商类，只要求找到原来的三个端点。
            val pipes = device.interfaces.sortedByDescending { it.isStandardHci }.mapNotNull { it.hciPipes(strict = false) }
            return if (pipes.isEmpty()) null else Profile(true, pipes)
        }

        val deviceIsBluetooth = standardHci(device.deviceClass, device.deviceSubclass, device.deviceProtocol)
        val pipes = device.interfaces.asSequence()
            // 通用模式只走默认的传统 HCI 主接口（0），不猜厂商复合接口或主动切备用设置。
            .filter { it.id == 0 && it.alternateSetting == 0 && (it.isStandardHci || deviceIsBluetooth && it.isUnclassified) }
            .mapNotNull { it.hciPipes(strict = true) }
            .singleOrNull() ?: return null
        return Profile(false, listOf(pipes))
    }

    /** 已支持的棒优先；同一优先级有多只时不替用户选。 */
    fun <T> preferred(candidates: List<T>, profile: (T) -> Profile): List<T> =
        candidates.filter { profile(it).knownCm591 }.ifEmpty { candidates }

    private val UsbInterfaceDescription.isStandardHci: Boolean
        get() = standardHci(interfaceClass, interfaceSubclass, interfaceProtocol)

    private val UsbInterfaceDescription.isUnclassified: Boolean
        get() = interfaceClass == 0 && interfaceSubclass == 0 && interfaceProtocol == 0

    private fun standardHci(usbClass: Int, subclass: Int, protocol: Int): Boolean =
        usbClass == HciProtocol.USB_CLASS_WIRELESS_CONTROLLER &&
            subclass == HciProtocol.USB_SUBCLASS_RF && protocol == HciProtocol.USB_PROTOCOL_BLUETOOTH

    private fun UsbInterfaceDescription.hciPipes(strict: Boolean): Pipes? {
        if (strict && (endpoints.size != 3 || endpoints.map { it.address }.distinct().size != 3 ||
                endpoints.any { it.address !in 1..0x8f || it.address and 0x70 != 0 || it.address and 0x0f == 0 })
        ) return null
        fun endpoint(type: Int, input: Boolean): UsbEndpointDescription? = endpoints.firstOrNull {
            it.type == type && it.isIn == input && it.maxPacketSize in 1..1024
        }
        return Pipes(
            this,
            endpoint(UsbEndpointDescription.TYPE_INTERRUPT, true) ?: return null,
            endpoint(UsbEndpointDescription.TYPE_BULK, true) ?: return null,
            endpoint(UsbEndpointDescription.TYPE_BULK, false) ?: return null,
        )
    }
}
