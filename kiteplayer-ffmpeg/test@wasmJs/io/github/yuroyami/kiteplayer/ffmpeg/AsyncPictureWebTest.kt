@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.KiteFFmpegWeb
import io.github.yuroyami.kiteffmpeg.WebAsyncCodecArtifacts
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.ofBytes
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The async codec module draws a real picture (#568). The first picture of one clip is decoded
 * through the async runtime and through the page's blocking module, and both RGBA images must
 * match and must not be blank. Only the browser half runs it, where the page serves the modules.
 */
class AsyncPictureWebTest {

    @Test
    fun theAsyncPathDrawsThePictureTheBlockingPathDraws() = runTest(timeout = 3.minutes) {
        val setup = karmaMatrixConfig()?.split("\n")
        if (setup == null) {
            println("skipped: the async picture test runs only in the browser half, where the page serves the modules")
            return@runTest
        }
        val (module, media) = setup
        withContext(Dispatchers.Default) {
            KiteFFmpegWeb.load(module)
            val folder = module.substringBeforeLast('/')
            val runtime = KiteFFmpegWeb.loadAsyncRuntime(WebAsyncCodecArtifacts("$folder/kite-jspi.mjs", "$folder/kite-asyncify.mjs"))
            try {
                val bytes = checkNotNull(fetchBytes("$media/sync1080p30.mp4")) { "the page could not fetch sync1080p30.mp4" }
                val async = firstPicture(KiteFFmpegAsyncMediaBackend(runtime), bytes)
                val blocking = firstPicture(KiteFFmpegMediaBackend(), bytes)
                val length = rgbaLength(async)
                assertTrue(length == rgbaLength(blocking), "the two pictures differ in size: $length and ${rgbaLength(blocking)}")
                assertTrue(distinctValues(async) > 8, "the async picture is blank")
                val difference = meanDifference(async, blocking)
                println("async picture: $length bytes, mean difference from the blocking one $difference")
                assertTrue(difference < 1.0, "the async picture differs from the blocking one by $difference on average")
            } finally {
                runtime.close()
            }
        }
    }

    /** The alpha layer of a clip does not make its picture transparent. */
    @Test
    fun aClipWithAlphaIsDrawnWhole() = runTest(timeout = 3.minutes) {
        val module = karmaMatrixConfig()?.split("\n")?.first() ?: return@runTest println("skipped: runs only in the browser half")
        withContext(Dispatchers.Default) {
            KiteFFmpegWeb.load(module)
            val folder = module.substringBeforeLast('/')
            val runtime = KiteFFmpegWeb.loadAsyncRuntime(WebAsyncCodecArtifacts("$folder/kite-jspi.mjs", "$folder/kite-asyncify.mjs"))
            try {
                for (backend in listOf(KiteFFmpegAsyncMediaBackend(runtime), KiteFFmpegMediaBackend())) {
                    assertEquals(255, leastAlpha(firstPicture(backend, transparentClip())), "the least alpha from $backend")
                }
            } finally {
                runtime.close()
            }
        }
    }

    /** Pictures on the way to the target of a seek are decoded and not converted (#1315). */
    @Test
    fun aPictureBeforeTheTargetOfASeekHasNoPixels() = runTest(timeout = 3.minutes) {
        val setup = karmaMatrixConfig()?.split("\n")
        if (setup == null) {
            println("skipped: runs only in the browser half, where the page serves the modules")
            return@runTest
        }
        val (module, media) = setup
        withContext(Dispatchers.Default) {
            val folder = module.substringBeforeLast('/')
            val runtime = KiteFFmpegWeb.loadAsyncRuntime(WebAsyncCodecArtifacts("$folder/kite-jspi.mjs", "$folder/kite-asyncify.mjs"))
            try {
                val bytes = checkNotNull(fetchBytes("$media/sync1080p30.mp4")) { "the page could not fetch sync1080p30.mp4" }
                KiteFFmpegAsyncMediaBackend(runtime).open(MediaItem.from(MediaIo.ofBytes(bytes), "sync1080p30.mp4")).use { session ->
                    val source = session.source as KiteFFmpegSource
                    val stream = checkNotNull(source.firstVideo)
                    source.selectStreams(setOf(stream.index))
                    val decoder = checkNotNull(source.videoDecoderFactories().first().create(stream, HwdecPolicy.Off))
                    val pictures = mutableListOf<Pair<Long, Boolean>>()
                    var newestSkipped = Long.MIN_VALUE
                    suspend fun take(): Boolean {
                        val frame = decoder.receive() ?: return false
                        pictures += frame.pts.micros to (frame as AsyncWebVideoFrame).hasPicture
                        frame.close()
                        return true
                    }
                    try {
                        decoder.skipNonReferenceFrames(true)
                        var sent = 0
                        while (sent < 60) {
                            val packet = source.readPacket() ?: break
                            if (packet.streamIndex == stream.index) {
                                if (sent == 40) decoder.skipNonReferenceFrames(false)
                                while (!decoder.send(packet)) check(take()) { "the decoder took no packet and gave no picture" }
                                if (sent < 40) newestSkipped = maxOf(newestSkipped, packet.pts?.micros ?: Long.MIN_VALUE)
                                sent++
                                while (take()) Unit
                            }
                            packet.close()
                        }
                    } finally {
                        decoder.close()
                    }
                    assertTrue(pictures.any { it.first <= newestSkipped }, "no picture came out while skipping")
                    assertTrue(pictures.any { it.first > newestSkipped }, "no picture came out after it")
                    assertTrue(pictures.all { (at, shown) -> shown == (at > newestSkipped) }, "skipped to $newestSkipped: $pictures")
                }
            } finally {
                runtime.close()
            }
        }
    }

    /** The first picture of [bytes] through [backend], painted as RGBA into a new JavaScript array. */
    private suspend fun firstPicture(backend: MediaBackend, bytes: ByteArray): JsAny =
        backend.open(MediaItem.from(MediaIo.ofBytes(bytes), "sync1080p30.mp4")).use { session ->
            val source = session.source as KiteFFmpegSource
            val stream = checkNotNull(source.firstVideo) { "the clip has no video stream" }
            source.selectStreams(setOf(stream.index))
            val decoder = checkNotNull(source.videoDecoderFactories().first().create(stream, HwdecPolicy.Off)) {
                "the software decoder refused the clip"
            }
            try {
                val frame = checkNotNull(firstFrame(source, stream.index, decoder)) { "the clip gave no picture" }
                try {
                    val destination = newRgba(frame.size.width * frame.size.height * 4)
                    KiteFFmpegWebPainter().use { painter ->
                        check(painter.paint(frame, destination)) { "the painter refused a ${frame::class.simpleName}" }
                    }
                    destination
                } finally {
                    frame.close()
                }
            } finally {
                decoder.close()
            }
        }

    private suspend fun firstFrame(source: KiteFFmpegSource, streamIndex: Int, decoder: VideoDecoder): VideoFrame? {
        while (true) {
            val packet = source.readPacket() ?: return if (decoder.send(null)) decoder.receive() else null
            try {
                if (packet.streamIndex != streamIndex) continue
                if (!decoder.send(packet)) decoder.receive()?.let { return it }
            } finally {
                packet.close()
            }
            decoder.receive()?.let { return it }
        }
    }
}

private fun newRgba(length: Int): JsAny = js("new Uint8ClampedArray(length)")

private fun rgbaLength(array: JsAny): Int = js("array.length")

private fun distinctValues(array: JsAny): Int = js("new Set(array).size")

private fun meanDifference(a: JsAny, b: JsAny): Double =
    js("{ let sum = 0; for (let i = 0; i < a.length; i++) sum += Math.abs(a[i] - b[i]); return sum / a.length; }")

@JsFun("(rgba) => { let least = 255; for (let at = 3; at < rgba.length; at += 4) least = Math.min(least, rgba[at]); return least; }")
private external fun leastAlpha(rgba: JsAny): Int
