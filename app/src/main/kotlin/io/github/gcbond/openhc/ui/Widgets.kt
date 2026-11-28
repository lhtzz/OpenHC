package io.github.gcbond.openhc.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

// 界面的配色、字号和公共控件。
//
// android4-support 分支：原来是 Compose 的 Material3 主题 + 一堆自定义 composable，现在全部换成
// 系统 View + 手写 drawable。不依赖任何 UI 库，minSdk 16 就能跑。

internal fun Context.dp(value: Float): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()

internal fun Context.sp(value: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

internal fun View.menuLayout(): MenuLayout = resources.displayMetrics.run {
    MenuLayout((if (width > 0) width else widthPixels) / density, (if (height > 0) height else heightPixels) / density)
}

/** 圆角实心背景。 */
internal fun Context.roundedBackground(
    color: Int,
    radiusDp: Float,
    strokeColor: Int? = null,
    strokeDp: Float = 1f,
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = dp(radiusDp).toFloat()
    setColor(color)
    if (strokeColor != null) setStroke(dp(strokeDp), strokeColor)
}

/** 旧版 View 没有 RippleDrawable，用描边区分按下和方向键焦点。 */
internal fun Context.controlBackground(color: Int, radius: Float): StateListDrawable = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_pressed), roundedBackground(color, radius, menuPalette.accent, 2f))
    addState(intArrayOf(android.R.attr.state_focused), roundedBackground(color, radius, menuPalette.accent, 2f))
    addState(intArrayOf(), roundedBackground(color, radius))
}

/** 造一个统一风格的文字控件。 */
internal fun Context.textView(
    text: CharSequence,
    sizeSp: Float = 15f,
    color: Int = menuPalette.text,
    bold: Boolean = false,
): TextView = TextView(this).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(color)
    if (bold) setTypeface(typeface, Typeface.BOLD)
    includeFontPadding = false
}

/** 纵向排布。 */
internal fun Context.column(): LinearLayout =
    LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

/** 横向排布。 */
internal fun Context.row(): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

internal fun pageTitle(context: Context, text: String, compact: Boolean): TextView =
    context.textView(text, sizeSp = if (compact) 20f else 24f, bold = true)

/** 顶栏小按钮（「设置」「返回」）。 */
internal fun topBarButton(context: Context, text: String, glyph: MenuGlyph, onClick: () -> Unit): View =
    context.row().apply {
        minimumHeight = context.dp(48f)
        setPadding(context.dp(12f), context.dp(6f), context.dp(14f), context.dp(6f))
        background = context.controlBackground(context.menuPalette.button, 16f)
        addView(GlyphView(context, glyph, context.menuPalette.text), LinearLayout.LayoutParams(context.dp(18f), context.dp(18f)))
        addView(context.textView(text, sizeSp = 15f), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(6f)
        })
        isFocusable = true
        setOnClickListener { onClick() }
    }

/** 卡片容器：细描边和圆角。多出的空间用于上下居中，放不下则由外层滚动。 */
internal fun cardBox(context: Context, content: View, padding: Float): LinearLayout =
    context.column().apply {
        gravity = Gravity.CENTER_VERTICAL
        val palette = context.menuPalette
        background = context.roundedBackground(palette.card, 20f, palette.divider)
        val inset = context.dp(padding)
        setPadding(inset, inset, inset, inset)
        addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

internal fun LinearLayout.addBlock(child: View, top: Float = 0f, bottom: Float = 0f, weight: Float = 0f) {
    addView(child, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
        topMargin = context.dp(top)
        bottomMargin = context.dp(bottom)
    })
}

/** 胶囊按钮，触控高度至少 48dp。 */
internal fun pillButton(
    context: Context,
    text: String,
    primary: Boolean = true,
    enabled: Boolean = true,
    onClick: () -> Unit,
): TextView = context.textView(text, sizeSp = 15f, color = if (primary) context.menuPalette.onText else context.menuPalette.text, bold = true).apply {
    gravity = Gravity.CENTER
    minimumHeight = context.dp(48f)
    setPadding(context.dp(16f), context.dp(9f), context.dp(16f), context.dp(9f))
    background = context.controlBackground(if (primary) context.menuPalette.on else context.menuPalette.button, 24f)
    alpha = if (enabled) 1f else 0.45f
    isEnabled = enabled
    isClickable = enabled
    isFocusable = enabled
    setOnClickListener { if (enabled) onClick() }
}

/** 小号操作按钮（设置行右侧）。 */
internal fun actionButton(context: Context, text: String, onClick: () -> Unit): TextView =
    context.textView(text, sizeSp = 13f).apply {
        gravity = Gravity.CENTER
        minimumHeight = context.dp(44f)
        setPadding(context.dp(14f), context.dp(7f), context.dp(14f), context.dp(7f))
        background = context.controlBackground(context.menuPalette.button, 16f)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

/** 分组框：小标题 + 一组行，行之间画细线。 */
internal fun settingsGroup(context: Context, title: String, glyph: MenuGlyph, rows: List<View>, compact: Boolean): LinearLayout {
    val inner = context.column()
    inner.addBlock(context.row().apply {
        addView(GlyphView(context, glyph, context.menuPalette.accent), LinearLayout.LayoutParams(context.dp(20f), context.dp(20f)))
        addView(context.textView(title, sizeSp = if (compact) 16f else 18f, bold = true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = context.dp(8f)
            },
        )
    })
    rows.forEachIndexed { index, row ->
        if (index > 0) {
            inner.addView(View(context).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    topMargin = context.dp(8f)
                    bottomMargin = context.dp(8f)
                }
                setBackgroundColor(context.menuPalette.divider)
            })
        }
        inner.addBlock(row, top = if (index == 0) 10f else 0f)
    }
    return cardBox(context, inner, if (compact) 16f else 20f)
}

/** 分组里的一行：标题 + 可选说明 + 右侧控件。 */
internal fun settingsRow(
    context: Context,
    title: String,
    description: String? = null,
    trailing: View? = null,
    onClick: (() -> Unit)? = null,
): LinearLayout {
    val left = context.column().apply {
        addView(context.textView(title, sizeSp = 15f))
        if (description != null) {
            addView(context.textView(description, sizeSp = 13f, color = context.menuPalette.muted).apply {
                setPadding(0, context.dp(3f), 0, 0)
            })
        }
    }
    return context.row().apply {
        addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (trailing != null) {
            addView(trailing, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = context.dp(12f)
            })
        }
        setPadding(0, context.dp(6f), 0, context.dp(6f))
        if (onClick != null) {
            isClickable = true
            setOnClickListener { onClick() }
        }
    }
}

/** 一行说明文字（次要色）。 */
internal fun rowDescription(context: Context, text: String, warn: Boolean = false): TextView =
    context.textView(text, sizeSp = 13f, color = if (warn) context.menuPalette.warn else context.menuPalette.muted).apply {
        setPadding(0, context.dp(4f), 0, context.dp(4f))
    }

/**
 * 开关行。安卓 4.1 的 Switch 控件长得比较旧，这里用自绘的「胶囊开关」保持一致外观。
 */
internal fun switchRow(
    context: Context,
    title: String,
    description: String? = null,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
): LinearLayout {
    val toggle = PillSwitchView(context).apply {
        isChecked = checked
        setOnCheckedChange { onChange(it) }
    }
    return settingsRow(context, title, description, toggle)
}

/**
 * 自绘胶囊开关：关是灰色空心，开是蓝色实心 + 白色圆点。
 * 用 [View] 手绘，避免老版本 Switch 的样式差异。
 */
internal class PillSwitchView(context: Context) : View(context) {
    var isChecked: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var listener: ((Boolean) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener {
            isChecked = !isChecked
            listener?.invoke(isChecked)
        }
    }

    fun setOnCheckedChange(l: (Boolean) -> Unit) {
        listener = l
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(context.dp(48f), context.dp(44f))
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val palette = context.menuPalette
        val h = context.dp(28f).toFloat()
        val w = width.toFloat()
        val r = h / 2f
        val saved = canvas.save()
        canvas.translate(0f, (height - h) / 2f)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        // 只有 RectF 版 drawRoundRect 是 API 1 就有的；float 版（和 Path.addRoundRect）要 API 21，
        // 安卓 4.1 上会 NoSuchMethodError。
        if (isChecked) {
            paint.color = palette.on
            canvas.drawRoundRect(rectF(0f, 0f, w, h), r, r, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(w - r, r, r - context.dp(3f), paint)
        } else {
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = context.dp(1.5f).toFloat()
            paint.color = palette.switchOff
            val inset = paint.strokeWidth / 2f
            canvas.drawRoundRect(rectF(inset, inset, w - inset, h - inset), r, r, paint)
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = palette.switchOff
            canvas.drawCircle(r, r, r - context.dp(4f), paint)
        }
        canvas.restoreToCount(saved)
    }
}

/** 复用一个 RectF 画圆角矩形（drawRoundRect 的 RectF 重载是 API 1 就有）。 */
private fun rectF(l: Float, t: Float, r: Float, b: Float): android.graphics.RectF =
    android.graphics.RectF(l, t, r, b)

/**
 * 分段选择（一排互斥选项）。
 *
 * 安卓 4.1 没有 Material 的 SegmentedButton，这里用一排 TextView 手写：
 * 选中的那个用主色底，其余透明。
 */
internal fun segmented(
    context: Context,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
): LinearLayout {
    val palette = context.menuPalette
    val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        background = context.roundedBackground(palette.segmentBackground, 10f)
        setPadding(context.dp(3f), context.dp(3f), context.dp(3f), context.dp(3f))
    }
    options.forEachIndexed { index, label ->
        val active = index == selected
        val cell = context.textView(label, sizeSp = 13f, color = if (active) palette.onText else palette.muted).apply {
            gravity = Gravity.CENTER
            setPadding(context.dp(10f), context.dp(7f), context.dp(10f), context.dp(7f))
            background = context.controlBackground(if (active) palette.on else palette.segmentBackground, 8f)
            isSelected = active
            isClickable = true
            isFocusable = true
            setOnClickListener { if (index != selected) onSelect(index) }
        }
        row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }
    return row
}

/** 连接码方框：一位一个框。 */
internal fun pinBoxes(context: Context, pin: String, boxDp: Float, gapDp: Float): LinearLayout {
    val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }
    pin.forEachIndexed { index, ch ->
        row.addView(context.textView(ch.toString(), sizeSp = 22f, bold = true).apply {
            gravity = Gravity.CENTER
            background = context.roundedBackground(context.menuPalette.pinBox, 8f)
        }, LinearLayout.LayoutParams(context.dp(boxDp), context.dp(boxDp)).apply {
            if (index > 0) leftMargin = context.dp(gapDp)
        })
    }
    return row
}

/** 整页纵向滚动容器。 */
internal fun scrollPage(context: Context, content: View): ScrollView =
    ScrollView(context).apply {
        isFillViewport = true
        setBackgroundColor(context.menuPalette.background)
        addView(content)
    }
