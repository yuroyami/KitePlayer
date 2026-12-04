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

// Chunked so a large picture never hands apply() more arguments than an engine accepts.
@JsFun("(a) => { let s = ''; for (let i = 0; i < a.length; i += 8192) { s += String.fromCharCode.apply(null, a.subarray(i, Math.min(a.length, i + 8192))); } return s; }")
private external fun webLatin1Of(array: JsAny): String
