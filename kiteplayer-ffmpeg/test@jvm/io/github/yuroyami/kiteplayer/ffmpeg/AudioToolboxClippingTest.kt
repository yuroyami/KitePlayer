@file:OptIn(KiteFFmpegLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.DecoderId
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.SampleFormat
import io.github.yuroyami.kiteplayer.MediaItem
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Apple's AudioToolbox AAC decoder clips a peak above full scale, and FFmpeg's own decoder keeps it
 * (#833). The Apple targets pick `aac_at` by default, and the desktop JVM on macOS carries the same
 * decoder in its FFmpeg, so this runs FFmpeg's AudioToolbox wrapper with no native compile.
 *
 * The clip is a 1 kHz tone at 1.122, about +1 dBFS, from `scripts/testmedia.sh`.
 */
class AudioToolboxClippingTest {

    private val mediaDir: String = System.getenv("KITEPLAYER_TESTMEDIA") ?: "testmedia"

    private class Decoded(val peak: Float, val format: SampleFormat, val samples: Int)

    /** Decodes the whole clip through [decoder] and gives the largest sample magnitude and the format. */
    private suspend fun decode(clip: File, decoder: String): Decoded {
        val source = KiteFFmpegSourceFactory().open(MediaItem(clip.path)) as KiteFFmpegSource
        try {
            val stream = assertNotNull(source.firstAudio, "no audio stream in ${clip.name}")
            source.selectStreams(setOf(stream.index))
            val opened = source.openDecoder(stream.index, lowDelay = true, decoder = DecoderId(decoder))
            try {
                var peak = 0f
                var format: SampleFormat? = null
                var samples = 0
                fun drain() {
                    while (true) {
                        val frame = opened.receive() ?: return
                        try {
                            format = frame.info.sampleFormat
                            for (sample in decodeToFloat(frame.copyPlanesToByteArray(), frame.info)) {
                                if (abs(sample) > peak) peak = abs(sample)
                                samples++
                            }
                        } finally {
                            frame.close()
                        }
                    }
                }
                while (true) {
                    val packet = source.readPacket() as KiteFFmpegPacket? ?: break
                    try {
                        if (packet.streamIndex != stream.index) continue
                        while (!opened.send(packet.native)) drain()
                        drain()
                    } finally {
                        packet.close()
                    }
                }
                opened.send(null)
                drain()
                return Decoded(peak, assertNotNull(format, "$decoder decoded nothing from ${clip.name}"), samples)
            } finally {
                opened.close()
            }
        } finally {
            source.close()
        }
    }

    /** False when this FFmpeg has no decoder named [name], as on every host but macOS. */
    private fun hasDecoder(clip: File, name: String): Boolean = runCatching {
        runBlocking { decode(clip, name) }
    }.isSuccess

    @Test
    fun audioToolboxClipsThePeaksThatFFmpegsDecoderKeeps() = runBlocking {
        val clip = File(mediaDir, "aac-over-full-scale.m4a")
        assumeTrue("${clip.path} is missing; run scripts/testmedia.sh", clip.isFile)
        assumeTrue("this FFmpeg has no aac_at decoder, which only macOS builds carry", hasDecoder(clip, AUDIO_TOOLBOX))

        val native = decode(clip, FFMPEG)
        val platform = decode(clip, AUDIO_TOOLBOX)
        println(
            "aac-over-full-scale.m4a: $FFMPEG peak ${native.peak} as ${native.format.name}, " +
                "$AUDIO_TOOLBOX peak ${platform.peak} as ${platform.format.name}, " +
                "${native.samples} and ${platform.samples} samples",
        )

        assertEquals(SampleFormat.FltP, native.format, "FFmpeg's aac decoder must give planar float")
        assertEquals(SampleFormat.S16, platform.format, "AudioToolbox must give packed 16-bit integers")
        assertTrue(native.peak > 1.05f, "FFmpeg's aac decoder must keep the peak above full scale, got ${native.peak}")
        assertTrue(platform.peak <= 1f, "AudioToolbox cannot pass full scale, got ${platform.peak}")
        // Clipped, and not a quieter decode: the 16-bit peak sits at full scale.
        assertTrue(platform.peak > 0.99f, "the AudioToolbox peak must sit at full scale, got ${platform.peak}")
    }

    private companion object {
        const val FFMPEG = "aac"
        const val AUDIO_TOOLBOX = "aac_at"
    }
}
