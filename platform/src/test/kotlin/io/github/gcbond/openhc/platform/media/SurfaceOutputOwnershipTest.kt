package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SurfaceOutputOwnershipTest {
    @Test
    fun stalePageCannotClearTheNewPagesSurface() {
        val slot = SurfaceOutputOwnership()
        val old = Any()
        val current = Any()
        assertTrue(slot.accepts(old, hasSurface = true))
        assertTrue(slot.accepts(current, hasSurface = true))
        assertFalse(slot.accepts(old, hasSurface = false))
        assertTrue(slot.accepts(current, hasSurface = false))
        assertFalse(slot.accepts(current, hasSurface = false))
    }

    @Test
    fun pageCanRestoreItsSurfaceAfterActualBackgrounding() {
        val slot = SurfaceOutputOwnership()
        val page = Any()
        assertFalse(slot.accepts(page, hasSurface = false))
        assertTrue(slot.accepts(page, hasSurface = true))
        assertTrue(slot.accepts(page, hasSurface = false))
        assertTrue(slot.accepts(page, hasSurface = true))
        assertFalse(slot.accepts(Any(), hasSurface = false))
        assertTrue(slot.accepts(page, hasSurface = false))
    }
}
