package io.github.gcbond.openhc.ui

import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertTrue

class MenuPaletteTest {
    @Test
    fun `normal text is legible on all menu surfaces`() {
        for ((name, palette) in listOf("dark" to MenuPalette.Dark, "light" to MenuPalette.Light)) {
            val pairs = mapOf(
                "title" to (palette.text to palette.background),
                "body" to (palette.body to palette.card),
                "subtitle" to (palette.muted to palette.card),
                "footer" to (palette.muted to palette.background),
                "warning" to (palette.warn to palette.card),
                "secondary action" to (palette.text to palette.button),
                "primary action and selected segments" to (palette.onText to palette.on),
                "unselected segments" to (palette.muted to palette.segmentBackground),
                "selected category" to (palette.text to palette.navSelected),
                "connection code" to (palette.text to palette.pinBox),
            )
            for ((role, pair) in pairs) {
                val (foreground, background) = pair
                val fg = luminance(foreground)
                val bg = luminance(background)
                val ratio = (maxOf(fg, bg) + 0.05) / (minOf(fg, bg) + 0.05)
                assertTrue(ratio >= 4.5, "$name $role contrast: $ratio")
            }
        }
    }

    private fun luminance(rgb: Int): Double {
        fun channel(shift: Int): Double {
            val s = ((rgb ushr shift) and 255) / 255.0
            return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
}
