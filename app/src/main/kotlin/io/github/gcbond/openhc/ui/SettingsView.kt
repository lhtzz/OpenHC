package io.github.gcbond.openhc.ui

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.BluetoothAddressCandidate
import io.github.gcbond.openhc.connection.BluetoothAddressPolicy
import io.github.gcbond.openhc.connection.BluetoothSource
import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.ScreenSpec
import io.github.gcbond.openhc.connection.UsbAutoConnect
import io.github.gcbond.openhc.connection.UsbBluetoothDefaultApp
import io.github.gcbond.openhc.connection.VideoClarity
import io.github.gcbond.openhc.platform.media.AudioPreview
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import io.github.gcbond.openhc.platform.media.AudioUsage
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.wifi.CarHotspot
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.CrashDiagnosticLog
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.settings.LogClearResult
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.PcmPhoneRecord
import io.github.gcbond.openhc.settings.WirelessNetworkPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.settings.clearDiagnosticLogs
import io.github.gcbond.openhc.startup.BootOutcome
import io.github.gcbond.openhc.startup.BootRecord
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.startup.UsbBootDiscoveryPolicy
import io.github.gcbond.openhc.wireless.LePairingFailure
import io.github.gcbond.openhc.wireless.LePairingRules
import io.github.gcbond.openhc.wireless.LePairingSession
import io.github.gcbond.openhc.wireless.LePairingStage
import io.github.gcbond.openhc.wireless.LePairingStatus
import io.github.gcbond.openhc.wireless.WirelessNetworkPlan
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** 宽屏左侧固定分类目录、右侧滚动选中内容；窄屏滚动全部分组。所有设置沿用原保存与连接逻辑。 */
internal class SettingsView(private val menu: MenuContext) : LinearLayout(menu) {
    private val palette get() = menu.palette

    private enum class Category(val title: Int, val glyph: MenuGlyph) {
        PICTURE(R.string.settings_group_picture, MenuGlyph.PICTURE),
        CONNECTION(R.string.settings_group_connection, MenuGlyph.WIFI),
        STARTUP(R.string.settings_boot_title, MenuGlyph.POWER),
        AUDIO(R.string.settings_audio, MenuGlyph.AUDIO),
        KEYS(R.string.settings_media_keys, MenuGlyph.KEYS),
        DIAGNOSTICS(R.string.settings_group_diagnostic, MenuGlyph.DOCUMENT),
    }

    private class Inputs(
        val settings: AppSettings,
        val systemBluetoothAddress: String?,
        val onReadCandidates: () -> List<BluetoothAddressCandidate>,
        val onBack: () -> Unit,
        val onThemeChanged: (Boolean) -> Unit,
    )

    private var inputs: Inputs? = null
    private var selected = Category.PICTURE
    private var lastLayout: MenuLayout? = null
    private var mountedCategory: Category? = null
    private var contentScroll: ScrollView? = null
    private var directoryScroll: ScrollView? = null
    // null 键记录窄屏整页；宽屏每一类记自己的滚动位置。等新内容布局完才还原。
    private val positions = mutableMapOf<Category?, Int>()
    private var directoryPosition = 0
    private var restoreScroll = false
    private var pendingLePairing = false
    private enum class DraftField { HOTSPOT_NAME, HOTSPOT_PASSWORD, BLUETOOTH_ADDRESS }
    private val editors = mutableMapOf<DraftField, EditText>()
    private class Draft(val text: String, val selectionStart: Int, val selectionEnd: Int, val focused: Boolean)

    init {
        orientation = VERTICAL
    }

    fun render(
        settings: AppSettings,
        systemBluetoothAddress: String?,
        onReadCandidates: () -> List<BluetoothAddressCandidate>,
        onBack: () -> Unit,
        onThemeChanged: (Boolean) -> Unit,
        refresh: Boolean = false,
    ) {
        val previous = inputs
        inputs = Inputs(settings, systemBluetoothAddress, onReadCandidates, onBack, onThemeChanged)
        // 当前页仍在显示时，后台连接状态变化不应打断编辑或把列表滚回顶部。
        if (refresh || parent == null || previous == null || previous.settings !== settings ||
            previous.systemBluetoothAddress != systemBluetoothAddress
        ) rebuild()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 软键盘通常只改变高度，不应因此重建正在填写的控件。
        if (w > 0 && h > 0 && (w != oldw || oldh == 0)) post {
            val actual = menuLayout()
            val previous = lastLayout
            if (previous == null || actual.side != previous.side || actual.settingsRail != previous.settingsRail ||
                actual.themePlacement != previous.themePlacement ||
                actual.compact != previous.compact
            ) rebuild()
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (restoreScroll) {
            restoreScroll = false
            directoryScroll?.scrollTo(0, directoryPosition)
            contentScroll?.scrollTo(0, positions[mountedCategory] ?: 0)
        }
    }

    /** 浅色要重建原生输入框，但不丢用户还没点保存的热点或蓝牙输入。数据只在此次切换中临时保留。 */
    fun refreshAppearance() {
        val drafts = editors.mapValues { (_, view) -> Draft(view.text.toString(), view.selectionStart, view.selectionEnd, view.hasFocus()) }
        rebuild()
        for ((field, draft) in drafts) {
            val editor = editors[field] ?: continue
            if (editor.text.toString() != draft.text) editor.setText(draft.text)
            if (draft.focused) editor.requestFocus()
            if (draft.selectionStart >= 0 && draft.selectionEnd >= 0) {
                editor.setSelection(draft.selectionStart.coerceAtMost(editor.length()), draft.selectionEnd.coerceAtMost(editor.length()))
            }
        }
    }

    private fun editField(field: DraftField): EditText = EditText(menu.platformContext).also { editors[field] = it }

    private fun rebuild() {
        val input = inputs ?: return
        val layout = menuLayout()
        lastLayout = layout
        if (!restoreScroll) {
            contentScroll?.let { positions[mountedCategory] = it.scrollY }
            directoryScroll?.let { directoryPosition = it.scrollY }
        }
        mountedCategory = selected.takeIf { layout.settingsRail }
        val side = context.dp(layout.side)
        setBackgroundColor(palette.background)
        setPadding(side, context.dp(if (layout.compact) 8f else 16f), side, 0)
        removeAllViews()
        editors.clear()
        addBlock(topBar(layout, input.onThemeChanged))
        if (!layout.settingsRail) addBlock(applyHint(), top = 8f)

        val categories = mountedCategory?.let { listOf(it) } ?: Category.entries
        val content = context.column().apply {
            for ((index, category) in categories.withIndex()) {
                addBlock(categoryCard(category, input, layout.compact), top = if (index == 0) 0f else layout.gap)
            }
            addBlock(footer(layout.compact), top = layout.gap, bottom = 14f)
        }
        val details = panel(content).also { contentScroll = it }
        val body = if (layout.settingsRail) {
            val menu = context.column().apply {
                for (category in Category.entries) addBlock(navItem(category), bottom = 4f)
            }
            val rail = panel(menu).also { directoryScroll = it }
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(rail, LayoutParams(context.dp(layout.railWidth), ViewGroup.LayoutParams.MATCH_PARENT))
                addView(details, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = context.dp(layout.gap) })
            }
        } else {
            directoryScroll = null
            details
        }
        addView(body, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(layout.gap) })
        restoreScroll = true
    }

    private fun panel(content: View): ScrollView = ScrollView(context).apply {
        addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun topBar(layout: MenuLayout, onThemeChanged: (Boolean) -> Unit): View {
        val start = context.row().apply {
            addView(topBarButton(context, context.getString(R.string.action_back), MenuGlyph.BACK) { inputs?.onBack?.invoke() })
            addView(pageTitle(context, context.getString(R.string.settings_title), layout.compact),
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = context.dp(12f) },
            )
        }
        val end = if (layout.settingsRail) applyHint().apply {
            gravity = Gravity.END
            maxWidth = context.dp(228f)
        } else null
        return menuTopBar(menu, layout, start, end, onThemeChanged)
    }

    private fun applyHint(): TextView = context.textView(context.getString(R.string.settings_apply_hint), sizeSp = 12f, color = palette.muted)

    private fun navItem(category: Category): View = context.row().apply {
        val current = category == selected
        isSelected = current
        isFocusable = true
        minimumHeight = context.dp(48f)
        setPadding(context.dp(12f), context.dp(8f), context.dp(10f), context.dp(8f))
        background = context.controlBackground(if (current) palette.navSelected else palette.background, 14f)
        addView(GlyphView(context, category.glyph, if (current) palette.accent else palette.muted), LayoutParams(context.dp(22f), context.dp(22f)))
        addView(context.textView(context.getString(category.title), sizeSp = 15f, color = if (current) palette.text else palette.body, bold = current),
            LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = context.dp(10f) },
        )
        setOnClickListener {
            if (selected != category) {
                selected = category
                rebuild()
            }
        }
    }

    private fun categoryCard(category: Category, input: Inputs, compact: Boolean): View {
        val rows = when (category) {
            Category.PICTURE -> pictureRows(input.settings, ::rebuild)
            Category.CONNECTION -> connectionRows(input.settings, input.systemBluetoothAddress, input.onReadCandidates, ::rebuild)
            Category.STARTUP -> bootRows(::rebuild)
            Category.AUDIO -> audioRows(::rebuild)
            Category.KEYS -> mediaKeyRows(::rebuild)
            Category.DIAGNOSTICS -> diagnosticRows()
        }
        return settingsGroup(context, context.getString(category.title), category.glyph, rows, compact)
    }

    private fun footer(compact: Boolean): View =
        context.textView(
            context.getString(R.string.home_version, BuildConfig.VERSION_NAME) + "\n" + context.getString(R.string.home_tagline),
            sizeSp = if (compact) 11f else 12f,
            color = palette.muted,
        ).apply { gravity = Gravity.CENTER_HORIZONTAL }

    // ---------- 画面 ----------

    private fun pictureRows(settings: AppSettings, rebuild: () -> Unit): List<View> {
        val rows = mutableListOf<View>()

        // 帧率：自动 + 固定几档。
        val fpsValues = listOf(0) + DisplayPlan.FPS_CHOICES
        val fpsLabels = fpsValues.map {
            if (it == 0) context.getString(R.string.settings_choice_auto) else context.getString(R.string.settings_fps_fixed, it)
        }
        rows += choiceRow(
            title = context.getString(R.string.settings_fps),
            options = fpsLabels,
            selected = fpsValues.indexOf(settings.fps).coerceAtLeast(0),
            description = null,
        ) { index ->
            settings.fps = fpsValues[index]
            rebuild()
        }

        // 清晰度。
        val clarityPrefs = ClarityPreferences(context)
        val clarities = VideoClarity.entries
        rows += choiceRow(
            title = context.getString(R.string.settings_clarity),
            options = clarities.map { context.getString(clarityShort(it)) },
            selected = clarities.indexOf(clarityPrefs.clarity).coerceAtLeast(0),
            description = clarityLabel(clarityPrefs.clarity),
        ) { index ->
            clarityPrefs.clarity = clarities[index]
            rebuild()
        }

        // 界面大小：只缩小（100 / 85 / 75 / 65%）。
        val scaleValues = DisplayPlan.UI_SCALE_CHOICES
        rows += choiceRow(
            title = context.getString(R.string.settings_ui_scale),
            options = scaleValues.map { context.getString(R.string.settings_ui_scale_value, it) },
            selected = scaleValues.indexOf(settings.uiScalePercent).coerceAtLeast(0),
            description = context.getString(R.string.settings_ui_scale_hint),
        ) { index ->
            settings.uiScalePercent = scaleValues[index]
            rebuild()
        }

        // 全屏显示。
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_full_screen),
            description = context.getString(R.string.settings_full_screen_hint),
            checked = settings.fullScreen,
        ) {
            settings.fullScreen = it
            rebuild()
        }

        return rows
    }

    private fun clarityShort(clarity: VideoClarity): Int = when (clarity) {
        VideoClarity.STANDARD -> R.string.settings_clarity_standard_short
        VideoClarity.HIGH -> R.string.settings_clarity_high_short
        VideoClarity.HIGHEST -> R.string.settings_clarity_highest_short
    }

    private fun clarityLabel(clarity: VideoClarity): String {
        val mbps = (clarity.bitrate ?: 0) / 1_000_000
        return when (clarity) {
            VideoClarity.STANDARD -> context.getString(R.string.settings_clarity_standard)
            VideoClarity.HIGH -> context.getString(R.string.settings_clarity_high, mbps)
            VideoClarity.HIGHEST -> context.getString(R.string.settings_clarity_highest, mbps)
        }
    }

    /** 一行标题 + 说明 + 一排分段选项。 */
    private fun choiceRow(
        title: String,
        options: List<String>,
        selected: Int,
        description: String?,
        onSelect: (Int) -> Unit,
    ): View {
        val inner = context.column()
        inner.addView(context.textView(title, sizeSp = 15f))
        if (description != null) {
            inner.addView(context.textView(description, sizeSp = 13f, color = palette.muted).apply {
                setPadding(0, context.dp(3f), 0, 0)
            })
        }
        inner.addView(segmented(context, options, selected, onSelect), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(8f) })
        return inner.apply { setPadding(0, context.dp(8f), 0, context.dp(8f)) }
    }

    // ---------- 方向盘按键 ----------

    private fun mediaKeyRows(rebuild: () -> Unit): List<View> {
        val prefs = MediaKeyPreferences(context)
        val row = switchRow(
            context = context,
            title = context.getString(R.string.settings_media_keys_enabled),
            description = context.getString(R.string.settings_media_keys_hint),
            checked = prefs.enabled,
        ) {
            prefs.enabled = it
            rebuild()
        }
        return listOf(row)
    }

    // ---------- 连接方式 ----------

    private fun connectionRows(
        settings: AppSettings,
        systemBluetoothAddress: String?,
        onReadCandidates: () -> List<BluetoothAddressCandidate>,
        rebuild: () -> Unit,
    ): List<View> {
        val wirelessPrefs = WirelessPreferences(context)
        val app = context.applicationContext as? io.github.gcbond.openhc.OpenHcApp
        val rows = mutableListOf<View>()
        rows += settingSection(R.string.settings_section_wired)
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_wireless_wired_only),
            description = context.getString(R.string.settings_wireless_wired_only_hint),
            checked = wirelessPrefs.wiredOnly,
        ) { value ->
            wirelessPrefs.wiredOnly = value
            app?.wireless?.onWiredOnlyChanged()
            rebuild()
        }
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_wired_lwip),
            description = context.getString(R.string.settings_wired_lwip_hint),
            checked = settings.wiredLwipEnabled,
        ) { value ->
            settings.wiredLwipEnabled = value
            rebuild()
        }
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_usb_auto),
            description = context.getString(R.string.settings_usb_auto_hint, context.getString(R.string.app_name)),
            checked = UsbAutoConnect.isEnabled(context),
        ) { value ->
            UsbAutoConnect.setEnabled(context, value)
            rebuild()
        }

        if (wirelessPrefs.wiredOnly) rows += usbBluetoothDefaultRow(rebuild)
        if (!wirelessPrefs.wiredOnly) {
            rows += settingSection(R.string.settings_section_wireless_bluetooth)
            rows += switchRow(
                context = context,
                title = context.getString(R.string.settings_usb_bluetooth),
                description = context.getString(R.string.settings_usb_bluetooth_hint),
                checked = wirelessPrefs.usbBluetooth,
            ) { value ->
                wirelessPrefs.usbBluetooth = value
                app?.wireless?.onUsbBluetoothChanged()
                rebuild()
            }
            if (!wirelessPrefs.usbBluetooth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                rows += settingsRow(
                    context,
                    context.getString(R.string.settings_le_pair),
                    context.getString(R.string.settings_le_pair_hint),
                    actionButton(context, context.getString(R.string.settings_le_pair_value)) { openLePairingDialog() },
                )
            }
            rows += usbBluetoothDefaultRow(rebuild)

            rows += settingSection(R.string.settings_section_wireless_network)
            rows += carHotspotRow(wirelessPrefs, rebuild)
            if (!wirelessPrefs.carHotspot) {
                val netPrefs = WirelessNetworkPreferences(context)
                rows += switchRow(
                    context = context,
                    title = context.getString(R.string.settings_wireless_restore),
                    description = context.getString(R.string.settings_wireless_restore_hint),
                    checked = netPrefs.restoreWifiOnExit,
                ) { value ->
                    netPrefs.restoreWifiOnExit = value
                    rebuild()
                }
            }
        }

        rows += settingSection(R.string.settings_section_pairing)
        rows += bluetoothAddressRow(
            settings, systemBluetoothAddress, onReadCandidates, rebuild,
            wiredIdentity = wirelessPrefs.wiredOnly || wirelessPrefs.usbBluetooth,
        )
        return rows
    }

    private fun settingSection(title: Int): View = context.textView(
        context.getString(title), sizeSp = 13f, color = palette.muted, bold = true,
    ).apply { setPadding(0, context.dp(10f), 0, context.dp(4f)) }

    /**
     * 车机自带热点：开关 + 热点名 / 密码 / 频段。开着时 OpenHC 不再自己开热点，用车主在车机设置里开好的那个。
     * 安卓 4.x～7.x 上反射调 setWifiApEnabled 成功率低，这条路最稳。
     */
    private fun carHotspotRow(wirelessPrefs: WirelessPreferences, rebuild: () -> Unit): View {
        val enabled = wirelessPrefs.carHotspot
        val inner = context.column()

        val toggle = PillSwitchView(context).apply {
            isChecked = enabled
            setOnCheckedChange { value ->
                wirelessPrefs.carHotspot = value
                rebuild()
            }
        }
        inner.addView(
            settingsRow(
                context,
                context.getString(R.string.settings_car_hotspot),
                context.getString(R.string.settings_car_hotspot_hint),
                toggle,
            ),
        )

        if (enabled) {
            val nameInput = editField(DraftField.HOTSPOT_NAME).apply {
                hint = context.getString(R.string.settings_car_hotspot_name)
                setText(wirelessPrefs.carHotspotName)
                inputType = InputType.TYPE_CLASS_TEXT
                setSingleLine(true)
                setTextColor(palette.text)
                setHintTextColor(palette.muted)
            }
            val passwordInput = editField(DraftField.HOTSPOT_PASSWORD).apply {
                hint = context.getString(R.string.settings_car_hotspot_password)
                setText(wirelessPrefs.carHotspotPassword)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine(true)
                setTextColor(palette.text)
                setHintTextColor(palette.muted)
            }
            inner.addView(nameInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8f)
            })
            inner.addView(passwordInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6f)
            })

            val saveRow = context.row()
            saveRow.addView(actionButton(context, context.getString(R.string.settings_car_hotspot_save)) {
                val name = nameInput.text.toString().trim()
                val password = passwordInput.text.toString()
                if (name.isEmpty() || password.isEmpty()) {
                    Toast.makeText(context, R.string.settings_car_hotspot_save, Toast.LENGTH_SHORT).show()
                } else {
                    wirelessPrefs.carHotspotName = name
                    wirelessPrefs.carHotspotPassword = password
                    Toast.makeText(context, R.string.settings_car_hotspot_saved, Toast.LENGTH_SHORT).show()
                    rebuild()
                }
            })
            inner.addView(saveRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8f)
            })

            inner.addView(
                switchRow(
                    context,
                    context.getString(R.string.settings_car_hotspot_5g),
                    null,
                    wirelessPrefs.carHotspotFiveGhz,
                ) { value -> wirelessPrefs.carHotspotFiveGhz = value },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(6f)
                },
            )
            if (CarHotspot.supportsSavedAutoStart(Build.VERSION.SDK_INT)) {
                inner.addView(
                    switchRow(
                        context,
                        context.getString(R.string.settings_car_hotspot_auto_start),
                        context.getString(R.string.settings_car_hotspot_auto_start_hint),
                        wirelessPrefs.carHotspotAutoStart,
                    ) { value -> wirelessPrefs.carHotspotAutoStart = value },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = context.dp(6f)
                    },
                )
            }
        }
        return inner.apply { setPadding(0, context.dp(8f), 0, context.dp(8f)) }
    }

    /** 一个设置入口；每个型号仍用独立的精确 USB 过滤器和系统默认选择。 */
    private fun usbBluetoothDefaultRow(rebuild: () -> Unit): View {
        val targets = listOf(UsbBluetoothDefaultApp.Target.CM591, UsbBluetoothDefaultApp.Target.A729)
        val previous = targets.map { UsbBluetoothDefaultApp.isEnabled(context, it) }
        val enabled = targets.filterIndexed { index, _ -> previous[index] }.joinToString("、") { it.name }
        val summary = if (enabled.isEmpty()) context.getString(R.string.settings_usb_bt_default_none)
            else context.getString(R.string.settings_usb_bt_default_enabled, enabled)
        val title = context.getString(R.string.settings_usb_bt_default)
        val hint = context.getString(R.string.settings_usb_bt_default_hint, context.getString(R.string.app_name))
        return settingsRow(context, title, "$summary\n$hint", actionButton(context, context.getString(R.string.settings_usb_bt_default_manage)) {
            val selected = previous.toBooleanArray()
            AlertDialog.Builder(menu.platformContext)
                .setTitle(title)
                .setMultiChoiceItems(targets.map { it.name }.toTypedArray(), selected) { _, which, checked ->
                    selected[which] = checked
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    var failed = false
                    targets.forEachIndexed { index, target ->
                        if (previous[index] != selected[index] && !UsbBluetoothDefaultApp.setEnabled(context, target, selected[index])) {
                            failed = true
                        }
                    }
                    if (failed) Toast.makeText(context, R.string.settings_usb_bt_default_failed, Toast.LENGTH_SHORT).show()
                    rebuild()
                }
                .show()
        })
    }

    /** 车机蓝牙地址：显示当前值 + 来源；点开展开手动填写、保存、清除、自动读取。 */
    private fun bluetoothAddressRow(
        settings: AppSettings,
        systemBluetoothAddress: String?,
        onReadCandidates: () -> List<BluetoothAddressCandidate>,
        rebuild: () -> Unit,
        wiredIdentity: Boolean,
    ): View {
        val savedManual = settings.manualBluetoothAddress
        val current = settings.wiredBluetoothChoice(systemBluetoothAddress)
        val address = current.address

        val inner = context.column()
        val titleRow = context.row()
        titleRow.addView(
            context.column().apply {
                val label = if (wiredIdentity) R.string.settings_bt_wired_title else R.string.settings_bt
                addView(context.textView(context.getString(label), sizeSp = 15f))
                addView(
                    context.textView(address ?: context.getString(R.string.settings_bt_value_missing), sizeSp = 14f, color = if (address == null) palette.warn else palette.text).apply {
                        setPadding(0, context.dp(2f), 0, 0)
                    },
                )
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        inner.addView(titleRow)

        val source = when (current.source) {
            BluetoothSource.SYSTEM_PROPERTY -> context.getString(R.string.settings_bt_current_property, address ?: "")
            BluetoothSource.MANUAL -> context.getString(R.string.settings_bt_current_manual, address ?: "")
            BluetoothSource.USB_ADAPTER -> context.getString(R.string.wireless_address_used_usb, address ?: "")
            BluetoothSource.WIRED_OVERRIDE -> context.getString(R.string.settings_bt_current_wired_override, address ?: "")
            BluetoothSource.WIRED_LOCAL -> context.getString(R.string.settings_bt_current_wired_local, address ?: "")
            BluetoothSource.UNAVAILABLE -> context.getString(R.string.settings_bt_current_unavailable)
        }
        val hintRes = if (wiredIdentity) R.string.settings_bt_wired_hint else R.string.settings_bt_hint
        inner.addView(context.textView(source + "\n" + context.getString(hintRes), sizeSp = 12f, color = palette.muted).apply {
            setPadding(0, context.dp(4f), 0, 0)
        })

        // 手动填写。
        val input = editField(DraftField.BLUETOOTH_ADDRESS).apply {
            hint = context.getString(R.string.settings_bt_manual_label)
            setText(savedManual ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(InputFilter.LengthFilter(17))
            setSingleLine(true)
            setTextColor(palette.text)
            setHintTextColor(palette.muted)
        }
        inner.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        })

        val buttonRow = context.row()
        buttonRow.addView(actionButton(context, context.getString(R.string.action_save)) {
            val normalized = BluetoothAddressPolicy.normalize(input.text.toString())
            if (normalized != null) {
                settings.manualBluetoothAddress = normalized
                rebuild()
            } else {
                Toast.makeText(context, R.string.settings_bt_invalid, Toast.LENGTH_SHORT).show()
            }
        })
        buttonRow.addView(actionButton(context, context.getString(R.string.action_clear)) {
            settings.manualBluetoothAddress = null
            rebuild()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(12f)
        })
        buttonRow.addView(actionButton(context, context.getString(R.string.action_read_bt_address)) {
            val found = onReadCandidates()
            if (found.isEmpty()) {
                Toast.makeText(context, R.string.settings_bt_read_not_found, Toast.LENGTH_LONG).show()
            } else {
                // 列出所有候选值让车主对着「关于本机」挑。
                showCandidates(found, input)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(12f)
        })
        inner.addView(buttonRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        })
        if (BluetoothAddressPolicy.normalize(savedManual) != null) {
            inner.addView(actionButton(context, context.getString(R.string.settings_bt_move_wired)) {
                AlertDialog.Builder(menu.platformContext)
                    .setTitle(R.string.settings_bt_move_wired)
                    .setMessage(
                        if (settings.hasSavedWiredAddress()) R.string.settings_bt_replace_wired_confirm
                        else R.string.settings_bt_move_wired_confirm,
                    )
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val moved = settings.useManualBluetoothForWiredOnly()
                        Toast.makeText(
                            context, if (moved) R.string.settings_bt_move_wired_done else R.string.settings_bt_move_wired_error,
                            Toast.LENGTH_SHORT,
                        ).show()
                        if (moved) rebuild()
                    }
                    .show()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8f)
            })
        }
        if (settings.hasSavedWiredAddress()) {
            inner.addView(actionButton(context, context.getString(R.string.settings_bt_reset_wired)) {
                AlertDialog.Builder(menu.platformContext)
                    .setTitle(R.string.settings_bt_reset_wired)
                    .setMessage(R.string.settings_bt_reset_wired_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        if (settings.clearWiredLocalAddress()) rebuild()
                        else Toast.makeText(context, R.string.settings_bt_move_wired_error, Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8f)
            })
        }
        return inner.apply { setPadding(0, context.dp(8f), 0, context.dp(8f)) }
    }

    /** 自动读到的候选值：点一个填进输入框。 */
    private fun showCandidates(candidates: List<BluetoothAddressCandidate>, input: EditText) {
        val text = candidates.joinToString("\n") {
            context.getString(
                if (it.usable) R.string.settings_bt_candidate else R.string.settings_bt_candidate_unusable,
                it.address,
                it.source,
            )
        }
        AlertDialog.Builder(menu.platformContext)
            .setTitle(R.string.settings_bt_read_verify)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                candidates.firstOrNull { it.usable }?.let { input.setText(it.address) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------- 启动 ----------

    private fun bootRows(rebuild: () -> Unit): List<View> {
        val rows = mutableListOf<View>()
        val enabled = BootStart.isEnabled(context)
        val wirelessPrefs = WirelessPreferences(context)
        val usbDiscoverAvailable = !wirelessPrefs.wiredOnly && wirelessPrefs.usbBluetooth &&
            UsbBootDiscoveryPolicy.availableOn(Build.VERSION.SDK_INT)
        val systemAutoAvailable = !wirelessPrefs.wiredOnly && !wirelessPrefs.usbBluetooth
        val wireless = (context.applicationContext as? io.github.gcbond.openhc.OpenHcApp)?.wirelessIfCreated
        rows += settingSection(R.string.settings_section_boot_behavior)
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_boot),
            description = context.getString(R.string.settings_boot_hint),
            checked = enabled,
        ) { value ->
            BootStart.setEnabled(context, value)
            wireless?.onUsbDiscoverySettingsChanged()
            rebuild()
        }
        if (enabled) {
            rows += switchRow(
                context = context,
                title = context.getString(R.string.settings_boot_silent),
                description = context.getString(R.string.settings_boot_silent_hint),
                checked = BootStart.isSilent(context),
            ) { value ->
                BootStart.setSilent(context, value)
                rebuild()
            }
        }
        if (usbDiscoverAvailable) {
            rows += switchRow(
                context = context,
                title = context.getString(R.string.settings_usb_boot_discovery),
                description = context.getString(R.string.settings_usb_boot_discovery_hint),
                checked = wirelessPrefs.usbBootDiscovery,
            ) { value ->
                wirelessPrefs.usbBootDiscovery = value
                wireless?.onUsbDiscoverySettingsChanged()
                rebuild()
            }
        } else if (systemAutoAvailable) {
            rows += switchRow(
                context = context,
                title = context.getString(R.string.settings_wireless_connect_on_bt),
                description = context.getString(R.string.settings_wireless_connect_on_bt_hint),
                checked = wirelessPrefs.connectOnBluetooth,
            ) { value ->
                wirelessPrefs.connectOnBluetooth = value
                wireless?.onConnectOnBluetoothChanged()
                rebuild()
            }
        }

        val usesBackgroundStart = enabled || (usbDiscoverAvailable && wirelessPrefs.usbBootDiscovery) ||
            (systemAutoAvailable && wirelessPrefs.connectOnBluetooth)
        if (usesBackgroundStart) {
            rows += settingSection(R.string.settings_section_boot_permissions)
            if (BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) && !BootStart.canDrawOverlays(context)) {
                rows += settingsRow(
                    context,
                    context.getString(R.string.settings_boot_overlay_title),
                    context.getString(R.string.settings_boot_overlay_missing),
                    actionButton(context, context.getString(R.string.settings_boot_open_app_settings)) {
                        openFirstAvailable(listOf(BootStart.overlaySettingsIntent(context), BootStart.appDetailsIntent(context)))
                    },
                )
            }
            val byd = BootStart.bydAutostartIntent(context)
            rows += if (byd != null) {
                settingsRow(
                    context,
                    context.getString(R.string.settings_boot_byd_title),
                    context.getString(R.string.settings_boot_byd_note),
                    actionButton(context, context.getString(R.string.settings_boot_open_byd)) {
                        openFirstAvailable(listOf(byd, BootStart.appDetailsIntent(context)))
                    },
                )
            } else {
                settingsRow(
                    context,
                    context.getString(R.string.settings_boot_autostart_title),
                    context.getString(R.string.settings_boot_autostart_note),
                    actionButton(context, context.getString(R.string.settings_boot_open_app_settings)) {
                        openFirstAvailable(listOf(BootStart.appDetailsIntent(context)))
                    },
                )
            }
        }
        if (enabled) {
            BootStart.lastRecord(context)?.let { record -> rows += rowDescription(context, lastBootText(record)) }
        }
        return rows
    }

    private fun lastBootText(record: BootRecord): String {
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(record.atMillis))
        val kind = if (BootStartPolicy.isFreshBoot(record.sinceBootMillis)) {
            context.getString(R.string.settings_boot_fresh)
        } else {
            context.getString(R.string.settings_boot_resent, record.sinceBootMillis / 60_000)
        }
        val outcome = context.getString(
            when (record.outcome) {
                BootOutcome.PENDING -> R.string.settings_boot_outcome_pending
                BootOutcome.OPENED -> R.string.settings_boot_outcome_opened
                BootOutcome.COVERED -> R.string.settings_boot_outcome_covered
                BootOutcome.BLOCKED_NO_OVERLAY -> R.string.settings_boot_outcome_no_overlay
                BootOutcome.NOT_SHOWN -> R.string.settings_boot_outcome_not_shown
                BootOutcome.FAILED -> R.string.settings_boot_outcome_failed
                BootOutcome.SILENT_WIRED -> R.string.settings_boot_outcome_silent_wired
                BootOutcome.SILENT_WIRELESS -> R.string.settings_boot_outcome_silent_wireless
                BootOutcome.SILENT_STANDBY -> R.string.settings_boot_outcome_silent_standby
            },
        )
        return context.getString(R.string.settings_boot_last, time, kind, outcome)
    }

    /** 依次尝试打开几个系统页，都打不开就提示。 */
    private fun openFirstAvailable(intents: List<Intent>) {
        for (intent in intents) {
            try {
                menu.activity.startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                // 换下一个。
            } catch (e: SecurityException) {
                // 同上。
            }
        }
        Toast.makeText(context, R.string.settings_boot_no_settings_page, Toast.LENGTH_LONG).show()
    }

    // ---------- 声音（实验） ----------

    private fun audioRows(rebuild: () -> Unit): List<View> {
        val prefs = AudioPreferences(context)
        val rows = mutableListOf<View>()

        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_audio_enabled),
            description = context.getString(R.string.settings_audio_hint),
            checked = prefs.enabled,
        ) { value ->
            prefs.enabled = value
            rebuild()
        }

        // 声音延后。
        val delays = AudioPreferences.DELAY_CHOICES
        rows += choiceRow(
            title = context.getString(R.string.settings_audio_delay),
            options = delays.map {
                if (it == 0) context.getString(R.string.settings_audio_delay_min) else context.getString(R.string.settings_audio_delay_plus, it)
            },
            selected = delays.indexOf(prefs.delayMillis).coerceAtLeast(0),
            description = context.getString(R.string.settings_audio_delay_hint),
        ) { index ->
            prefs.delayMillis = delays[index]
            rebuild()
        }

        // 导航声道、音乐声道（带试听）。
        rows += streamRow(
            title = context.getString(R.string.settings_audio_navigation_stream),
            description = context.getString(R.string.settings_audio_navigation_stream_hint),
            usage = AudioUsage.NAVIGATION,
            selected = prefs.navigationStream,
            lowLatency = prefs.lowLatency,
        ) { prefs.navigationStream = it; rebuild() }

        rows += streamRow(
            title = context.getString(R.string.settings_audio_media_stream),
            description = context.getString(R.string.settings_audio_media_stream_hint),
            usage = AudioUsage.MEDIA,
            selected = prefs.mediaStream,
            lowLatency = prefs.lowLatency,
        ) { prefs.mediaStream = it; rebuild() }

        // 已自动改用 AAC 的手机。
        val fallbacks = prefs.pcmFallbacks().records.filter { it.useAac }
        if (fallbacks.isEmpty()) {
            rows += rowDescription(context, context.getString(R.string.settings_audio_fallback_none))
        } else {
            fallbacks.forEach { record ->
                rows += settingsRow(
                    context,
                    context.getString(R.string.settings_audio_fallback_title),
                    fallbackText(record),
                    actionButton(context, context.getString(R.string.settings_audio_fallback_reset)) {
                        prefs.forgetPcmFallback(record.key)
                        rebuild()
                    },
                )
            }
        }

        return rows
    }

    private fun fallbackText(record: PcmPhoneRecord): String {
        val name = record.name ?: context.getString(R.string.settings_audio_fallback_unnamed)
        val date = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(record.updatedAtMillis))
        return context.getString(
            R.string.settings_audio_fallback_item,
            name,
            record.key.take(6),
            record.lastFailure ?: "",
            date,
        )
    }

    /** 一路声音放到哪个声道：标题/说明/「试听」+ 一排能左右滑的声道。 */
    private fun streamRow(
        title: String,
        description: String,
        usage: AudioUsage,
        selected: Int,
        lowLatency: Boolean,
        onSelect: (Int) -> Unit,
    ): View {
        val inner = context.column()
        val head = context.row()
        head.addView(
            context.column().apply {
                addView(context.textView(title, sizeSp = 15f))
                addView(context.textView(description, sizeSp = 12f, color = palette.muted).apply {
                    setPadding(0, context.dp(2f), 0, 0)
                })
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val note = context.textView("", sizeSp = 12f, color = palette.muted)
        note.visibility = View.GONE
        head.addView(actionButton(context, context.getString(R.string.settings_audio_preview)) {
            AudioPreview.play(usage, selected, lowLatency) { result ->
                Log.i("OpenHC-Audio", "试听${usage.label}：声道 ${AudioStreamChoice.label(result.stream)}")
                Handler(Looper.getMainLooper()).post {
                    note.text = previewText(result)
                    note.visibility = View.VISIBLE
                }
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(12f)
        })
        inner.addView(head)
        inner.addView(note)

        // 声道：自动 + 1..20，横向可滑。
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            background = context.roundedBackground(palette.segmentBackground, 8f)
        }
        val chips = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(3f), context.dp(3f), context.dp(3f), context.dp(3f))
        }
        val choices = listOf(AudioStreamChoice.AUTO) + (AudioStreamChoice.MIN..AudioStreamChoice.MAX)
        choices.forEach { value ->
            val on = value == selected
            chips.addView(
                context.textView(
                    if (value == AudioStreamChoice.AUTO) context.getString(R.string.settings_audio_stream_auto) else value.toString(),
                    sizeSp = 13f,
                    color = if (on) palette.onText else palette.muted,
                    bold = on,
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(context.dp(14f), context.dp(7f), context.dp(14f), context.dp(7f))
                    if (on) background = context.roundedBackground(palette.on, 6f)
                    isClickable = true
                    setOnClickListener { onSelect(value) }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = context.dp(2f)
                },
            )
        }
        scroll.addView(chips)
        inner.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        })
        return inner.apply { setPadding(0, context.dp(8f), 0, context.dp(8f)) }
    }

    private fun previewText(result: AudioPreview.Result): String = when {
        result.error != null -> context.getString(R.string.settings_audio_preview_failed, result.error)
        result.streamRejected -> context.getString(R.string.settings_audio_preview_rejected, result.stream)
        result.stream == AudioStreamChoice.AUTO -> context.getString(R.string.settings_audio_preview_auto)
        else -> context.getString(R.string.settings_audio_preview_stream, result.stream)
    }

    // ---------- 诊断 ----------

    private fun diagnosticRows(): List<View> {
        val logSettings = AppSettings(context)
        val recording = switchRow(
            context = context,
            title = context.getString(R.string.settings_log_record),
            description = context.getString(R.string.settings_log_record_summary),
            checked = logSettings.diagnosticLoggingEnabled,
        ) { enabled ->
            DiagnosticLog.setRecordingEnabled(enabled)
            logSettings.diagnosticLoggingEnabled = enabled
        }
        val view = settingsRow(
            context,
            context.getString(R.string.settings_log_open),
            context.getString(R.string.settings_log_summary),
            actionButton(context, context.getString(R.string.settings_log_open)) { openDiagnosticLog() },
        )
        val clear = settingsRow(
            context,
            context.getString(R.string.log_clear),
            context.getString(R.string.log_clear_summary),
            actionButton(context, context.getString(R.string.action_clear)) { confirmClearDiagnosticLog() },
        )
        // 日志写在应用私有目录里（别的应用和文件管理器进不去），所以要给一条路把它弄出来：
        // 安卓 4.4 起用系统的「另存为」挑目录，4.1～4.3 直接落到外置存储的 OpenHC/ 目录。
        val exportSummary = if (io.github.gcbond.openhc.settings.LogExport.canSaveToChosenFolder()) {
            context.getString(R.string.settings_log_export_summary)
        } else {
            context.getString(R.string.settings_log_path, "/sdcard/OpenHC/")
        }
        val export = settingsRow(
            context,
            context.getString(R.string.settings_log_export),
            exportSummary,
            actionButton(context, context.getString(R.string.settings_log_export)) { exportDiagnosticLog() },
        )
        val share = settingsRow(
            context,
            context.getString(R.string.log_share),
            context.getString(R.string.log_share_subject),
            actionButton(context, context.getString(R.string.log_share)) {
                io.github.gcbond.openhc.settings.LogExport.share(menu.activity)
            },
        )
        val bluetooth = settingsRow(
            context,
            context.getString(R.string.settings_bluetooth_test),
            context.getString(R.string.settings_bluetooth_test_summary),
            actionButton(context, context.getString(R.string.settings_bluetooth_test)) { runBluetoothTest() },
        )
        return listOf(recording, view, clear, export, share, bluetooth)
    }

    /**
     * 蓝牙能力自检：不开连接、不连手机，直接把「开 RFCOMM 监听」这件事试一遍，看这台车机给不给开。
     * 安卓 4.4 上失败只有一句 `Error: -1`，所以要一次把几种开法和环境都试出来，结果直接显示给用户看。
     */
    private fun runBluetoothTest() {
        // 开监听、试通道号都要走系统蓝牙服务，最坏情况要几秒，放后台线程，别卡住界面。
        val handler = Handler(Looper.getMainLooper())
        Toast.makeText(context, R.string.settings_bluetooth_test_running, Toast.LENGTH_SHORT).show()
        Thread({
            val result = try {
                io.github.gcbond.openhc.platform.bluetooth.RfcommListeners.selfTest(context)
            } catch (e: Exception) {
                "自检出错：${e.javaClass.simpleName}：${e.message}"
            }
            io.github.gcbond.openhc.settings.DiagnosticLog.log("OpenHC-Wireless", "蓝牙自检：$result")
            handler.post {
                AlertDialog.Builder(menu.platformContext)
                    .setTitle(R.string.settings_bluetooth_test)
                    .setMessage(result)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }, "OpenHC-BluetoothTest").start()
    }

    /** 导出日志：有「另存为」就交给系统让用户挑目录，没有就直接写外置存储。 */
    private fun exportDiagnosticLog() {
        if (io.github.gcbond.openhc.settings.LogExport.launchSave(menu.activity)) return
        // 安卓 4.1～4.3 没有「另存为」界面，直接写到 /sdcard/OpenHC/。
        val message = io.github.gcbond.openhc.settings.LogExport.saveToLegacyDir(context)
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private fun diagnosticLogText(): String {
        val connection = DiagnosticLog.read()
        val crash = CrashDiagnosticLog.read(context)
        return if (crash == null) connection else "${crash.trimEnd()}\n\n--- 连接日志 ---\n$connection"
    }

    private fun confirmClearDiagnosticLog(onCleared: () -> Unit = {}) {
        AlertDialog.Builder(menu.platformContext)
            .setTitle(R.string.log_clear)
            .setMessage(R.string.log_clear_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.log_clear_connection_only) { _, _ ->
                clearDiagnosticLog(includeCrash = false, onCleared)
            }
            .setPositiveButton(R.string.log_clear_all) { _, _ ->
                clearDiagnosticLog(includeCrash = true, onCleared)
            }
            .show()
    }

    private fun clearDiagnosticLog(includeCrash: Boolean, onCleared: () -> Unit) {
        val result = clearDiagnosticLogs(includeCrash, DiagnosticLog::clear) { CrashDiagnosticLog.clear(context) }
        if (result != LogClearResult.NONE) onCleared()
        val message = when (result) {
            LogClearResult.CONNECTION_ONLY -> R.string.log_cleared
            LogClearResult.BOTH -> R.string.log_all_cleared
            LogClearResult.CRASH_FAILED -> R.string.log_crash_clear_failed
            LogClearResult.CONNECTION_FAILED -> R.string.log_connection_clear_failed
            LogClearResult.NONE -> R.string.log_clear_failed
        }
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private fun openDiagnosticLog() {
        showDiagnosticLogDialog(menu, DiagnosticLog.location(), ::diagnosticLogText, ::exportDiagnosticLog, ::confirmClearDiagnosticLog)
    }

    // ---------- 补全蓝牙配对对话框 ----------

    private fun openLePairingDialog() {
        // checkSelfPermission / requestPermissions 都是 API 23 才有，走 Compat：安卓 4.1 上权限装即授予，
        // missing 会是空的，直接弹对话框。
        val missing = LePairingRules.requiredPermissions(Build.VERSION.SDK_INT).filter {
            !io.github.gcbond.openhc.compat.Compat.granted(context, it)
        }
        if (missing.isNotEmpty()) {
            io.github.gcbond.openhc.compat.Compat.requestPermissions(menu.activity, missing.toTypedArray(), REQ_LE_PAIRING)
            pendingLePairing = true
            return
        }
        showLePairingDialog()
    }

    fun showLePairingDialog() {
        val session = LePairingSession(context)
        val message = context.textView(context.getString(R.string.le_pair_preparing), sizeSp = 15f)
        val dialog = AlertDialog.Builder(menu.platformContext)
            .setTitle(R.string.le_pair_title)
            .setView(ScrollView(context).apply {
                setPadding(context.dp(16f), context.dp(8f), context.dp(16f), context.dp(8f))
                addView(message)
            })
            .setNegativeButton(R.string.le_pair_cancel) { _, _ -> session.close("对话框关了") }
            .setPositiveButton(R.string.le_pair_done) { _, _ -> session.close("对话框关了") }
            .setCancelable(false)
            .create()

        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main)
        scope.launch {
            session.status.collect { status ->
                message.text = pairingMessage(status)
                message.setTextColor(if (status.stage == LePairingStage.FAILED) palette.warn else palette.text)
            }
        }
        dialog.setOnDismissListener { session.close("对话框关了") }
        session.start()
        dialog.show()
    }

    private fun pairingMessage(status: LePairingStatus): String {
        val name = LePairingRules.PAIRING_NAME
        val detail = status.detail ?: context.getString(R.string.le_pair_reason_unknown)
        return when (status.stage) {
            LePairingStage.PREPARING -> context.getString(R.string.le_pair_preparing)
            LePairingStage.ADVERTISING -> context.getString(R.string.le_pair_advertising, name)
            LePairingStage.BONDING -> context.getString(R.string.le_pair_bonding)
            LePairingStage.PAIRED -> context.getString(R.string.le_pair_paired)
            LePairingStage.BOND_FAILED -> context.getString(R.string.le_pair_bond_failed, name)
            LePairingStage.EXPIRED -> context.getString(R.string.le_pair_expired)
            LePairingStage.FAILED -> when (status.failure) {
                LePairingFailure.NO_BLUETOOTH -> context.getString(R.string.le_pair_failed_no_bluetooth)
                LePairingFailure.BLUETOOTH_OFF -> context.getString(R.string.le_pair_failed_bluetooth_off)
                LePairingFailure.PERMISSIONS -> context.getString(R.string.le_pair_failed_permissions)
                LePairingFailure.NAME_UNKNOWN -> context.getString(R.string.le_pair_failed_name_unknown, name)
                LePairingFailure.NAME_NOT_SAVED -> context.getString(R.string.le_pair_failed_name_not_saved)
                LePairingFailure.RENAME_REFUSED -> context.getString(R.string.le_pair_failed_rename)
                LePairingFailure.GATT -> context.getString(R.string.le_pair_failed_gatt, detail)
                LePairingFailure.ADVERTISING_UNSUPPORTED -> context.getString(R.string.le_pair_failed_unsupported)
                LePairingFailure.ADVERTISING_BUSY -> context.getString(R.string.le_pair_failed_busy)
                LePairingFailure.ADVERTISING, null -> context.getString(R.string.le_pair_failed_advertising, detail)
            }
        }
    }

    /** 权限申请回来后才打开配对对话框。 */
    fun onPermissionResult() {
        if (pendingLePairing) {
            pendingLePairing = false
            showLePairingDialog()
        }
    }

    private companion object {
        const val REQ_LE_PAIRING = 2001
    }
}
