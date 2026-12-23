@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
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
import kotlin.test.assertTrue

/**
 * A typeset picture reaches the web canvas from its JavaScript array, with no copy through Kotlin
 * (#898), and the canvas shows the same pixels as for the same bytes in a Kotlin array.
 */
class WebCanvasOverlaySourceTest {

    private val width = 16
    private val height = 4

    /** Premultiplied pixels with every kind of alpha: clear, faint, half and opaque. */
    private val premultiplied = ByteArray(width * height * 4).also { bytes ->
        for (pixel in 0 until width * height) {
            val alpha = (pixel * 37 + 5) % 256
            for (channel in 0 until 3) bytes[pixel * 4 + channel] = ((pixel * 53 + channel * 90) % 256 * alpha / 255).toByte()
            bytes[pixel * 4 + 3] = alpha.toByte()
        }
    }

    /** What `putImageData` must get: each colour divided by its alpha, as the renderer did in Kotlin before. */
    private fun straight(bytes: ByteArray): List<Int> = List(bytes.size) { index ->
        val value = bytes[index].toInt() and 0xFF
        val alpha = bytes[index - index % 4 + 3].toInt() and 0xFF
        when {
            index % 4 == 3 || alpha == 255 -> value
            alpha == 0 -> 0
            else -> minOf(255, (value * 255 + alpha / 2) / alpha)
        }
    }

    @Test
    fun aTypesetPictureIsDrawnFromItsJavaScriptArray() {
        val installed = installPixelStageIfMissing()
        try {
            // Every kind of coverage in one half transparent colour, as itself and as its pixels (#1378).
            val coverage = WebCoverage(jsCopyOf(ByteArray(width * height) { (it * 37 + 5).toByte() }), 0x90F08020.toInt())
            val covered = RgbaBitmap(width, height, rgbaBitmapFromSource(width, height, coverage).pixels)
            val copiesBefore = coverage.copies
            val source = WebRgbaPixels(jsCopyOf(premultiplied))
            val canvas = recordingCanvas()
            val renderer = WebCanvasVideoRenderer(canvas) { _, destination ->
                jsFillOpaque(destination)
                true
            }
            try {
                renderer.setViewport(64, 32, 1f)
                val overlay = SubtitleOverlay(
                    images = listOf(
                        OverlayImage(0, 0, RgbaBitmap(width, height, premultiplied.copyOf())),
                        OverlayImage(0, 8, rgbaBitmapFromSource(width, height, source)),
                        OverlayImage(16, 0, covered),
                        OverlayImage(16, 8, rgbaBitmapFromSource(width, height, coverage)),
                    ),
                    viewportWidth = 64,
                    viewportHeight = 32,
                    contentHash = 1L,
                )
                val drawn = runNow {
                    renderer.setOverlay(overlay)
                    renderer.present(Frame(), 0L)
                }
                assertTrue(drawn, "the renderer refused the picture")
                assertEquals(0, source.copies, "the canvas built the Kotlin pixels of a typeset picture")
                val draws = drawCount(canvas)
                val fromArray = readBack(canvas, draws - 4, width * height * 4)
                val fromSource = readBack(canvas, draws - 3, width * height * 4)
                assertEquals(copiesBefore, coverage.copies, "the canvas built the Kotlin pixels of coverage")
                assertEquals(readBack(canvas, draws - 2, width * height * 4), readBack(canvas, draws - 1, width * height * 4))
                assertEquals(fromArray, fromSource, "the two paths drew different pixels")
                // Node's stage keeps the bytes as written; a browser canvas may round faint pixels.
                if (installed) assertEquals(straight(premultiplied), fromSource)
            } finally {
                renderer.close()
            }
        } finally {
            if (installed) removePixelStage()
        }
    }

    private class Frame : VideoFrame {
        override val size: VideoSize = VideoSize(64, 32)
        override val pts: Pts = Pts(0)
        override val duration: Pts? = null
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Yuv420p
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo()
        override val hardwareSurface: HwSurfaceKind? = null
        override val generation: Generation = Generation(0)
        override fun close() = Unit
    }

    private fun jsCopyOf(bytes: ByteArray): JsAny {
        val array = jsBytes(bytes.size)
        bytes.forEachIndexed { index, value -> jsSet(array, index, value.toInt() and 0xFF) }
        return array
    }

    private fun readBack(canvas: JsAny, draw: Int, size: Int): List<Int> {
        val pixels = drawPixels(canvas, draw)
        return List(size) { jsGet(pixels, it) }
    }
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

@JsFun("(d) => { for (let i = 0; i < d.length; i += 4) { d[i] = 10; d[i + 1] = 20; d[i + 2] = 30; d[i + 3] = 255; } }")
private external fun jsFillOpaque(destination: JsAny)

/** A canvas whose 2d context records the source of each `drawImage`. */
@JsFun(
    """() => {
      const canvas = { width: 300, height: 150, draws: [] };
      const ctx = {
        setTransform() {}, translate() {}, rotate() {}, scale() {},
        clearRect() { canvas.draws = []; },
        putImageData() {},
        createImageData: (w, h) => ({ data: new Uint8ClampedArray(w * h * 4) }),
        drawImage(image) { canvas.draws.push(image); },
      };
      canvas.getContext = () => ctx;
      return canvas;
    }""",
)
private external fun recordingCanvas(): JsAny

@JsFun("(c) => c.draws.length")
private external fun drawCount(canvas: JsAny): Int

/** The pixels of a drawn image: the node stage keeps them, and a browser canvas is read back. */
@JsFun("(c, i) => { const im = c.draws[i]; return im.pixels || im.getContext('2d').getImageData(0, 0, im.width, im.height).data; }")
private external fun drawPixels(canvas: JsAny, index: Int): JsAny

@JsFun(
    """() => {
      if (typeof OffscreenCanvas !== 'undefined') return false;
      globalThis.OffscreenCanvas = class {
        constructor(w, h) { this.width = w; this.height = h; this.pixels = null; }
        getContext() {
          const self = this;
          return {
            putImageData(image) { self.pixels = image.data; },
            createImageData: (w, h) => ({ data: new Uint8ClampedArray(w * h * 4) }),
          };
        }
      };
      return true;
    }""",
)
private external fun installPixelStageIfMissing(): Boolean

@JsFun("() => { delete globalThis.OffscreenCanvas; }")
private external fun removePixelStage()
