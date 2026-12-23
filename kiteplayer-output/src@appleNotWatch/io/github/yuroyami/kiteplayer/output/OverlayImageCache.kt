@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.PixelLayout
import io.github.yuroyami.kitecanvas.pixels.toCGImage
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease

/**
 * Overlay bitmaps as CGImages, rebuilt only when the overlay's content hash moves.
 *
 * The CPU fallbacks used to build one CGImage per overlay image on EVERY draw, so a cue held for a
 * second was built sixty times over. The Metal composer already keys its overlay textures the same
 * way, so this is that law for Core Graphics.
 *
 * Not thread-safe by design: each renderer's own worker owns its cache and is the only caller.
 */
internal class OverlayImageCache(
    /** Turns one bitmap into a CGImage the cache then owns. Null means the bitmap was refused. */
    build: (RgbaBitmap) -> CGImageRef?,
) {
    /** One image for each bitmap, kept while the overlay shows the same bitmap (#1378). */
    private val parts = OverlayParts<CGImageRef>(release = { CGImageRelease(it) }, build = build)
    private var key: Long = Long.MIN_VALUE
    private var images: List<CGImageRef?> = emptyList()

    /** The CGImages for [overlay], in its own image order. Every reference stays cache-owned. */
    fun imagesFor(overlay: SubtitleOverlay): List<CGImageRef?> {
        if (key == overlay.contentHash && images.size == overlay.images.size) return images
        images = parts.update(overlay.images)
        key = overlay.contentHash
        return images
    }

    /** Gives every held reference back. The renderer's close calls this once the worker is out. */
    fun release() {
        parts.clear()
        images = emptyList()
        key = Long.MIN_VALUE
    }
}

/**
 * An overlay bitmap as a CGImage that the caller owns. The pixels are premultiplied, which is what
 * Core Graphics blends. Null for an empty bitmap or one with fewer bytes than its size needs.
 */
internal fun overlayCgImage(bitmap: RgbaBitmap): CGImageRef? {
    // RgbaBitmap promises AT LEAST width * height * 4 bytes. The image copies only the rows it needs.
    if (bitmap.width <= 0 || bitmap.height <= 0 || bitmap.pixels.size < bitmap.width * bitmap.height * 4) return null
    return runCatching {
        PixelBuffer.ofBytes(bitmap.pixels, bitmap.width, bitmap.height, PixelLayout.RgbaBytes, AlphaKind.Premultiplied).toCGImage()
    }.getOrNull()
}
