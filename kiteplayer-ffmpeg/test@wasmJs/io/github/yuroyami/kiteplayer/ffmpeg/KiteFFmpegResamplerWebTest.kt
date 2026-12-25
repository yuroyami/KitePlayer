package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.KiteFFmpegWeb
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** FFmpeg's resampler on the web, which runs in the loaded codec module. */
class KiteFFmpegResamplerWebTest {

    /** The engine takes any exception here as "keep your own", which the core's seam tests cover. */
    @Test
    fun withNoCodecModuleTheFactoryRefuses() {
        if (karmaMatrixConfig() != null) return println("skipped: other tests load the module in the browser half")
        assertFailsWith<KiteFFmpegWeb.NotLoaded> { KiteFFmpegResampler().create(44_100, 48_000, 2) }
    }

    @Test
    fun aToneKeepsItsLengthAndItsLevel() = runTest(timeout = 3.minutes) {
        val module = karmaMatrixConfig()?.split("\n")?.first() ?: return@runTest println("skipped: runs only in the browser half")
        KiteFFmpegWeb.load(module)
        val input = FloatArray(44_100) { sin(2 * PI * 440 * it / 44_100).toFloat() / 2 }
        val resampler = KiteFFmpegResampler().create(44_100, 48_000, 1)
        try {
            val output = FloatArray(resampler.outputCapacity(input.size))
            val rest = FloatArray(resampler.outputCapacity(input.size))
            val given = resampler.process(input, input.size, output)
            val frames = given + resampler.flush(rest)
            assertTrue(abs(frames - 48_000) < 50, "a second of sound became $frames frames")
            assertTrue(abs(output.take(given).max() - 0.5f) < 0.01f, "the level is ${output.take(given).max()}")
        } finally {
            resampler.close()
        }
    }
}
