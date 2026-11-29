package io.github.gcbond.openhc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.BluetoothSource
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.connection.Step
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.settings.diagnosticStack
import io.github.gcbond.openhc.wireless.AutoHold
import io.github.gcbond.openhc.wireless.WirelessNotice
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState

/** 首页上和有线连接有关的操作。 */
internal class HomeActions(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onRetryNow: () -> Unit,
    val onGrantVpn: () -> Unit,
    val onResetTrustStore: () -> Unit,
    val phonePlugged: () -> Boolean,
)

internal class WirelessActions(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onShowProjection: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenAppSettings: () -> Unit,
    val onEnableBluetooth: () -> Unit,
    val onResetTrustStore: () -> Unit,
)

/**
 * 一张卡片展示当前连接。空闲时给出两种连法；进行中只画对应的状态和操作。
 * 矮屏可滚动，宽屏的说明/二维码横排。协议、权限和插线优先级仍由原控制器负责。
 */
internal class HomeView(private val menu: MenuContext) : ScrollView(menu) {
    private val root = context.column()
    private val prefs = WirelessPreferences(context)
    private val palette get() = menu.palette
    private var draw: ((MenuLayout) -> Unit)? = null
    private var lastLayout: MenuLayout? = null
    private var shownCard: HomeCard? = null
    private val qrCache = QrRenderCache<Bitmap>(
        build = { payload, size -> QrCodes.bitmap(payload, size) },
        onFailure = { error -> DiagnosticLog.log("OpenHC-QR", "生成配对二维码失败（仅记录堆栈）：\n${diagnosticStack(error)}") },
    )

    private data class Action(val label: Int, val primary: Boolean = false, val enabled: Boolean = true, val run: () -> Unit)

    init {
        isFillViewport = true
        addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun render(
        wired: ConnectionUiState,
        wireless: WirelessUiState,
        identity: IdentityLoader.Result,
        actions: HomeActions,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        onOpenSettings: () -> Unit,
        onThemeChanged: (Boolean) -> Unit,
    ) {
        draw = { layout ->
            renderPage(layout, wired, wireless, identity, actions, wirelessActions, onShowProjection, onOpenSettings, onThemeChanged)
        }
        drawPage(menuLayout())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) post {
            val layout = menuLayout()
            if (width > 0 && height > 0 && layout != lastLayout) drawPage(layout)
        }
    }

    private fun drawPage(layout: MenuLayout) {
        lastLayout = layout
        draw?.invoke(layout)
    }

    private fun renderPage(
        layout: MenuLayout,
        wired: ConnectionUiState,
        wireless: WirelessUiState,
        identity: IdentityLoader.Result,
        actions: HomeActions,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        onOpenSettings: () -> Unit,
        onThemeChanged: (Boolean) -> Unit,
    ) {
        val loaded = identity is IdentityLoader.Result.Loaded
        val wiredOnly = prefs.wiredOnly
        val card = HomeCardPolicy.select(wired.phase, wireless.phase, wireless.qrCode != null, prefs.usbBluetooth)
        if (card != shownCard) scrollTo(0, 0)
        shownCard = card
        if (card != HomeCard.SCAN) qrCache.clear()

        setBackgroundColor(palette.background)
        val side = context.dp(layout.side)
        root.setPadding(side, context.dp(if (layout.compact) 8f else 16f), side, context.dp(10f))
        root.removeAllViews()
        root.addBlock(topBar(layout, onOpenSettings, onThemeChanged))
        identityNotice(identity)?.let { root.addBlock(it, top = layout.gap) }
        val content = when (card) {
            HomeCard.IDLE -> idleContent(wired, wireless, loaded, wiredOnly, actions, wirelessActions, layout)
            HomeCard.WIRED -> wiredContent(wired, wireless, loaded, actions, wirelessActions, onShowProjection, layout)
            HomeCard.WIRELESS -> wirelessContent(wireless, wirelessActions, layout)
            HomeCard.SCAN -> scanContent(wireless, checkNotNull(wireless.qrCode), wirelessActions, layout)
        }
        root.addBlock(cardBox(context, content, layout.cardPadding), top = layout.gap, weight = 1f)
        root.addBlock(footer(layout), top = if (layout.compact) 8f else 12f)
    }

    private fun topBar(layout: MenuLayout, onOpenSettings: () -> Unit, onThemeChanged: (Boolean) -> Unit): View {
        val start = topBarButton(context, context.getString(R.string.action_settings), MenuGlyph.GEAR, onOpenSettings)
        val end = context.row().apply {
            if (layout.contentWidth >= 360f) {
                addView(glyphTile(MenuGlyph.PICTURE, 30f, 18f), LinearLayout.LayoutParams(context.dp(30f), context.dp(30f)).apply {
                    rightMargin = context.dp(8f)
                })
            }
            addView(pageTitle(context, context.getString(R.string.app_name), layout.compact).apply {
                maxWidth = context.dp(minOf(228f, layout.contentWidth * .30f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        return menuTopBar(menu, layout, start, end, onThemeChanged)
    }

    private fun identityNotice(identity: IdentityLoader.Result): View? = when (identity) {
        IdentityLoader.Result.Missing -> banner(context.getString(R.string.home_identity_missing), context.getString(R.string.home_identity_title))
        is IdentityLoader.Result.Invalid -> banner(
            context.getString(R.string.home_identity_invalid, identity.reason), context.getString(R.string.home_identity_title),
        )
        is IdentityLoader.Result.Loaded -> null
    }

    private fun banner(text: String, title: String? = null): View = context.column().apply {
        background = context.roundedBackground(palette.warnBackground, 12f, palette.warnBorder)
        setPadding(context.dp(12f), context.dp(9f), context.dp(12f), context.dp(9f))
        title?.let { addBlock(context.textView(it, sizeSp = 15f, color = palette.warn, bold = true), bottom = 4f) }
        addBlock(context.textView(text, sizeSp = 13f, color = palette.body))
    }

    private fun idleContent(
        wired: ConnectionUiState,
        wireless: WirelessUiState,
        identityLoaded: Boolean,
        wiredOnly: Boolean,
        actions: HomeActions,
        wirelessActions: WirelessActions,
        layout: MenuLayout,
    ): View = context.column().apply {
        addBlock(heading(context.getString(R.string.home_connect_title), layout), bottom = layout.gap)
        addBlock(connectionWays(wiredOnly, layout))
        // 单卡片沿用手动有线入口：有些旧车机没把插线事件送给界面，仍可以先点按钮再插线。
        val phonePlugged = actions.phonePlugged()
        val cablePrimary = wiredOnly || phonePlugged
        val cable = when (wired.notice) {
            Notice.VpnConsentRequired -> Action(R.string.action_grant_vpn, cablePrimary, run = actions.onGrantVpn)
            is Notice.TrustStoreCorrupt -> Action(R.string.action_reset_trust, cablePrimary, run = actions.onResetTrustStore)
            else -> Action(
                if (phonePlugged) R.string.home_connect_plugged else R.string.home_connect_wired,
                cablePrimary, identityLoaded, actions.onStart,
            )
        }
        val wirelessActionsList = if (wiredOnly) emptyList() else wirelessIdleActions(wireless, identityLoaded, wirelessActions, !cablePrimary)
        val buttons = if (cablePrimary) listOf(cable) + wirelessActionsList else wirelessActionsList + cable
        addBlock(actionBar(buttons, layout.cardWidth), top = layout.gap)

        wired.notice?.takeUnless { it is Notice.IdentityMissing || it is Notice.IdentityInvalid }?.let {
            addBlock(banner(noticeText(context, it)), top = 8f)
        }
        if (!wiredOnly) {
            addBlock(body(networkLine(wireless), center = true, small = true), top = 8f)
            wireless.notice?.takeUnless { it is WirelessNotice.IdentityMissing || it is WirelessNotice.IdentityInvalid }?.let {
                addBlock(banner(wirelessNoticeText(context, it)), top = 8f)
            }
            wireless.autoHold?.takeUnless { it == AutoHold.IDENTITY_MISSING }?.let { hold ->
                wirelessAutoHoldText(context, hold)?.let { addBlock(body(it, center = true, small = true), top = 8f) }
            }
        }
    }

    private fun connectionWays(wiredOnly: Boolean, layout: MenuLayout): View {
        val cable = wayTile(MenuGlyph.CABLE, R.string.home_wired_title, R.string.home_way_cable, layout)
        if (wiredOnly) return cable
        val wifi = wayTile(MenuGlyph.WIFI, R.string.home_way_scan_title, R.string.home_way_scan, layout)
        return if (layout.homeColumns) context.row().apply {
            gravity = Gravity.TOP
            addView(wifi, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(cable, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = context.dp(layout.gap)
            })
        } else context.column().apply {
            addBlock(wifi)
            addBlock(cable, top = 8f)
        }
    }

    private fun wayTile(glyph: MenuGlyph, title: Int, description: Int, layout: MenuLayout): View = context.column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        background = context.roundedBackground(palette.segmentBackground, 16f)
        val inset = context.dp(if (layout.compact || !layout.homeColumns) 10f else 16f)
        setPadding(inset, inset, inset, inset)
        val size = if (layout.compact) 38f else 46f
        addView(glyphTile(glyph, size, 23f), LinearLayout.LayoutParams(context.dp(size), context.dp(size)))
        addBlock(context.textView(context.getString(title), sizeSp = 16f, bold = true).apply { gravity = Gravity.CENTER }, top = 6f)
        addBlock(body(context.getString(description), center = true, small = true), top = 4f)
    }

    private fun glyphTile(glyph: MenuGlyph, size: Float, glyphSize: Float): View = context.row().apply {
        gravity = Gravity.CENTER
        minimumWidth = context.dp(size)
        minimumHeight = context.dp(size)
        background = context.roundedBackground(palette.tint, if (size <= 30f) 9f else 13f)
        addView(GlyphView(context, glyph, palette.accent), LinearLayout.LayoutParams(context.dp(glyphSize), context.dp(glyphSize)))
    }

    private fun wiredContent(
        state: ConnectionUiState,
        wireless: WirelessUiState,
        identityLoaded: Boolean,
        actions: HomeActions,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        layout: MenuLayout,
    ): View = context.column().apply {
        val warn = state.phase == Phase.USB_DEBUGGING_ON || state.phase == Phase.REPLUG_REQUIRED || state.step == Step.PHONE_SWITCH_SLOW
        addBlock(statusHead(MenuGlyph.CABLE, R.string.home_wired_title, phaseTitle(context, state.phase), layout, warn))
        addBlock(body(phaseHint(context, state), center = true, warn = warn), top = 8f)
        if (state.phase == Phase.PAIRING) state.pinCode?.let { addBlock(pin(it, layout.cardWidth, layout), top = layout.gap) }
        state.notice?.let { addBlock(banner(noticeText(context, it)), top = 8f) }
        val offerUsb = identityLoaded && HomeCardPolicy.offerUsbScanWhileWaiting(state.phase, prefs.wiredOnly, prefs.usbBluetooth, actions.phonePlugged)
        if (offerUsb) wireless.notice?.let { addBlock(banner(wirelessNoticeText(context, it)), top = 8f) }
        val buttons = buildList {
            if (state.phase == Phase.PROJECTING) add(Action(R.string.action_show_projection, primary = true, run = onShowProjection))
            if (state.phase == Phase.REPLUG_REQUIRED) add(Action(R.string.action_retry_now, primary = true, run = actions.onRetryNow))
            if (offerUsb) add(Action(R.string.wireless_action_start, primary = true, run = wirelessActions.onStart))
            add(Action(R.string.action_stop, enabled = state.phase != Phase.STOPPING, run = actions.onStop))
        }
        addBlock(actionBar(buttons, layout.cardWidth), top = layout.gap)
    }

    private fun wirelessContent(state: WirelessUiState, actions: WirelessActions, layout: MenuLayout): View = context.column().apply {
        addBlock(statusHead(MenuGlyph.WIFI, R.string.home_wireless_title, wirelessPhaseTitle(context, state), layout))
        addBlock(body(wirelessHint(context, state), center = true), top = 8f)
        state.pinCode?.let { addBlock(pin(it, layout.cardWidth, layout), top = 12f) }
        wirelessDetails(state, showAddress = false)
        val buttons = buildList {
            if (state.phase == WirelessPhase.PROJECTING) add(Action(R.string.action_show_projection, primary = true, run = actions.onShowProjection))
            add(Action(R.string.action_stop, enabled = state.phase != WirelessPhase.STOPPING, run = actions.onStop))
        }
        addBlock(actionBar(buttons, layout.cardWidth), top = layout.gap)
    }

    private fun scanContent(state: WirelessUiState, qr: String, actions: WirelessActions, layout: MenuLayout): View {
        val qrDp = layout.qrSize()
        val qrPx = context.dp(qrDp).coerceAtLeast(1)
        val bitmap = qrCache.image(qr, qrPx) ?: return context.column().apply {
            addBlock(heading(context.getString(R.string.home_qr_failed_title), layout, warn = true))
            addBlock(banner(context.getString(R.string.home_qr_failed_hint)), top = 12f)
            addBlock(actionBar(listOf(Action(R.string.action_stop, run = actions.onStop)), layout.cardWidth), top = layout.gap)
        }
        val code = context.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ImageView(context).apply {
                setImageBitmap(bitmap)
                setBackgroundColor(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = context.getString(R.string.home_qr_description)
                // 老车机屏幕小，不做平滑，模块边缘保持锐利。
                (drawable as? BitmapDrawable)?.paint?.isFilterBitmap = false
            }, LinearLayout.LayoutParams(qrPx, qrPx))
            state.pinCode?.let { addBlock(pin(it, qrDp, layout), top = 8f) }
        }
        val details = context.column().apply {
            if (layout.homeColumns) addBlock(heading(wirelessPhaseTitle(context, state), layout, center = false), bottom = 8f)
            addBlock(body(wirelessHint(context, state), center = !layout.homeColumns))
            wirelessDetails(state, showAddress = true)
            addBlock(actionBar(listOf(Action(R.string.action_stop, run = actions.onStop)), layout.cardWidth), top = layout.gap)
        }
        return if (layout.homeColumns) context.row().apply {
            addView(code, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(details, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = context.dp(layout.gap)
            })
        } else context.column().apply {
            addBlock(heading(wirelessPhaseTitle(context, state), layout), bottom = layout.gap)
            addBlock(code)
            addBlock(details, top = layout.gap)
        }
    }

    private fun LinearLayout.wirelessDetails(state: WirelessUiState, showAddress: Boolean) {
        addBlock(body(networkLine(state), small = true), top = 6f)
        state.beacon?.let { wirelessBeaconText(context, it) }?.let { addBlock(body(it, small = true), top = 4f) }
        if (state.addressMismatch) addBlock(banner(context.getString(R.string.wireless_warning_manual_address)), top = 6f)
        if (showAddress) state.bluetoothAddress?.let { address ->
            val source = when (state.bluetoothSource) {
                BluetoothSource.MANUAL -> R.string.wireless_address_used_manual
                BluetoothSource.USB_ADAPTER -> R.string.wireless_address_used_usb
                else -> R.string.wireless_address_used_system
            }
            addBlock(body(context.getString(source, address), small = true), top = 4f)
            if (state.bluetoothSource != BluetoothSource.USB_ADAPTER) {
                addBlock(body(context.getString(R.string.wireless_address_check_hint), small = true), top = 4f)
            }
        }
        state.notice?.let { addBlock(banner(wirelessNoticeText(context, it)), top = 6f) }
    }

    private fun wirelessIdleActions(state: WirelessUiState, loaded: Boolean, actions: WirelessActions, primary: Boolean): List<Action> {
        val start = Action(R.string.home_connect_scan, primary, loaded, actions.onStart)
        return when (val notice = state.notice) {
            is WirelessNotice.PermissionsDenied -> if (notice.permanently) {
                listOf(Action(R.string.wireless_action_app_settings, primary, run = actions.onOpenAppSettings), start.copy(primary = false))
            } else listOf(Action(R.string.wireless_action_grant, primary, run = actions.onStart))
            WirelessNotice.BluetoothOff -> listOf(
                Action(R.string.wireless_action_enable_bt, primary, run = actions.onEnableBluetooth), start.copy(primary = false),
            )
            WirelessNotice.BluetoothAddressMissing -> listOf(Action(R.string.wireless_action_fill_bt, primary, run = actions.onOpenSettings))
            WirelessNotice.WiredOnly -> listOf(Action(R.string.wireless_action_open_settings, primary, run = actions.onOpenSettings))
            is WirelessNotice.TrustStoreCorrupt -> listOf(Action(R.string.action_reset_trust, primary, run = actions.onResetTrustStore))
            else -> listOf(start)
        }
    }

    private fun actionBar(actions: List<Action>, widthDp: Float): View = context.column().apply {
        val stack = actions.size > 1 && widthDp < 168f * actions.size
        orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        actions.forEachIndexed { index, action ->
            val button = pillButton(context, context.getString(action.label), action.primary, action.enabled, action.run).apply {
                minimumWidth = context.dp(if (actions.size == 1) 132f else 0f)
            }
            val params = when {
                stack -> LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                actions.size == 1 -> LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                else -> LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            if (index > 0) {
                if (stack) params.topMargin = context.dp(8f) else params.leftMargin = context.dp(10f)
            }
            addView(button, params)
        }
    }

    private fun statusHead(glyph: MenuGlyph, mode: Int, title: String, layout: MenuLayout, warn: Boolean = false): View = context.column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        val size = if (layout.compact) 44f else 54f
        addView(glyphTile(glyph, size, 27f), LinearLayout.LayoutParams(context.dp(size), context.dp(size)))
        addBlock(body(context.getString(mode), center = true, small = true), top = 6f)
        addBlock(heading(title, layout, warn = warn), top = 4f)
    }

    private fun heading(text: String, layout: MenuLayout, center: Boolean = true, warn: Boolean = false): TextView =
        context.textView(text, sizeSp = if (layout.compact) 22f else 26f, color = if (warn) palette.warn else palette.text, bold = true).apply {
            if (center) gravity = Gravity.CENTER
        }

    private fun body(text: String, center: Boolean = false, small: Boolean = false, warn: Boolean = false): TextView =
        context.textView(text, sizeSp = if (small) 13f else 15f, color = if (warn) palette.warn else if (small) palette.muted else palette.body).apply {
            if (center) gravity = Gravity.CENTER
            setLineSpacing(context.dp(2f).toFloat(), 1f)
        }

    private fun pin(value: String, widthDp: Float, layout: MenuLayout): View {
        val (box, gap) = QrPinLayout.pinRow(widthDp, value.length, if (layout.compact) 42f else 52f)
        return pinBoxes(context, value, box, gap).apply { contentDescription = context.getString(R.string.home_pin_description, value) }
    }

    private fun networkLine(state: WirelessUiState): String = context.getString(
        if (state.usingCarHotspot ?: prefs.carHotspot) R.string.wireless_network_car_hotspot_line
        else R.string.wireless_network_line,
    )

    private fun footer(layout: MenuLayout): View {
        val mode = if (prefs.wiredOnly) context.getString(R.string.home_mode_wired_only) else buildList {
            add(context.getString(R.string.home_mode_both))
            if (prefs.usbBluetooth) add(context.getString(R.string.settings_usb_bluetooth))
            if (prefs.systemBluetoothAutoConnect) add(context.getString(R.string.home_mode_connect_on_bt))
        }.joinToString(" · ")
        val left = context.textView(context.getString(R.string.home_mode, mode), sizeSp = 12f, color = palette.muted)
        val right = context.textView(context.getString(R.string.home_version, BuildConfig.VERSION_NAME), sizeSp = 12f, color = palette.muted)
        return if (layout.contentWidth >= 480f) context.row().apply {
            addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(right, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = context.dp(12f)
            })
        } else context.column().apply {
            addBlock(left)
            addBlock(right, top = 4f)
        }
    }
}
