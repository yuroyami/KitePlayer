@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.subtitle

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.js.JsAny

/**
 * Overlay pixels that stay in JavaScript: a `Uint8Array` of premultiplied RGBA8888 (#898).
 *
 * The web renderers read [array] directly and never build `RgbaBitmap.pixels`, so a changed
 * picture does not cross the Kotlin heap. [array] must be a copy, never a view of a module's
 * memory: the next render reuses that memory, and a view goes stale when the memory grows.
 */
@KitePlayerInternalApi
public class WebRgbaPixels(public val array: JsAny) : RgbaPixelSource {

    /** How many times [copyInto] ran, so a test can prove that a renderer never asked for a copy. */
    public var copies: Int = 0
        private set

    /** The one crossing into Kotlin bytes, for a reader of `RgbaBitmap.pixels`: one Latin-1 string. */
    override fun copyInto(destination: ByteArray, destinationOffset: Int) {
        copies++
        val packed = webLatin1Of(array)
        for (index in 0 until packed.length) destination[destinationOffset + index] = packed[index].code.toByte()
    }
}

/**
 * The one colour of an overlay image and a `Uint8Array` with the coverage of each pixel, both kept in
 * JavaScript: `CoverageMask` for the web (#1378). [array] must be a copy, as for [WebRgbaPixels].
 */
@KitePlayerInternalApi
public class WebCoverage(
    public val array: JsAny,
    /** The colour as `0xAARRGGBB`, straight. */
    public val color: Int,
) : RgbaPixelSource {

    /** How many times [copyInto] ran, so a test can prove that a renderer never asked for a copy. */
    public var copies: Int = 0
        private set

    override fun copyInto(destination: ByteArray, destinationOffset: Int) {
        copies++
        val palette = coveragePalette(color)
        val packed = webLatin1Of(array)
        for (index in 0 until packed.length) {
            val from = packed[index].code * 4
            palette.copyInto(destination, destinationOffset + index * 4, from, from + 4)
        }
    }

    /** `coveragePalette` of [color] as a `Uint8Array`. */
    public fun palette(): JsAny =
        webBytesOfLatin1(coveragePalette(color).joinToString("") { (it.toInt() and 0xFF).toChar().toString() })
}

@JsFun("(s) => { const a = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) a[i] = s.charCodeAt(i); return a; }")
private external fun webBytesOfLatin1(packed: String): JsAny

// Chunked so a large picture never hands apply() more arguments than an engine accepts.
@JsFun("(a) => { let s = ''; for (let i = 0; i < a.length; i += 8192) { s += String.fromCharCode.apply(null, a.subarray(i, Math.min(a.length, i + 8192))); } return s; }")
private external fun webLatin1Of(array: JsAny): String
