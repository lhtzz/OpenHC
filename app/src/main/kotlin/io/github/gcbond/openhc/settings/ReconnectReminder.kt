package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.annotation.StringRes
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.BluetoothAddressPolicy
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState

internal enum class ConnectionScope { BOTH, WIRED, WIRELESS }

internal enum class PendingSetting(@StringRes val title: Int, val scope: ConnectionScope = ConnectionScope.BOTH) {
    FPS(R.string.settings_fps),
    UI_SCALE(R.string.settings_ui_scale),
    CLARITY(R.string.settings_clarity),
    FULL_SCREEN(R.string.settings_full_screen),
    FRAME_PACING(R.string.settings_video_frame_pacing, ConnectionScope.WIRED),
    MEDIA_KEYS(R.string.settings_media_keys),
    AUDIO_ENABLED(R.string.settings_audio_enabled),
    AUDIO_DELAY(R.string.settings_audio_delay),
    NAVIGATION_STREAM(R.string.settings_audio_navigation_stream),
    MEDIA_STREAM(R.string.settings_audio_media_stream),
    WIRED_ADDRESS(R.string.settings_bt, ConnectionScope.WIRED),
    WIRELESS_ADDRESS(R.string.settings_bt, ConnectionScope.WIRELESS),
    WIRED_LWIP(R.string.settings_wired_lwip, ConnectionScope.WIRED),
    USB_BLUETOOTH(R.string.settings_usb_bluetooth, ConnectionScope.WIRELESS),
    CAR_HOTSPOT(R.string.settings_reconnect_hotspot, ConnectionScope.WIRELESS),
}

/** 只提醒还在使用进入设置页前配置的同一次会话。 */
internal object ReconnectReminder {
    data class Attempts(val wired: Int? = null, val wireless: Int? = null) {
        val active: Boolean get() = wired != null || wireless != null
    }

    fun attempts(wired: ConnectionUiState, wireless: WirelessUiState): Attempts = Attempts(
        wired.attempt.takeIf {
            wired.active && wired.phase != Phase.IDLE && wired.phase != Phase.STOPPING && wired.phase != Phase.REPLUG_REQUIRED
        },
        wireless.attempt.takeIf {
            wireless.active && wireless.usingCarHotspot != null &&
                wireless.phase != WirelessPhase.IDLE && wireless.phase != WirelessPhase.STOPPING
        },
    )

    fun changed(
        before: Map<PendingSetting, Any?>,
        after: Map<PendingSetting, Any?>,
        entered: Attempts,
        current: Attempts,
    ): List<PendingSetting> {
        val wired = current.wired != null && current.wired == entered.wired
        val wireless = current.wireless != null && current.wireless == entered.wireless
        return PendingSetting.entries.filter { setting ->
            before[setting] != after[setting] && when (setting.scope) {
                ConnectionScope.BOTH -> wired || wireless
                ConnectionScope.WIRED -> wired
                ConnectionScope.WIRELESS -> wireless
            }
        }
    }

    /** 只在设置页停留期间保存在内存，弹框不显示设置值。 */
    fun read(context: Context, app: AppSettings): Map<PendingSetting, Any?> {
        val wireless = WirelessPreferences(context)
        val audio = AudioPreferences(context)
        val hotspot = wireless.carHotspotSettings()
        return mapOf(
            PendingSetting.FPS to app.fps,
            PendingSetting.UI_SCALE to app.uiScalePercent,
            PendingSetting.CLARITY to ClarityPreferences(context).clarity,
            PendingSetting.FULL_SCREEN to app.fullScreen,
            PendingSetting.FRAME_PACING to VideoPreferences(context).framePacing,
            PendingSetting.MEDIA_KEYS to MediaKeyPreferences(context).enabled,
            PendingSetting.AUDIO_ENABLED to audio.enabled,
            PendingSetting.AUDIO_DELAY to audio.delayMillis,
            PendingSetting.NAVIGATION_STREAM to audio.navigationStream,
            PendingSetting.MEDIA_STREAM to audio.mediaStream,
            PendingSetting.WIRED_ADDRESS to app.wiredBluetoothChoice(null).address,
            PendingSetting.WIRELESS_ADDRESS to BluetoothAddressPolicy.normalize(app.manualBluetoothAddress)
                .takeUnless { wireless.usbBluetooth },
            PendingSetting.WIRED_LWIP to app.wiredLwipEnabled,
            PendingSetting.USB_BLUETOOTH to wireless.usbBluetooth,
            PendingSetting.CAR_HOTSPOT to listOf(wireless.carHotspot, hotspot?.networkName, hotspot?.passphrase, hotspot?.band),
        )
    }
}
