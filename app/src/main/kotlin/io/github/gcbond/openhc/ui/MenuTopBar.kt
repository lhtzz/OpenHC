package io.github.gcbond.openhc.ui

import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.github.gcbond.openhc.R

/** 和上游一样：宽屏切换器居中，较窄时让给标题；极窄时放在顶栏的第二行。 */
internal fun menuTopBar(menu: MenuContext, layout: MenuLayout, start: View, end: View?, onThemeChanged: (Boolean) -> Unit): View {
    val toggle = themeToggle(menu, layout.compact, onThemeChanged)
    fun inline(includeToggle: Boolean): View = menu.row().apply {
        addView(FrameLayout(menu).apply {
            addView(start, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.LEFT or Gravity.CENTER_VERTICAL))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (includeToggle) {
            addView(toggle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = menu.dp(6f) })
        }
        end?.let { addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = menu.dp(6f) }) }
    }

    return when (layout.themePlacement) {
        ThemePlacement.CENTER -> FrameLayout(menu).apply {
            addView(start, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.LEFT or Gravity.CENTER_VERTICAL))
            addView(toggle, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            end?.let { addView(it, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.RIGHT or Gravity.CENTER_VERTICAL)) }
        }
        ThemePlacement.INLINE -> inline(includeToggle = true)
        ThemePlacement.SECOND_ROW -> menu.column().apply {
            addBlock(inline(includeToggle = false))
            addBlock(FrameLayout(menu).apply {
                addView(toggle, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            }, top = 6f)
        }
    }
}

private fun themeToggle(menu: MenuContext, compact: Boolean, onThemeChanged: (Boolean) -> Unit): View = menu.row().apply {
    val palette = menu.palette
    val inset = menu.dp(4f)
    setPadding(inset, inset, inset, inset)
    background = menu.roundedBackground(palette.card, 28f, palette.divider)
    for (light in listOf(true, false)) {
        val selected = light == menu.light
        val icon = if (light) MenuGlyph.SUN else MenuGlyph.MOON
        val tint = when {
            !selected -> palette.muted
            light -> 0xFF8F5100.toInt()
            else -> 0xFFFFD27A.toInt()
        }
        val choice = FrameLayout(menu).apply {
            isSelected = selected
            isFocusable = true
            contentDescription = menu.getString(if (light) R.string.settings_menu_theme_light else R.string.settings_menu_theme_dark)
            background = menu.controlBackground(if (selected) palette.button else palette.card, 22f)
            addView(GlyphView(menu, icon, tint), FrameLayout.LayoutParams(menu.dp(22f), menu.dp(22f), Gravity.CENTER))
            setOnClickListener { if (!selected) onThemeChanged(light) }
        }
        addView(choice, LinearLayout.LayoutParams(menu.dp(if (compact) 44f else 50f), menu.dp(44f)).apply {
            if (!light) leftMargin = inset
        })
    }
}
