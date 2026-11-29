package io.github.gcbond.openhc.ui

import android.app.Dialog
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.gcbond.openhc.R

/** 不用旧 Holo AlertDialog 的底部按钮栏；长日志只在剩余窗口高度内滚动。 */
internal fun showDiagnosticLogDialog(
    menu: MenuContext,
    logPath: String,
    readText: () -> String,
    onExport: () -> Unit,
    confirmClear: (onCleared: () -> Unit) -> Unit,
) {
    val dialog = Dialog(menu.platformContext)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val text = menu.textView(readText(), sizeSp = 11f).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        setPadding(menu.dp(8f), menu.dp(8f), menu.dp(8f), menu.dp(8f))
    }
    val scroll = ScrollView(menu).apply {
        background = menu.roundedBackground(menu.palette.card, 8f, menu.palette.divider)
        addView(text, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    val actions = menu.row().apply {
        fun addAction(label: Int, action: () -> Unit) {
            addView(actionButton(menu, menu.getString(label), action), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (childCount > 0) leftMargin = menu.dp(8f)
            })
        }
        addAction(R.string.settings_log_export, onExport)
        addAction(R.string.log_clear) {
            confirmClear {
                text.text = readText()
                scroll.scrollTo(0, 0)
            }
        }
        addAction(R.string.log_close) { dialog.dismiss() }
    }
    val page = menu.column().apply {
        val pad = menu.dp(12f)
        setPadding(pad, pad, pad, pad)
        setBackgroundColor(menu.palette.background)
        addBlock(pageTitle(menu, menu.getString(R.string.log_title), compact = true))
        addBlock(actions, top = 8f)
        addBlock(menu.textView(menu.getString(R.string.settings_log_path, logPath), sizeSp = 12f, color = menu.palette.muted), top = 8f)
        // 不给滚动区域一个由文本长度决定的最小高度，避免在旧车机上把窗口撑出屏幕。
        addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = menu.dp(8f) })
    }
    dialog.window?.setBackgroundDrawable(ColorDrawable(menu.palette.background))
    dialog.setContentView(page)
    dialog.show()
    dialog.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
}
