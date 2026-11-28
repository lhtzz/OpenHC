package io.github.gcbond.openhc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/** 装饰图标用旧版 Canvas 绘制，不使用 API 21 的矢量 Drawable。 */
internal enum class MenuGlyph { GEAR, BACK, CABLE, WIFI, PICTURE, POWER, AUDIO, KEYS, DOCUMENT, SUN, MOON }

internal class GlyphView(context: Context, private val glyph: MenuGlyph, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val oval = RectF()
    private val moon = if (glyph == MenuGlyph.MOON) Path().apply {
        moveTo(13.4f, 3.6f)
        cubicTo(4.8f, 2.6f, 1.9f, 12.3f, 6.8f, 17.5f)
        cubicTo(11.5f, 22.4f, 18.8f, 20.1f, 20.4f, 14.7f)
        cubicTo(14.7f, 16.4f, 9.7f, 9.2f, 13.4f, 3.6f)
        close()
    } else null

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val side = minOf(width, height).toFloat()
        val saved = canvas.save()
        canvas.translate((width - side) / 2f, (height - side) / 2f)
        canvas.scale(side / 24f, side / 24f)

        fun line(x: Float, y: Float, x2: Float, y2: Float) = canvas.drawLine(x, y, x2, y2, paint)
        fun arc(left: Float, top: Float, right: Float, bottom: Float, start: Float, sweep: Float) {
            oval.set(left, top, right, bottom)
            canvas.drawArc(oval, start, sweep, false, paint)
        }

        when (glyph) {
            MenuGlyph.GEAR -> {
                canvas.drawCircle(12f, 12f, 6.3f, paint)
                canvas.drawCircle(12f, 12f, 2.5f, paint)
                repeat(8) {
                    line(12f, 3f, 12f, 5.7f)
                    canvas.rotate(45f, 12f, 12f)
                }
            }
            MenuGlyph.BACK -> {
                line(5f, 12f, 20f, 12f)
                line(5f, 12f, 11f, 6f)
                line(5f, 12f, 11f, 18f)
            }
            MenuGlyph.CABLE -> {
                line(9f, 3f, 9f, 8f)
                line(15f, 3f, 15f, 8f)
                line(6f, 8f, 18f, 8f)
                line(7f, 8f, 7f, 11f)
                line(17f, 8f, 17f, 11f)
                arc(7f, 6f, 17f, 16f, 0f, 180f)
                line(12f, 16f, 12f, 21f)
            }
            MenuGlyph.WIFI -> {
                arc(-1f, 5f, 25f, 31f, 226f, 88f)
                arc(3.7f, 10f, 20.3f, 26.6f, 226f, 88f)
                arc(8.6f, 14.5f, 15.4f, 21.3f, 226f, 88f)
                canvas.drawCircle(12f, 19f, .8f, paint)
            }
            MenuGlyph.PICTURE -> {
                oval.set(3f, 4f, 21f, 16f)
                canvas.drawRoundRect(oval, 2f, 2f, paint)
                line(12f, 16f, 12f, 20f)
                line(8f, 20f, 16f, 20f)
            }
            MenuGlyph.POWER -> {
                arc(4f, 4f, 20f, 20f, -48f, 276f)
                line(12f, 3f, 12f, 12f)
            }
            MenuGlyph.AUDIO -> {
                line(4f, 9f, 8f, 9f)
                line(8f, 9f, 13f, 5f)
                line(13f, 5f, 13f, 19f)
                line(13f, 19f, 8f, 15f)
                line(8f, 15f, 4f, 15f)
                line(4f, 15f, 4f, 9f)
                arc(10f, 6f, 21f, 18f, -54f, 108f)
            }
            MenuGlyph.KEYS -> {
                canvas.drawCircle(12f, 12f, 8f, paint)
                line(4.5f, 10f, 12f, 12f)
                line(19.5f, 10f, 12f, 12f)
                line(12f, 12f, 12f, 20f)
            }
            MenuGlyph.DOCUMENT -> {
                oval.set(5f, 3f, 19f, 21f)
                canvas.drawRoundRect(oval, 2f, 2f, paint)
                line(8f, 8f, 16f, 8f)
                line(8f, 12f, 16f, 12f)
                line(8f, 16f, 16f, 16f)
            }
            MenuGlyph.SUN -> {
                canvas.drawCircle(12f, 12f, 4.3f, paint)
                repeat(8) {
                    line(12f, 2.4f, 12f, 4.4f)
                    canvas.rotate(45f, 12f, 12f)
                }
            }
            MenuGlyph.MOON -> moon?.let { canvas.drawPath(it, paint) }
        }
        canvas.restoreToCount(saved)
    }
}
