@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.subtitle

import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Pixels kept in a JavaScript array cross into Kotlin bytes unchanged when something reads them
 * (#898). Every value from 0 to 255 must survive, which a crossing that encodes text would break.
 */
class WebRgbaPixelsTest {

    @Test
    fun everyByteOfARampCrossesUnchanged() {
        val source = WebRgbaPixels(jsRamp(16 * 16 * 4))
        val bitmap = rgbaBitmapFromSource(16, 16, source)
        assertEquals(0, source.copies)
        assertContentEquals(ByteArray(16 * 16 * 4) { it.toByte() }, bitmap.pixels)
        assertEquals(1, source.copies)
    }

    /** Read as RGBA, coverage kept in JavaScript gives the bytes that coverage in Kotlin gives (#1378). */
    @Test
    fun coverageInJavaScriptReadsAsTheSamePixels() {
        val color = 0x80FF6633.toInt()
        val bitmap = rgbaBitmapFromSource(16, 16, WebCoverage(jsRamp(256), color))
        assertContentEquals(RgbaBitmap(16, 16, CoverageMask(ByteArray(256) { it.toByte() }, color)).pixels, bitmap.pixels)
    }
}

@JsFun("(n) => { const a = new Uint8Array(n); for (let i = 0; i < n; i++) a[i] = i & 255; return a; }")
private external fun jsRamp(size: Int): JsAny
