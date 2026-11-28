package io.github.gcbond.openhc.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.ContextThemeWrapper
import io.github.gcbond.openhc.R

internal class MenuPalette private constructor(
    val background: Int,
    val card: Int,
    val text: Int,
    val body: Int,
    val muted: Int,
    val accent: Int,
    val tint: Int,
    val warn: Int,
    val warnBackground: Int,
    val warnBorder: Int,
    val switchOff: Int,
    val button: Int,
    val segmentBackground: Int,
    val divider: Int,
    val pinBox: Int,
    val navSelected: Int,
) {
    val on = 0xFF2563EB.toInt()
    val onText = 0xFFFFFFFF.toInt()

    companion object {
        val Dark = MenuPalette(
            background = 0xFF0D1117.toInt(), card = 0xFF161B22.toInt(), text = 0xFFF0F3F7.toInt(), body = 0xFFCBD3DF.toInt(),
            muted = 0xFFA6B1C0.toInt(), accent = 0xFF8BB6FF.toInt(), tint = 0x292563EB,
            warn = 0xFFFFC268.toInt(), warnBackground = 0x18FFC268, warnBorder = 0x44FFC268,
            switchOff = 0xFF5D6878.toInt(), button = 0xFF293241.toInt(), segmentBackground = 0xFF0D1117.toInt(),
            divider = 0xFF29313D.toInt(), pinBox = 0xFF262E3B.toInt(), navSelected = 0xFF1E2B40.toInt(),
        )
        val Light = MenuPalette(
            background = 0xFFF2F4F7.toInt(), card = 0xFFFFFFFF.toInt(), text = 0xFF0F172A.toInt(), body = 0xFF334155.toInt(),
            muted = 0xFF526075.toInt(), accent = 0xFF1D4ED8.toInt(), tint = 0x1A2563EB,
            warn = 0xFF8F5100.toInt(), warnBackground = 0xFFFFF3D8.toInt(), warnBorder = 0xFFD8AD56.toInt(),
            switchOff = 0xFF64748B.toInt(), button = 0xFFE5EAF2.toInt(), segmentBackground = 0xFFEEF2F7.toInt(),
            divider = 0xFFD8E0EA.toInt(), pinBox = 0xFFE5EAF2.toInt(), navSelected = 0xFFDBEAFE.toInt(),
        )
    }
}

/** 只给首页和设置子树换色，不改 Activity 或投屏窗口的主题，不重建 SurfaceView。 */
internal class MenuContext(val activity: Activity, light: Boolean) : ContextWrapper(activity) {
    var light: Boolean = light
        set(value) {
            if (field == value) return
            field = value
            platformContext = platformContextFor(value)
        }

    val palette: MenuPalette get() = if (light) MenuPalette.Light else MenuPalette.Dark

    /** 让原生输入框、弹窗也使用对应版本的系统控件样式。 */
    var platformContext: Context = platformContextFor(light)
        private set

    override fun getTheme(): Resources.Theme = platformContext.theme

    private fun platformContextFor(light: Boolean): Context =
        if (light) ContextThemeWrapper(activity, R.style.OpenHcLightMenuTheme) else activity
}

internal val Context.menuPalette: MenuPalette
    get() = (this as? MenuContext)?.palette ?: MenuPalette.Dark
