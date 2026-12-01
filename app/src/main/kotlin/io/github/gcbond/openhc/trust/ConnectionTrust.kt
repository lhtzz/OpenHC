package io.github.gcbond.openhc.trust

import android.content.Context
import io.github.gcbond.openhc.compat.Compat
import java.io.File

/** 同一个车机 ID 继续用它原来的长期密钥和配对记录；不搬运、修改或合并不同身份的记录。 */
internal object ConnectionTrust {
    fun directory(context: Context, usbBluetooth: Boolean): File = Compat.noBackupDir(context, storeName(usbBluetooth))

    internal fun storeName(usbBluetooth: Boolean): String = if (usbBluetooth) "trust-usb-bluetooth" else "trust"
}
