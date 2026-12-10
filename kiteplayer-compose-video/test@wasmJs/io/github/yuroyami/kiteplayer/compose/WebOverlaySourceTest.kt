@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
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
