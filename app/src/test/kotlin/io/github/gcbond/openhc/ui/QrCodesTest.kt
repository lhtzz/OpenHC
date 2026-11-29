package io.github.gcbond.openhc.ui

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.CharacterSetECI
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.encoder.Encoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 二维码编码：编出来的码再解回来，内容原样（不做 URL 编码），四周留了静区。测试数据是合成值。 */
class QrCodesTest {

    private val link = "hicar://car/connect?devicename=OpenHC-Test&mac=0A:1B:2C:3D:4E:5F&moduleid=000000&submoduleid=00&pin=013579&ability=6"

    @Test
    fun encodedLinkDecodesBackToTheSameText() {
        assertDecodes(link)
        assertDecodes(link.replace("OpenHC-Test", "OpenHC-车机"))
    }

    private fun assertDecodes(payload: String) {
        val matrix = QrCodes.encode(payload)
        assertEquals(matrix.width, matrix.height)
        // 每个模块放大成 4×4 个点再解，接近屏幕上的样子。
        val scale = 4
        val size = matrix.width * scale
        val pixels = IntArray(size * size) { i ->
            if (matrix.get((i % size) / scale, (i / size) / scale)) BLACK else WHITE
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(size, size, pixels)))
        val result = QRCodeReader().decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true))
        assertEquals(payload, result.text)
    }

    @Test
    fun quietZoneIsLeftAroundTheCode() {
        val margin = 2
        val matrix = QrCodes.encode(link, margin)
        for (i in 0 until matrix.width) {
            for (m in 0 until margin) {
                assertFalse(matrix.get(i, m), "上边")
                assertFalse(matrix.get(m, i), "左边")
                assertFalse(matrix.get(i, matrix.height - 1 - m), "下边")
                assertFalse(matrix.get(matrix.width - 1 - m, i), "右边")
            }
        }
        // 紧挨静区的是定位图形的黑边。
        assertTrue(matrix.get(margin, margin))
    }

    @Test
    fun qrEncoderDoesNotLinkToTheApi19CharsetClassOnApi16() {
        // 普通 JVM 永远有 StandardCharsets，所以仅回读二维码不能发现安卓 4.2.2 的静态初始化崩溃。
        for (type in listOf(QRCodeWriter::class.java, Encoder::class.java, CharacterSetECI::class.java)) {
            val path = "/${type.name.replace('.', '/')}.class"
            val bytecode = assertNotNull(type.getResourceAsStream(path), path).use { it.readBytes() }
            assertFalse("java/nio/charset/StandardCharsets" in bytecode.toString(Charsets.ISO_8859_1), path)
        }
    }

    @Test
    fun qrCacheHandlesLinkageFailureOnceAndAllowsNextPairing() {
        val errors = mutableListOf<Throwable>()
        var attempts = 0
        val failure = ExceptionInInitializerError(NoClassDefFoundError("synthetic missing class"))
        val cache = QrRenderCache(build = { payload, size ->
            attempts++
            if (payload == "first") throw failure
            size
        }, onFailure = errors::add)
        assertNull(cache.image("first", 180))
        assertNull(cache.image("first", 220))
        assertEquals(1, attempts)
        assertEquals(listOf<Throwable>(failure), errors)
        cache.clear()
        assertEquals(200, cache.image("second", 200))
        assertEquals(200, cache.image("second", 200))
        assertEquals(220, cache.image("second", 220))
        assertEquals(3, attempts)
    }

    private companion object {
        const val BLACK = -0x1000000
        const val WHITE = -1
    }
}
