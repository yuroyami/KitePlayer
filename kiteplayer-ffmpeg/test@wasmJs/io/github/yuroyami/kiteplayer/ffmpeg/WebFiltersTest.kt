package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.KiteFFmpegWeb
import io.github.yuroyami.kiteffmpeg.WebAsyncCodecArtifacts
import io.github.yuroyami.kiteplayer.DeinterlacePolicy
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/** The filter chains of an item on the web: the module of `KiteFFmpegWeb.load` runs them, the async one refuses them. */
class WebFiltersTest {

    @Test
    fun aVideoFilterAndTheDeinterlacerRun() = runTest(timeout = 3.minutes) {
        val setup = karmaMatrixConfig()?.split("\n") ?: return@runTest println("skipped: runs only in the browser half")
        val (module, media) = setup
        withContext(Dispatchers.Default) {
            KiteFFmpegWeb.load(module)
            val bytes = checkNotNull(fetchBytes("$media/sync1080p30.mp4")) { "the page could not fetch sync1080p30.mp4" }
            val item = MediaItem.from(MediaIo.ofBytes(bytes), "sync1080p30.mp4").copy(videoFilter = "scale=64:36")
            KiteFFmpegMediaBackend().open(item).use { session ->
                val source = session.source as KiteFFmpegSource
                val warnings = mutableListOf<PlaybackWarning>()
                source.onWarning = { warnings += it }
                val stream = checkNotNull(source.firstVideo)
                source.selectStreams(setOf(stream.index))
                val decoder = checkNotNull(source.videoDecoderFactories().first().create(stream, HwdecPolicy.Off, DeinterlacePolicy.Always))
                try {
                    var size: Pair<Int, Int>? = null
                    while (size == null) {
                        val packet = checkNotNull(source.readPacket()) { "the clip gave no picture" }
                        decoder.send(packet)
                        packet.close()
                        decoder.receive()?.use { size = it.size.width to it.size.height }
                    }
                    assertEquals(64 to 36, size)
                    assertEquals(emptyList(), warnings)
                } finally {
                    decoder.close()
                }
            }
        }
    }

    @Test
    fun anAudioFilterRuns() = runTest(timeout = 3.minutes) {
        val setup = karmaMatrixConfig()?.split("\n") ?: return@runTest println("skipped: runs only in the browser half")
        val (module, media) = setup
        withContext(Dispatchers.Default) {
            KiteFFmpegWeb.load(module)
            val bytes = checkNotNull(fetchBytes("$media/sync1080p30.mp4")) { "the page could not fetch sync1080p30.mp4" }
            val item = MediaItem.from(MediaIo.ofBytes(bytes), "sync1080p30.mp4").copy(audioFilter = "aresample=8000")
            KiteFFmpegMediaBackend().open(item).use { session ->
                val source = session.source as KiteFFmpegSource
                val stream = checkNotNull(source.firstAudio)
                source.selectStreams(setOf(stream.index))
                val decoder = checkNotNull(source.audioDecoderFactories().first().create(stream))
                try {
                    var rate: Int? = null
                    while (rate == null) {
                        val packet = checkNotNull(source.readPacket()) { "the clip gave no sound" }
                        decoder.send(packet)
                        packet.close()
                        decoder.receive()?.use { rate = it.format.sampleRate }
                    }
                    assertEquals(8000, rate)
                } finally {
                    decoder.close()
                }
            }
        }
    }

    @Test
    fun theAsyncModuleRefusesAFilter() = runTest(timeout = 3.minutes) {
        val setup = karmaMatrixConfig()?.split("\n") ?: return@runTest println("skipped: runs only in the browser half")
        val (module, media) = setup
        withContext(Dispatchers.Default) {
            val folder = module.substringBeforeLast('/')
            val runtime = KiteFFmpegWeb.loadAsyncRuntime(WebAsyncCodecArtifacts("$folder/kite-jspi.mjs", "$folder/kite-asyncify.mjs"))
            try {
                val bytes = checkNotNull(fetchBytes("$media/sync1080p30.mp4")) { "the page could not fetch sync1080p30.mp4" }
                val item = MediaItem.from(MediaIo.ofBytes(bytes), "sync1080p30.mp4").copy(audioFilter = "volume=0.5")
                val refusal = assertFailsWith<PlaybackException> { KiteFFmpegAsyncMediaBackend(runtime).open(item) }
                assertIs<PlaybackError.ConfigurationInvalid>(refusal.error)
            } finally {
                runtime.close()
            }
        }
    }
}
