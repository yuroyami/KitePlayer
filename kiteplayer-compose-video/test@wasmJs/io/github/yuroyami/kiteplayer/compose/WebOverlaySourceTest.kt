@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import io.github.yuroyami.kiteplayer.VideoAdjustments
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.WebCoverage
import io.github.yuroyami.kiteplayer.subtitle.WebRgbaPixels
import io.github.yuroyami.kiteplayer.subtitle.rgbaBitmapFromSource
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A typeset picture reaches the Compose renderer's texture as its own JavaScript array, with no
 * copy through Kotlin (#898), and holds the same premultiplied bytes as the same picture handed
 * over as a Kotlin array.
 */
class WebOverlaySourceTest {

    @Test
    fun aTypesetPictureKeepsItsJavaScriptArray() {
        val width = 16
        val height = 4
        // Every byte value, so a crossing that encodes text would show.
        val bytes = ByteArray(width * height * 4) { (it * 7).toByte() }
        val array = jsCopyOf(bytes)
        val source = WebRgbaPixels(array)
        val renderer = WebKiteVideoRenderer(WebFramePaint(paint = { _, _ -> false }))
        try {
            runNow {
                renderer.setOverlay(
                    SubtitleOverlay(
                        images = listOf(
                            OverlayImage(0, 0, RgbaBitmap(width, height, bytes.copyOf())),
                            OverlayImage(0, 8, rgbaBitmapFromSource(width, height, source)),
                        ),
                        viewportWidth = 64,
                        viewportHeight = 32,
                        contentHash = 1L,
                    ),
                )
            }
            val items = assertNotNull(renderer.overlay, "the renderer kept no overlay").items
            assertEquals(2, items.size)
            assertEquals(0, source.copies, "the renderer built the Kotlin pixels of a typeset picture")
            assertTrue(jsSame(array, items[1].pixels), "the typeset picture's array was replaced by a copy")
            assertEquals(List(bytes.size) { bytes[it].toInt() and 0xFF }, readBack(items[0].pixels, bytes.size))
            assertEquals(readBack(items[0].pixels, bytes.size), readBack(items[1].pixels, bytes.size))
        } finally {
            renderer.close()
        }
    }

    /** An image of one colour reaches the texture as its coverage, with the colour beside it (#1378). */
    @Test
    fun coverageStaysCoverage() {
        val array = jsCopyOf(ByteArray(16 * 4) { it.toByte() })
        val source = WebCoverage(array, 0x80FF6633.toInt())
        val renderer = WebKiteVideoRenderer(WebFramePaint(paint = { _, _ -> false }))
        try {
            runNow { renderer.setOverlay(SubtitleOverlay(listOf(OverlayImage(0, 0, rgbaBitmapFromSource(16, 4, source))), 64, 32, 1L)) }
            val item = assertNotNull(renderer.overlay, "the renderer kept no overlay").items.single()
            assertTrue(jsSame(array, item.pixels), "the coverage was replaced by a copy")
            assertEquals(0x80FF6633.toInt(), item.tint)
            assertEquals(0, source.copies)
        } finally {
            renderer.close()
        }
    }

    /**
     * WebGL draws coverage and its colour as the same image in RGBA, within two steps of rounding
     * (#1378). The rows are 15 pixels long, because a texture's rows start on 4 bytes unless told not to.
     */
    @Test
    fun coverageIsDrawnInItsColour() {
        val coverage = WebCoverage(jsCopyOf(ByteArray(15 * 16) { (it + 10).toByte() }), 0xC0F08020.toInt())
        val pixels = rgbaBitmapFromSource(15, 16, coverage).pixels
        val drawn = listOf(
            WebOverlay.Item(0, 0, 15, 16, coverage.array, coverage.color),
            WebOverlay.Item(0, 0, 15, 16, jsCopyOf(pixels)),
        ).map { item ->
            val gl = assertNotNull(glContext(15, 16), "this browser gives no WebGL2 context")
            val pass = WebGlVideoPass(gl)
            try {
                assertEquals(null, pass.failure)
                val look = WebLook(VideoScale.Fit, VideoTransform.Identity, VideoAdjustments.Identity, 0, null)
                pass.draw(15, 16, null, WebOverlay(1L, listOf(item), 15, 16), look)
                val read = glRead(gl, 15, 16)
                IntArray(15 * 16) { glPixel(read, it) }
            } finally {
                pass.release()
                glDone(gl)
            }
        }
        assertTrue(drawn[1].distinct().size > 100, "the image drew nothing")
        for (at in drawn[0].indices) for (shift in 0..24 step 8) {
            val difference = (drawn[0][at] ushr shift and 0xFF) - (drawn[1][at] ushr shift and 0xFF)
            assertTrue(difference in -2..2, "pixel $at, channel $shift differs by $difference")
        }
    }

    private fun jsCopyOf(bytes: ByteArray): JsAny {
        val array = jsBytes(bytes.size)
        bytes.forEachIndexed { index, value -> jsSet(array, index, value.toInt() and 0xFF) }
        return array
    }

    private fun readBack(array: JsAny, size: Int): List<Int> = List(size) { jsGet(array, it) }
}

private fun <T> runNow(block: suspend () -> T): T {
    var outcome: Result<T>? = null
    block.startCoroutine(Continuation(EmptyCoroutineContext) { outcome = it })
    return checkNotNull(outcome) { "the call suspended, and this test cannot wait for it" }.getOrThrow()
}

@JsFun("(n) => new Uint8Array(n)")
private external fun jsBytes(size: Int): JsAny

@JsFun("(a, i, v) => { a[i] = v; }")
private external fun jsSet(array: JsAny, index: Int, value: Int)

@JsFun("(a, i) => a[i]")
private external fun jsGet(array: JsAny, index: Int): Int

@JsFun("(a, b) => a === b")
private external fun jsSame(a: JsAny, b: JsAny): Boolean
