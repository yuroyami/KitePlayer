@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.output

import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The overlay is premultiplied and an `ImageData` holds straight alpha, so the JavaScript loop of
 * the web canvas renderer divides the colours by their alpha before `putImageData` (#607). Without
 * that, a white edge at half alpha drew at a quarter of its light.
 */
class WebOverlayAlphaTest {

    private fun straight(vararg premultiplied: Int): List<Int> {
        val source = jsBytes(premultiplied.size)
        premultiplied.forEachIndexed { index, value -> jsSet(source, index, value) }
        val destination = jsBytes(premultiplied.size)
        webStraightAlphaInto(source, destination)
        return List(premultiplied.size) { jsGet(destination, it) }
    }

    @Test
    fun aHalfTransparentWhiteEdgeIsWhiteAtHalfAlpha() {
        assertEquals(listOf(255, 255, 255, 128), straight(128, 128, 128, 128))
    }

    @Test
    fun aHalfTransparentYellowBoxKeepsItsColour() {
        assertEquals(listOf(255, 255, 0, 128), straight(128, 128, 0, 128))
        assertEquals(listOf(128, 64, 0, 128), straight(64, 32, 0, 128))
    }

    @Test
    fun opaqueAndClearPixelsAreUnchanged() {
        assertEquals(listOf(12, 200, 255, 255), straight(12, 200, 255, 255))
        assertEquals(listOf(0, 0, 0, 0), straight(0, 0, 0, 0))
    }

    @Test
    fun aColourPastItsAlphaIsHeldAtFullScale() {
        // Not a valid premultiplied pixel, but a rasterizer's rounding can come near it.
        assertEquals(listOf(255, 0, 0, 10), straight(11, 0, 0, 10))
    }

    @Test
    fun everyByteOfAnOpaqueRampCrossesUnchanged() {
        val ramp = IntArray(256 * 4) { if (it % 4 == 3) 255 else (it / 4) }
        assertEquals(ramp.toList(), straight(*ramp))
    }
}

@JsFun("(n) => new Uint8Array(n)")
private external fun jsBytes(size: Int): JsAny

@JsFun("(a, i, v) => { a[i] = v; }")
private external fun jsSet(array: JsAny, index: Int, value: Int)

@JsFun("(a, i) => a[i]")
private external fun jsGet(array: JsAny, index: Int): Int
