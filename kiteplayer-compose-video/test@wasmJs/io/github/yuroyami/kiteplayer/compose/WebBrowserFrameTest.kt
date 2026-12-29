@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoAdjustments
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.output.browserVideoFrame
import io.github.yuroyami.kiteplayer.output.webCodecsDecoderFactory
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The Compose web renderer draws the browser's own decoder's frames (#642). A clip is encoded to AV1
 * by the browser itself, decoded by the decoder the renderer offers, staged with the browser
 * `VideoFrame` as its pixels, and drawn by [WebGlVideoPass], which hands that frame to
 * `texImage2D`. The picture read back from the GPU is the colour encoded. Each browser frame is
 * closed once the next picture replaces it, and the last when the renderer closes.
 *
 * Node has no WebCodecs and no WebGL, so it skips this.
 */
class WebBrowserFrameTest {

    @Test
    fun theRendererOffersTheBrowserDecoderAndDrawsItsFramesThroughTheTexture() = runTest(timeout = 2.minutes) {
        val factory = webCodecsDecoderFactory()
        if (factory == null || !canEncodeAv1().await<JsString>().toString().equals("yes")) {
            println("skipped: no WebCodecs AV1 here")
            return@runTest
        }
        val renderer = WebKiteVideoRenderer(WebFramePaint(paint = { _, _ -> fail("a browser frame was sent to the codec's converter") }))
        assertEquals(listOf("WebCodecs"), renderer.videoDecoderFactories().map { it.name })
        assertTrue(HwSurfaceKind.WebVideoFrame in renderer.supportedHardwareSurfaces())

        val frames = withContext(Dispatchers.Default) { decodeAll(factory.create(stream(), HwdecPolicy.Auto)) }
        assertTrue(frames.size >= 3, "the browser decoded ${frames.size} frames of 6")

        val first = frames[0]
        val firstBrowser = assertNotNull(first.browserVideoFrame())
        assertTrue(renderer.present(first, 0))
        val staged = assertNotNull(renderer.stage())
        assertTrue(isVideoFrame(staged.pixels), "the staged picture is not the browser frame")
        assertEquals(VideoSize(WIDTH, HEIGHT), staged.size)

        val drawn = draw(staged)
        val centre = drawn[(HEIGHT / 2) * WIDTH + WIDTH / 2]
        val red = (centre ushr 16) and 255
        val green = (centre ushr 8) and 255
        val blue = centre and 255
        assertTrue(abs(red - 0xc0) < 24 && abs(green - 0x40) < 24 && abs(blue - 0x20) < 24, "the texture shows ${centre.toUInt().toString(16)}")
        assertTrue(!bfIsClosed(firstBrowser), "the staged picture's frame was closed while it is shown")

        val sample = assertNotNull(renderer.sampleShown(4, 2)).rgba
        assertEquals(4 * 2 * 4, sample.size)
        for ((channel, value) in listOf(0xc0, 0x40, 0x20).withIndex()) {
            assertTrue(abs((sample[channel].toInt() and 0xFF) - value) < 24, "channel $channel of the small copy is ${sample[channel]}")
        }

        val second = frames[1]
        val secondBrowser = assertNotNull(second.browserVideoFrame())
        assertTrue(renderer.present(second, 0))
        assertNotNull(renderer.stage())
        assertTrue(bfIsClosed(firstBrowser), "the frame the next picture replaced was left open")

        val third = frames[2]
        val thirdBrowser = assertNotNull(third.browserVideoFrame())
        assertTrue(renderer.present(third, 0))
        renderer.close()
        assertTrue(bfIsClosed(secondBrowser) && bfIsClosed(thirdBrowser), "a close left a browser frame open")
        frames.drop(3).forEach { it.close() }
    }

    private suspend fun decodeAll(decoder: io.github.yuroyami.kiteplayer.spi.VideoDecoder?): List<VideoFrame> {
        val made = assertNotNull(decoder, "the browser's decoder refused an AV1 stream it can encode")
        val chunks = encodeAv1(WIDTH, HEIGHT, COUNT).await<JsAny>()
        val out = mutableListOf<VideoFrame>()
        try {
            for (i in 0 until COUNT) {
                val packet = BytesPacket(chunkBytes(chunks, i), chunkKey(chunks, i), Pts(i * 33_333L))
                while (!made.send(packet)) {
                    made.receive()?.let { out += it } ?: delay(5)
                }
            }
            while (!made.send(null)) made.receive()?.let { out += it } ?: delay(5)
            withTimeout(20.seconds) {
                while (!made.isDrained) made.receive()?.let { out += it } ?: delay(5)
            }
        } finally {
            made.close()
        }
        return out
    }

    private fun draw(picture: WebStagedPicture): IntArray {
        val gl = bfGlContext(WIDTH, HEIGHT) ?: fail("this browser gives no WebGL2 context")
        val pass = WebGlVideoPass(gl)
        try {
            pass.failure?.let { fail("the web pass could not start: $it") }
            pass.draw(WIDTH, HEIGHT, picture, null, WebLook(VideoScale.Fit, VideoTransform.Identity, VideoAdjustments.Identity, 0))
            val read = bfGlRead(gl, WIDTH, HEIGHT)
            return IntArray(WIDTH * HEIGHT) { bfGlPixel(read, it) }
        } finally {
            pass.release()
            bfGlDone(gl)
        }
    }

    private fun stream() = PlayerStreamInfo(
        index = 0,
        kind = TrackKind.Video,
        codec = "av1",
        videoSize = VideoSize(WIDTH, HEIGHT),
        // An av1C record for profile 0, level 3.0, main tier, 8 bits: what the encoder makes.
        codecExtradata = byteArrayOf(0x81.toByte(), 0x04, 0x0c, 0x00),
    )

    private class BytesPacket(private val bytes: ByteArray, override val isKeyframe: Boolean, override val pts: Pts) : PlayerPacket {
        override val streamIndex: Int = 0
        override val dts: Pts? = pts
        override val duration: Pts? = Pts(33_333)
        override val sizeBytes: Int = bytes.size
        override fun copyBytes(): ByteArray = bytes.copyOf()
        override val bytePosition: Long? = null
        override fun close() = Unit
    }

    private companion object {
        const val WIDTH = 64
        const val HEIGHT = 36
        const val COUNT = 6
    }
}



private fun chunkBytes(chunks: JsAny, index: Int): ByteArray {
    val packed = chunkLatin1(chunks, index)
    return ByteArray(packed.length) { packed[it].code.toByte() }
}

@JsFun(
    """() => (typeof VideoEncoder === 'undefined') ? Promise.resolve('no')
      : VideoEncoder.isConfigSupported({ codec: 'av01.0.04M.08', width: 64, height: 36, bitrate: 200000 })
          .then(r => r.supported ? 'yes' : 'no', () => 'no')""",
)
private external fun canEncodeAv1(): Promise<JsString>

/** [count] frames of one solid colour, encoded to AV1 by the browser: each chunk's type and bytes. */
@JsFun(
    """async (w, h, count) => {
      const chunks = [];
      const encoder = new VideoEncoder({
        output: (chunk) => { const b = new Uint8Array(chunk.byteLength); chunk.copyTo(b); chunks.push({ key: chunk.type === 'key', bytes: b }); },
        error: () => {},
      });
      encoder.configure({ codec: 'av01.0.04M.08', width: w, height: h, bitrate: 200000, framerate: 30 });
      const canvas = new OffscreenCanvas(w, h);
      const g = canvas.getContext('2d');
      for (let i = 0; i < count; i++) {
        g.fillStyle = '#c04020';
        g.fillRect(0, 0, w, h);
        const frame = new VideoFrame(canvas, { timestamp: i * 33333 });
        encoder.encode(frame, { keyFrame: i === 0 });
        frame.close();
      }
      await encoder.flush();
      encoder.close();
      return chunks;
    }""",
)
private external fun encodeAv1(width: Int, height: Int, count: Int): Promise<JsAny>

@JsFun("(c, i) => { const b = c[i].bytes; let s = ''; for (let j = 0; j < b.length; j++) s += String.fromCharCode(b[j]); return s; }")
private external fun chunkLatin1(chunks: JsAny, index: Int): String

@JsFun("(c, i) => c[i].key")
private external fun chunkKey(chunks: JsAny, index: Int): Boolean

@JsFun("(p) => typeof VideoFrame !== 'undefined' && p instanceof VideoFrame")
private external fun isVideoFrame(pixels: JsAny): Boolean

@JsFun("(f) => f.format === null")
private external fun bfIsClosed(frame: JsAny): Boolean

@JsFun(
    """(w, h) => {
      if (typeof OffscreenCanvas === 'undefined') return null;
      return new OffscreenCanvas(w, h).getContext('webgl2', { antialias: false, premultipliedAlpha: true }) || null;
    }""",
)
private external fun bfGlContext(width: Int, height: Int): JsAny?

@JsFun(
    """(gl, w, h) => {
      const pixels = new Uint8Array(w * h * 4);
      gl.bindFramebuffer(gl.FRAMEBUFFER, null);
      gl.readPixels(0, 0, w, h, gl.RGBA, gl.UNSIGNED_BYTE, pixels);
      return pixels;
    }""",
)
private external fun bfGlRead(gl: JsAny, width: Int, height: Int): JsAny

@JsFun("(p, i) => ((p[i * 4 + 3] << 24) | (p[i * 4] << 16) | (p[i * 4 + 1] << 8) | p[i * 4 + 2]) | 0")
private external fun bfGlPixel(pixels: JsAny, index: Int): Int

@JsFun("(gl) => { const lose = gl.getExtension('WEBGL_lose_context'); if (lose) lose.loseContext(); }")
private external fun bfGlDone(gl: JsAny)
