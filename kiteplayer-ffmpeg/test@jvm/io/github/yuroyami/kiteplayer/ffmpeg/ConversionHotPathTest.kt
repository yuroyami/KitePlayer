package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.Frame
import io.github.yuroyami.kiteffmpeg.SampleFormat
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The CPU colour conversion against a bound of ten times its measured median. */
class ConversionHotPathTest {

    @Test
    fun convertingOne1080pPlanarFrameToRgbaStaysUnderItsBound() {
        val chromaWidth = (WIDTH + 1) shr 1
        val chromaHeight = (HEIGHT + 1) shr 1
        val planes = ByteArray(WIDTH * HEIGHT + 2 * chromaWidth * chromaHeight) { (it * 31 % 255).toByte() }
        var converted = 0
        hotPathGate("convert one 1920x1080 yuv420p frame to RGBA", CONVERSION_BOUND_MS) {
            converted = tightlyPackedToRgba(
                bytes = planes,
                width = WIDTH,
                height = HEIGHT,
                pixelFormat = PlayerPixelFormat.Yuv420p,
                colorSpace = ColorSpaceInfo(),
            ).size
        }
        // Not vacuous: a converter that stopped converting would time an empty call.
        assertEquals(WIDTH * HEIGHT * 4, converted)
    }

    /** Ten seconds of the sample format most decoders give (#1313). */
    @Test
    fun convertingTenSecondsOfPlanarFloatStaysUnderItsBound() {
        val samples = 1_024
        val frame = Frame.ofAudio(
            ByteArray(samples * 2 * 4) { (it % 60).toByte() },
            sampleCount = samples, sampleRate = 48_000, channels = 2, sampleFormat = SampleFormat.FltP,
        )
        try {
            val info = frame.info
            val planes = frame.copyPlanesToByteArray()
            val out = FloatArray(samples * 2)
            hotPathGate("convert ten seconds of stereo fltp to interleaved float", AUDIO_BOUND_MS) {
                repeat(48_000 * 10 / samples) { decodeToFloatInto(planes, info, 2, out, 0) }
            }
            assertTrue(out.any { it != 0f }, "nothing was converted")
        } finally {
            frame.close()
        }
    }

    private companion object {
        const val WIDTH = 1920
        const val HEIGHT = 1080

        // Ten times the median measured on an Apple M2 with JDK 21, which is in the comment.
        const val CONVERSION_BOUND_MS = 60.0 // measured 5.4 to 5.8 ms, once 8.6 ms

        // Ten times the median measured on a shared Linux x64 machine with four cores and JDK 25.
        const val AUDIO_BOUND_MS = 40.0 // measured 4.2 ms
    }
}
